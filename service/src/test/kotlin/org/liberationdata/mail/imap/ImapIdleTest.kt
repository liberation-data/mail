package org.liberationdata.mail.imap

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Collections
import java.util.Date
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Push for IMAP accounts (IDLE) against GreenMail, an IMAP server inside the test: never a real mailbox. */
class ImapIdleTest {
    private val green = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort()).apply { start() }
    private val email = "ada@example.org"
    private val password = "made-up-app-password"
    private val user = green.setUser(email, email, password)
    private val dir = Files.createTempDirectory("imap-idle-test")
    private val logged = CopyOnWriteArrayList<String>()
    private val wakes = AtomicInteger()
    private val idles = mutableListOf<ImapIdle>()
    private val closers = mutableListOf<AutoCloseable>()

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        idles.forEach(ImapIdle::stop)
        closers.reversed().forEach { runCatching(it::close) }
        green.stop()
        dir.deleteRecursively()
    }

    private fun settings(port: Int = green.imap.port) = ImapSettings(Presets.OTHER, null, "127.0.0.1", port, Security.NONE, username = email)

    private fun idle(
        port: Int = green.imap.port,
        pw: String? = password,
        renewMillis: Long = 60_000,
        offersIdle: ((ImapConnection) -> Boolean)? = null,
        readTimeoutMillis: Int = ImapIdle.READ_TIMEOUT_MILLIS,
    ): ImapIdle {
        val c = ImapConnection(settings(port), { pw }, 5_000, readTimeoutMillis)
        val i = if (offersIdle == null) ImapIdle(c, { wakes.incrementAndGet() }, { logged += it }, renewMillis = renewMillis, firstRetryMillis = 50, lastRetryMillis = 400)
        else ImapIdle(c, { wakes.incrementAndGet() }, { logged += it }, renewMillis = renewMillis, firstRetryMillis = 50, lastRetryMillis = 400, offersIdle = offersIdle)
        idles += i
        return i.apply { start() }
    }

    private fun deliver(subject: String, received: Date = Date()) {
        val m = MimeMessage(Session.getInstance(Properties())).apply {
            setFrom(InternetAddress("Tess <tess@example.com>"))
            setRecipients(Message.RecipientType.TO, email)
            setSubject(subject)
            sentDate = Date()
            setText("The words of $subject.")
            saveChanges()
        }
        green.managers.imapHostManager.getInbox(user).appendMessage(m, Flags(), received)
    }

    private fun waitFor(millis: Long = 5_000, what: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < until) {
            if (what()) return true
            Thread.sleep(20)
        }
        return what()
    }

    /** Waits until it has begun IDLE [n] times, and a little more for the command to reach the server. */
    private fun idling(i: ImapIdle, n: Int = 1) {
        assertTrue(waitFor { i.idles >= n }, "IDLE begun $n times (${i.idles}); log: $logged")
        Thread.sleep(200)
    }

    @Test
    fun `mail delivered while idling wakes the sync within a few seconds`() {
        val i = idle()
        idling(i)
        assertEquals(0, wakes.get())
        deliver("Hello")
        assertTrue(waitFor { wakes.get() >= 1 }, "woken")
    }

    @Test
    fun `a burst of mail wakes the sync once, not once a message`() {
        val i = idle()
        idling(i)
        repeat(5) { deliver("Burst $it") }
        assertTrue(waitFor { wakes.get() >= 1 })
        Thread.sleep(1_500)
        assertTrue(wakes.get() <= 2, "woken ${wakes.get()} times for 5 messages")
    }

    @Test
    fun `a message removed elsewhere wakes it too`() {
        deliver("Old")
        val i = idle()
        idling(i)
        // GreenMail sends EXPUNGE during IDLE (not flag changes, which Angus hears as FETCH: the same listener path).
        green.managers.imapHostManager.getInbox(user).let { box ->
            box.setFlags(Flags(Flags.Flag.DELETED), true, box.messageUids.single(), null, true)
            box.expunge()
        }
        assertTrue(waitFor { wakes.get() >= 1 }, "woken by the removal")
    }

    @Test
    fun `stopping ends the idle thread promptly`() {
        val i = idle()
        idling(i)
        val at = System.currentTimeMillis()
        i.stop()
        assertTrue(i.join(3_000), "the idle thread ended")
        assertTrue(System.currentTimeMillis() - at < 3_000)
        assertEquals("stopped", i.ended)
    }

    @Test
    fun `a server that doesn't offer IDLE gets no idle connection`() {
        val i = idle(offersIdle = { false })
        assertTrue(i.join(5_000), "ended at once")
        assertEquals("no-idle", i.ended)
        assertEquals(0, i.idles)
        assertTrue(logged.any { "doesn't offer IDLE" in it })
    }

    @Test
    fun `GreenMail offers IDLE, as the check asks`() {
        val c = ImapConnection(settings(), { password })
        closers += c
        assertTrue(c.offers("IDLE"))
    }

    @Test
    fun `IDLE is renewed after its period, and still hears new mail`() {
        val i = idle(renewMillis = 300)
        idling(i, 3)
        assertEquals(0, wakes.get())
        deliver("After renewing")
        assertTrue(waitFor { wakes.get() >= 1 })
        assertTrue(i.running)
    }

    @Test
    fun `a dropped connection is made again, with a wait, and the sync woken once it's back`() {
        val proxy = Proxy(green.imap.port).also { closers += it }
        val i = idle(port = proxy.port)
        idling(i)
        proxy.cut()
        assertTrue(waitFor { proxy.accepted.get() >= 2 && i.idles >= 2 }, "connected again; log: $logged")
        // Mail may have come while it was away: the sync is woken once it's back.
        assertTrue(waitFor { wakes.get() >= 1 })
        assertTrue(logged.any { "trying again" in it })
        Thread.sleep(1_500)
        val before = wakes.get()
        deliver("After the drop")
        assertTrue(waitFor { wakes.get() > before })
    }

    @Test
    fun `a server that can't be reached is tried again with growing waits, never in a tight loop`() {
        val proxy = Proxy(green.imap.port, refuse = true).also { closers += it }
        val i = idle(port = proxy.port)
        Thread.sleep(1_500)
        // 50, 100, 200, 400, 400… ms: a handful of tries in 1.5 s, not hundreds.
        assertTrue(proxy.accepted.get() in 2..8, "tried ${proxy.accepted.get()} times")
        assertTrue(i.running)
    }

    @Test
    fun `a refused password stops it until signed in again, and is never logged`() {
        val i = idle(pw = "not-the-password")
        assertTrue(i.join(5_000))
        assertEquals("refused", i.ended)
        assertTrue(logged.any { "turned down the password" in it })
        assertFalse(logged.any { "not-the-password" in it })
    }

    @Test
    fun `through an account, new mail is stored without waiting for the next round, and signing out ends the idle thread`() {
        val store = MailStore(dir.resolve("mail.db")).also { closers += AutoCloseable { it.close() } }
        val accounts = Accounts(
            store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, everyMillis = 600_000, log = { logged += it },
        )
        accounts.migrate(dir.resolve("no-token.json"))
        deliver("First")
        // New mail just arrived, as the window's sound goes by: not the first sync's, nor old mail moved into the Inbox.
        val arrived = java.util.concurrent.CopyOnWriteArrayList<String?>()
        closers += store.changes.listen { kind, ids -> if (kind == Changes.Kind.ARRIVED) ids.forEach { arrived += store.thread(it)?.subject } }
        accounts.addImap(ImapRequest(email = email, service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = green.imap.port, imapSecurity = Security.NONE), password)
        val acct = Ids.account(email, "imap")
        val subjects = { store.threads(acct, Place.INBOX, 10, null).map { it.subject }.toSet() }
        assertTrue(waitFor { "First" in subjects() }, "first round")
        val run = accounts.run(acct)!!
        val i = run.idle!!
        idling(i)
        // The window hears it as it hears Gmail's: the store's changes, sent on as `GET /api/events`.
        val heard = AtomicInteger()
        closers += store.changes.listen { kind, _ -> if (kind == Changes.Kind.MAIL) heard.incrementAndGet() }
        deliver("Pushed")
        assertTrue(waitFor { "Pushed" in subjects() }, "stored at once, not after everyMillis; log: $logged")
        assertTrue(waitFor { heard.get() >= 1 }, "published to the windows")
        assertTrue(waitFor { arrived.toList() == listOf("Pushed") }, "arrived: $arrived")
        deliver("Moved back", received = Date(System.currentTimeMillis() - 3_600_000))
        assertTrue(waitFor { "Moved back" in subjects() }, "stored; log: $logged")
        Thread.sleep(200)
        assertEquals(listOf<String?>("Pushed"), arrived.toList())
        assertTrue(accounts.remove(acct))
        assertTrue(waitFor(3_000) { !i.running }, "idle thread ended")
        assertTrue(Thread.getAllStackTraces().keys.none { it.name == "idle $email" && it.isAlive })
    }

    @Test
    fun `the default renewal finds a silently dead connection within about 12 minutes`() {
        assertEquals(10 * 60_000L, ImapIdle.RENEW_MILLIS)
        assertTrue(ImapIdle.RENEW_MILLIS + ImapIdle.READ_TIMEOUT_MILLIS <= 12 * 60_000L)
    }

    @Test
    fun `read timeouts while idling don't end IDLE on a live connection`() {
        val proxy = Proxy(green.imap.port).also { closers += it }
        val i = idle(port = proxy.port, renewMillis = 60_000, readTimeoutMillis = 200)
        idling(i)
        Thread.sleep(1_000)
        assertEquals(1, proxy.accepted.get(), "still the first connection; log: $logged")
        assertEquals(1, i.idles)
        deliver("Still listening")
        assertTrue(waitFor { wakes.get() >= 1 }, "woken")
    }

    @Test
    fun `a connection that dies silently right after mail came is found by renewal plus the read timeout`() {
        // No reset, no close (a NAT drop): only the renewal's DONE, unanswered, and the read timeout show it is dead.
        val proxy = Proxy(green.imap.port).also { closers += it }
        val i = idle(port = proxy.port, renewMillis = 2_000, readTimeoutMillis = 500)
        idling(i)
        val began = System.currentTimeMillis()
        Thread.sleep(1_300)
        // Mail just before the renewal: the reader's next read starts now, not when IDLE began.
        deliver("Just before")
        Thread.sleep(150)
        proxy.freeze()
        // Found by about renewal (2 s) + read timeout (0.5 s); a read timeout counted from the last mail would be ~3.8 s.
        assertTrue(waitFor(6_000) { proxy.accepted.get() >= 2 }, "connected again; log: $logged")
        val took = System.currentTimeMillis() - began
        assertTrue(took < 3_000, "found after $took ms")
    }

    @Test
    fun `stopping on a silently dead connection still ends the idle thread`() {
        val proxy = Proxy(green.imap.port).also { closers += it }
        val i = idle(port = proxy.port, renewMillis = 60_000, readTimeoutMillis = 500)
        idling(i)
        proxy.freeze()
        i.stop()
        assertTrue(i.join(5_000), "the idle thread ended; log: $logged")
    }

    @Test
    fun `starting and stopping many times leaves no threads behind`() {
        fun ours() = Thread.getAllStackTraces().keys.filter { it.isAlive && (it.name.startsWith("idle ") || "EventQueue" in it.name) }
        val before = ours().size
        repeat(8) {
            val i = idle()
            idling(i)
            i.stop()
            assertTrue(i.join(3_000))
        }
        assertTrue(waitFor { ours().size <= before }, "left: ${ours().map { it.name }}")
    }

    @Test
    fun `reconnecting many times leaves no threads behind`() {
        val proxy = Proxy(green.imap.port).also { closers += it }
        val i = idle(port = proxy.port)
        idling(i)
        fun queues() = Thread.getAllStackTraces().keys.count { it.isAlive && "EventQueue" in it.name }
        val before = queues()
        for (n in 2..6) {
            proxy.cut()
            assertTrue(waitFor { i.idles >= n }, "connected again ($n); log: $logged")
        }
        Thread.sleep(300)
        assertTrue(queues() <= before + 1, "event threads ${queues()}, were $before")
    }

    @Test
    fun `a server that accepts the login and drops each connection at once is tried with growing waits`() {
        val proxy = Proxy(green.imap.port, dropAfterMillis = 150).also { closers += it }
        val i = idle(port = proxy.port)
        Thread.sleep(2_500)
        // Each try lasts ~150 ms, then waits 50, 100, 200, 400, 400… ms: about 6 in 2.5 s, not one a round trip.
        assertTrue(proxy.accepted.get() in 2..9, "tried ${proxy.accepted.get()} times; log: $logged")
        assertTrue(i.running)
    }

    @Test
    fun `a password turned down after a drop stops it, without trying it again`() {
        val proxy = Proxy(green.imap.port).also { closers += it }
        val i = idle(port = proxy.port)
        idling(i)
        user.password = "changed-elsewhere"
        proxy.cut()
        assertTrue(i.join(5_000), "ended; log: $logged")
        assertEquals("refused", i.ended)
        Thread.sleep(500)
        assertEquals(2, proxy.accepted.get(), "the turned-down password tried once")
        assertFalse(logged.any { password in it || "changed-elsewhere" in it })
    }

    @Test
    fun `a server that ends every IDLE at once is not sent IDLE at round-trip speed`() {
        // Ending IDLE every 10 ms does what such a server does: IDLE comes back at once, again and again.
        val i = idle(renewMillis = 10)
        Thread.sleep(1_500)
        // A few quick ones, then waits of 50, 100, 200, 400, 400… ms: a handful in 1.5 s, not hundreds.
        assertTrue(i.idles in 3..12, "IDLE begun ${i.idles} times; log: $logged")
        assertTrue(i.running)
        deliver("Still heard")
        assertTrue(waitFor { wakes.get() >= 1 }, "woken")
    }

    @Test
    fun `no password stored stops it without claiming the server turned one down`() {
        val i = idle(pw = null)
        assertTrue(i.join(5_000), "ended; log: $logged")
        assertEquals("no-password", i.ended)
        assertTrue(logged.any { "no password stored" in it }, "log: $logged")
        assertFalse(logged.any { "turned down" in it })
    }

    /** A TCP relay in front of GreenMail that the test can cut, as a network or a server dropping the connection would. */
    private class Proxy(private val target: Int, private val refuse: Boolean = false, private val dropAfterMillis: Long = 0) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port = server.localPort
        val accepted = AtomicInteger()
        private val sockets = Collections.synchronizedList(mutableListOf<Socket>())

        init {
            Thread({
                while (!server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    accepted.incrementAndGet()
                    if (refuse) { client.close(); continue }
                    val upstream = Socket("127.0.0.1", target)
                    sockets += client
                    sockets += upstream
                    pipe(client, upstream)
                    pipe(upstream, client)
                    if (dropAfterMillis > 0) Thread({ Thread.sleep(dropAfterMillis); runCatching(client::close); runCatching(upstream::close) }, "proxy drop").apply { isDaemon = true }.start()
                }
            }, "proxy").apply { isDaemon = true }.start()
        }

        /** Set: bytes are read and dropped both ways, nothing closed, as a connection lost without a reset. */
        @Volatile private var frozen = false

        fun freeze() { frozen = true }

        private fun pipe(from: Socket, to: Socket) = Thread({
            runCatching {
                val buf = ByteArray(8192)
                val input = from.getInputStream()
                val out = to.getOutputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (!frozen) { out.write(buf, 0, n); out.flush() }
                }
            }
            runCatching { from.close() }
            runCatching { to.close() }
        }, "proxy pipe").apply { isDaemon = true }.start()

        fun cut() = synchronized(sockets) { sockets.forEach { runCatching(it::close) }; sockets.clear() }

        override fun close() {
            server.close()
            cut()
        }
    }
}
