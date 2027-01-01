package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import jakarta.mail.FolderClosedException
import jakarta.mail.MessagingException
import org.liberationdata.mail.drafts.CopyHandle
import org.liberationdata.mail.drafts.CopyMessage
import org.liberationdata.mail.drafts.CopyState
import org.liberationdata.mail.drafts.DraftServer
import org.liberationdata.mail.drafts.DraftSignInRefused
import org.liberationdata.mail.drafts.DraftUploader
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.gmail.SignInEndedException
import org.liberationdata.mail.gmail.Did
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.ThreadChanger
import org.liberationdata.mail.gmail.ThreadChanges
import org.liberationdata.mail.imap.ImapSignInException
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.QuietMoved
import org.liberationdata.mail.store.QuietRule
import org.liberationdata.mail.sync.ContentFetcher
import org.liberationdata.mail.sync.GmailContent
import org.liberationdata.mail.sync.Looks
import org.liberationdata.mail.sync.MailSync
import org.liberationdata.mail.sync.NamesAgain
import org.liberationdata.mail.sync.NamesSource
import org.liberationdata.mail.sync.Progress
import org.liberationdata.mail.sync.QuietAtGmail
import org.liberationdata.mail.sync.SyncProblem
import java.io.IOException
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Get new mail (#75): which rounds a press starts, what it wakes, and what it says. No provider: rounds are made up, or a Gmail on localhost. */
class GetNewMailTest {
    private val dir = Files.createTempDirectory("get-new-mail")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val runs = mutableListOf<AccountRun>()

    @AfterTest
    fun close() {
        runs.forEach { it.stop(5_000) }
        store.close()
    }

    /** Rounds that each wait for [go], then end as [outcome] says. */
    private class Rounds : MailSync {
        override val progress = Progress()
        override val account = "gmail:me@example.com"
        val started = AtomicInteger()
        val go = Semaphore(0)
        val woken = AtomicInteger()
        @Volatile var outcome: Throwable? = null
        @Volatile override var silentSince: Long? = null
        override fun retryNow() {
            woken.incrementAndGet()
        }
        override fun run() {
            started.incrementAndGet()
            go.acquire()
            outcome?.let { throw it }
        }
    }

    private fun gmail(base: String = "http://127.0.0.1:1/gmail"): GmailClient {
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        return GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = base)
    }

    private fun run(engine: MailSync, everyMillis: Long = 600_000, sendRefused: () -> Boolean = { false }, stateChanged: () -> Unit = {}, drafts: DraftUploader? = null, names: NamesAgain? = null, afterLook: ((() -> Boolean) -> Unit)? = null, quiet: QuietAtGmail? = null, afterSync: ((() -> Boolean) -> Unit)? = null): AccountRun {
        val gmail = gmail()
        val content = ContentFetcher(GmailContent(gmail), store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {})
        return AccountRun(acct, "me@example.com", engine, content, Outbox { _, _ -> "sent" }, ThreadChanges(store, gmail), LinkedBlockingQueue(), everyMillis, {}, sendRefused = sendRefused, afterSync = afterSync, afterLook = afterLook, drafts = drafts, stateChanged = stateChanged, names = names, quiet = quiet)
            .also { runs += it; it.start(sync = true) }
    }

    private fun until(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!test() && System.nanoTime() < end) Thread.sleep(10)
        assertTrue(test(), what)
    }

    @Test
    fun `Gmail is changed by the rules over Quiet once a round has worked, not while one runs (#428)`() {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        store.quietRules = { listOf(QuietRule("r", "ada@example.org", gmail = true)) }
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("q1", "tq", listOf("INBOX", "CATEGORY_UPDATES"), "hi", 3000L, 100, "text/plain", mapOf("from" to "ada@example.org", "to" to "me@example.com", "subject" to "Accounts", "message-id" to "<q1@example.org>")))))
        val moved = AtomicInteger()
        val changer = object : ThreadChanger {
            override fun apply(threadId: String, change: ThreadChange, deadline: Long?, did: (Did) -> Unit) {
                moved.incrementAndGet()
            }
            override fun undo(did: List<Did>, deadline: Long?) {}
        }
        val quiet = QuietAtGmail(store, acct, changer, QuietMoved(null))
        val rounds = Rounds()
        run(rounds, quiet = quiet, afterSync = { quiet.wake() })
        quiet.wake()
        Thread.sleep(700)
        assertEquals(0, moved.get())
        rounds.go.release()
        until("it is moved") { moved.get() == 1 }
    }

    @Test
    fun `a press while the sync waits starts a round at once, and is done when it ends`() {
        val rounds = Rounds()
        val run = run(rounds)
        rounds.go.release()
        until("the first round") { run.checked(1) }
        val round = assertNotNull(run.checkNow())
        until("a round at once, not after ten minutes") { rounds.started.get() == 2 }
        assertFalse(run.checked(round))
        rounds.go.release()
        until("its end") { run.checked(round) }
        assertNull(run.problemOf(round))
    }

    @Test
    fun `a round waited for before a draft is sent is started at once, and waited for no longer than it takes, or than asked (#179)`() {
        val rounds = Rounds()
        val run = run(rounds)
        rounds.go.release()
        until("the first round") { run.checked(1) }
        val waited = thread { run.awaitRound(20_000) }
        until("a round at once") { rounds.started.get() == 2 }
        assertTrue(waited.isAlive)
        rounds.go.release()
        waited.join(10_000)
        assertFalse(waited.isAlive)
        // One that doesn't end.
        val began = System.nanoTime()
        run.awaitRound(200)
        assertTrue(System.nanoTime() - began < 10_000_000_000)
        rounds.go.release()
    }

    @Test
    fun `with the keyring locked, no round is waited for before a draft is sent, and it is still said to be locked (#179)`() {
        val rounds = Rounds().apply { outcome = KeyringNotOpenException(KeyringState.LOCKED) }
        val unlocked = CountDownLatch(1)
        val content = ContentFetcher(GmailContent(gmail()), store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {})
        val run = AccountRun(acct, "me@example.com", rounds, content, Outbox { _, _ -> "sent" }, ThreadChanges(store, gmail()), LinkedBlockingQueue(), 600_000, {}, waitForKeyring = { unlocked.await() }).also { runs += it; it.start(sync = true) }
        rounds.go.release()
        until("locked") { run.problemOf(1) == SyncProblem.LOCKED }
        run.awaitRound(100)
        assertEquals(SyncProblem.LOCKED, run.problemOf(1))
        assertEquals(0, rounds.woken.get())
        unlocked.countDown()
        rounds.go.release()
    }

    @Test
    fun `a press tries what the content fetch couldn't have at once, and a round that works tells it its server is there`() {
        store.saveFetched(acct, listOf(org.liberationdata.mail.gmail.Mapping.parse(acct, org.liberationdata.mail.gmail.GmailMessage("m1", "t1", listOf("INBOX"), "s", 1000, 1, "text/plain", mapOf("from" to "ada@example.org")))))
        val asked = AtomicInteger()
        val putOff = AtomicInteger()
        val source = object : org.liberationdata.mail.sync.ContentSource {
            override fun fetch(m: org.liberationdata.mail.store.MessageNode, urgent: () -> Boolean): org.liberationdata.mail.gmail.MessageContent {
                asked.incrementAndGet()
                throw java.io.IOException("offline")
            }
            override fun download(m: org.liberationdata.mail.store.MessageNode, a: org.liberationdata.mail.store.AttachmentNode, urgent: () -> Boolean): ByteArray? = null
        }
        val content = ContentFetcher(source, store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = { if ("couldn't be fetched" in it) putOff.incrementAndGet() })
        val rounds = Rounds()
        val run = AccountRun(acct, "me@example.com", rounds, content, Outbox { _, _ -> "sent" }, ThreadChanges(store, gmail()), LinkedBlockingQueue(), 600_000, {}).also { runs += it; it.start(sync = true) }
        // Failed and put off, not only asked for: one that fails after its server answered the round has heard nothing since, and is tried again when woken.
        until("the first try") { putOff.get() == 1 }
        rounds.go.release()
        until("the first round") { run.checked(1) }
        // The server answered, so it waits its minute, however often it is woken by new mail.
        content.wake()
        Thread.sleep(300)
        assertEquals(1, asked.get())
        run.checkNow()
        until("tried at once") { asked.get() == 2 }
    }

    @Test
    fun `presses while a round runs bring one more after it, however many`() {
        val rounds = Rounds()
        val run = run(rounds)
        until("the first round") { rounds.started.get() == 1 }
        // The running round may have passed the Inbox already, so its end isn't the answer.
        val asked = List(20) { assertNotNull(run.checkNow()) }
        assertEquals(setOf(2), asked.toSet())
        rounds.go.release(10)
        until("the round asked for") { run.checked(2) }
        Thread.sleep(300)
        assertEquals(2, rounds.started.get(), "one more, not one a press")
    }

    @Test
    fun `a server that couldn't be reached is asked again, and named while it still can't`() {
        val rounds = Rounds().apply { outcome = UnknownHostException("gmail.googleapis.com"); go.release(10) }
        val run = run(rounds)
        until("the first round") { run.checked(1) }
        val round = assertNotNull(run.checkNow())
        until("asked again") { rounds.started.get() == 2 && run.checked(round) }
        assertEquals(1, rounds.woken.get())
        assertEquals(SyncProblem.UNREACHABLE, run.problemOf(round))
        rounds.outcome = null
        val next = assertNotNull(run.checkNow())
        until("reached") { run.checked(next) }
        assertNull(run.problemOf(next), "an earlier failure isn't this press's")
    }

    @Test
    fun `a round that keeps trying a silent server is called unreachable after a few seconds, not once it gives up`() {
        val rounds = Rounds()
        val run = run(rounds)
        until("the first round") { rounds.started.get() == 1 }
        rounds.silentSince = System.currentTimeMillis()
        val round = assertNotNull(run.checkNow())
        assertFalse(run.checked(round), "one dropped connection is nothing to tell")
        rounds.silentSince = System.currentTimeMillis() - 60_000
        assertTrue(run.checked(round))
        assertEquals(SyncProblem.UNREACHABLE, run.problemOf(round))
        rounds.go.release(10)
    }

    @Test
    fun `an account turned away for a rate limit or its sign-in isn't asked again sooner`() {
        for ((outcome, problem) in listOf(GmailException(429, "Gmail HTTP 429") to SyncProblem.LIMITED, ImapSignInException("no", refused = true) to SyncProblem.SIGN_IN)) {
            val rounds = Rounds().apply { this.outcome = outcome }
            val run = run(rounds)
            until("the first round") { rounds.started.get() == 1 }
            // Pressed before it ended, too: its answer holds for that press.
            val during = assertNotNull(run.checkNow())
            rounds.go.release(10)
            until("turned away") { run.checked(during) }
            val woken = rounds.woken.get()
            repeat(5) { assertEquals(problem, run.problemOf(assertNotNull(run.checkNow()))) }
            Thread.sleep(300)
            assertEquals(1, rounds.started.get(), "$problem: no round before the usual one")
            assertEquals(woken, rounds.woken.get())
        }
    }

    @Test
    fun `looking up senders' pictures gives way to new mail, and doesn't hold up the answer`() {
        val rounds = Rounds().apply { go.release(10) }
        val run = run(rounds) { stop -> while (!stop()) Thread.sleep(5) }
        until("checked, though pictures are still looked up") { run.checked(1) }
        val round = assertNotNull(run.checkNow())
        until("the next round") { run.checked(round) }
        assertEquals(2, rounds.started.get())
    }

    @Test
    fun `stopped during a round that is turned away, the sync ends then, not at its next usual round`() {
        val rounds = Rounds().apply { outcome = GmailException(429, "Gmail HTTP 429") }
        val run = run(rounds)
        until("the first round") { rounds.started.get() == 1 }
        var ended: Boolean? = null
        val stopping = thread { ended = run.stop(5_000) }
        until("stopping") { run.stopped }
        Thread.sleep(200)
        rounds.go.release()
        stopping.join()
        assertEquals(true, ended)
    }

    @Test
    fun `waited for long enough, a server that never answered is named, a round still bringing mail in isn't`() {
        val rounds = Rounds()
        val run = run(rounds)
        until("the first round") { rounds.started.get() == 1 }
        val round = assertNotNull(run.checkNow())
        rounds.progress.running = true
        for ((phase, problem) in listOf("idle" to SyncProblem.FAILED, "folders" to SyncProblem.FAILED, "fetching" to null, "incremental" to null)) {
            rounds.progress.phase = phase
            assertEquals(problem, run.problemOf(round), phase)
        }
        rounds.go.release(10)
    }

    @Test
    fun `a Gmail sign-in withdrawn shows as refused in Settings, and an account signed out meanwhile isn't named`() {
        val answer = CountDownLatch(1)
        val google = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        google.executor = Executors.newVirtualThreadPerTaskExecutor()
        google.createContext("/") { ex ->
            if (ex.requestURI.path == "/ada") answer.await()
            val bytes = """{"error":"invalid_grant"}""".toByteArray()
            ex.sendResponseHeaders(400, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        google.start()
        val accounts = Accounts(
            store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it), base = "http://127.0.0.1:1/gmail") }, signIn = null, everyMillis = 600_000, log = {},
        )
        val told = java.util.concurrent.CopyOnWriteArrayList<String>()
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.ACCOUNTS) told += ids }
        try {
            for (who in listOf("ada", "bob")) accounts.add(SignedIn("$who@example.org", jacksonObjectMapper().createObjectNode()
                .put("refresh_token", "r").put("token_uri", "http://127.0.0.1:${google.address.port}/$who").put("client_id", "c").put("client_secret", "s")))
            val bob = Ids.account("bob@example.org")
            until("bob turned away") { accounts.all().first { it.id == bob }.state == "refused" }
            // Once each as they were signed in to.
            until("the window told") { told.count { it == bob } > 1 }
            assertEquals(1, told.count { it != bob })
            assertEquals("signed-in", accounts.all().first { it.id != bob }.state)
            assertEquals(SyncProblem.SIGN_IN, accounts.checkNow(Duration.ofMillis(100))["bob@example.org"])
            var failed: Map<String, SyncProblem>? = null
            val check = thread { failed = accounts.checkNow(Duration.ofSeconds(3)) }
            Thread.sleep(300)
            accounts.remove(bob)
            check.join()
            assertEquals(mapOf("ada@example.org" to SyncProblem.FAILED), failed)
        } finally {
            answer.countDown()
            accounts.runs().forEach { it.stop(5_000) }
            google.stop(0)
        }
    }

    @Test
    fun `an ordinary round that finds the sign-in withdrawn tells it once, and the round that works again tells that`() {
        val told = java.util.concurrent.CopyOnWriteArrayList<String>()
        val rounds = Rounds()
        var run: AccountRun? = null
        var noSending = false
        run = run(rounds, everyMillis = 10, sendRefused = { noSending }, stateChanged = { told += run!!.state })
        fun rounds(n: Int, outcome: Throwable?) {
            rounds.outcome = outcome
            val until = rounds.started.get() + n
            rounds.go.release(n)
            until("$n more rounds") { rounds.started.get() == until }
        }
        until("the first round") { rounds.started.get() == 1 }
        // Google down, or no network: nothing to tell, as the next round tries again.
        rounds(1, IllegalStateException("Refreshing the OAuth token failed: HTTP 503 "))
        rounds(1, UnknownHostException("oauth2.googleapis.com"))
        assertEquals(emptyList(), told.toList())
        rounds(3, SignInEndedException("invalid_grant"))
        // Down meanwhile: still withdrawn, as far as is known.
        rounds(1, IOException("reset"))
        assertEquals(listOf("refused"), told.toList())
        rounds(2, null)
        assertEquals(listOf("refused", "signed-in"), told.toList())
        noSending = true
        rounds(2, null)
        assertEquals(listOf("refused", "signed-in", "send-refused"), told.toList())
    }

    @Test
    fun `a draft's copy that meets the sign-in withdrawn has a round say so at once, and drafts are copied again once a round works`() {
        val told = java.util.concurrent.CopyOnWriteArrayList<String>()
        val made = AtomicInteger()
        var withdrawn = true
        val server = object : DraftServer {
            override fun state(h: CopyHandle) = CopyState.SAME
            override fun find(messageId: String): CopyHandle? = null
            override fun create(m: CopyMessage, messageId: String): CopyHandle {
                if (withdrawn) throw DraftSignInRefused("withdrawn")
                return CopyHandle("c${made.incrementAndGet()}", null, messageId)
            }
            override fun replace(h: CopyHandle, m: CopyMessage) = create(m, h.messageId)
            override fun remove(h: CopyHandle) = Unit
            override fun adopt(message: MessageNode): CopyHandle? = null
            override fun bcc(message: MessageNode): List<org.liberationdata.mail.gmail.Address>? = emptyList()
            override fun storedAs(h: CopyHandle): String? = null
        }
        val drafts = DraftUploader(acct, store, server, log = {})
        val rounds = Rounds()
        var run: AccountRun? = null
        // The usual round is ten minutes off: one sooner was asked for.
        run = run(rounds, drafts = drafts, stateChanged = { told += run!!.state })
        rounds.go.release()
        until("the first round") { run.checked(1) }
        fun write(rev: Long) {
            store.saveDraftIfNewer(DraftNode(id = "d0000000-0000-4000-8000-000000000001", rev = rev, account = acct, kind = "new", route = "new", html = "<p>v$rev</p>", open = false, modifiedAt = 0))
            drafts.wake()
        }
        rounds.outcome = SignInEndedException("invalid_grant")
        write(1)
        rounds.go.release()
        until("Settings told") { told.toList() == listOf("refused") }
        assertTrue(drafts.refused)
        // Google takes the sign-in again, in the same run.
        withdrawn = false
        rounds.outcome = null
        rounds.go.release()
        run.syncSoon()
        until("Settings told again") { told.toList() == listOf("refused", "signed-in") }
        until("drafts copied again") { !drafts.refused }
        drafts.flush(10_000)
        assertEquals(1, made.get())
        // A refusal past before any round met it: Settings never stopped saying signed in, so drafts go on too.
        withdrawn = true
        write(2)
        rounds.go.release()
        until("the round asked for") { rounds.started.get() == 4 }
        until("drafts go on") { !drafts.refused }
        withdrawn = false
        drafts.flush(10_000)
        assertEquals(2, made.get())
        assertEquals(listOf("refused", "signed-in"), told.toList())
    }

    @Test
    fun `a password that can't be read from the keyring is signed out, not one its server turned down`() {
        val rounds = Rounds().apply { outcome = ImapSignInException("Mail has no password", refused = true, noPassword = true) }
        val run = run(rounds, everyMillis = 10)
        rounds.go.release(1)
        until("the next round") { rounds.started.get() == 2 }
        assertEquals("signed-out", run.state)
        // The keyring unlocked again.
        rounds.outcome = null
        rounds.go.release(1)
        until("the round after") { rounds.started.get() == 3 }
        assertEquals("signed-in", run.state)
    }

    @Test
    fun `a first sync's looks for new mail come as often as rounds, and one that is asked for comes at once and is its answer`() {
        val looked = AtomicInteger()
        val ask = Semaphore(0)
        val first = object : MailSync {
            override val progress = Progress()
            override val account = acct
            override fun run() = error("without looks")
            override fun run(looks: Looks) {
                while (true) {
                    ask.acquire()
                    if (!looks.due()) continue
                    looks.began()
                    looked.incrementAndGet()
                    looks.worked()
                }
            }
        }
        val run = run(first, everyMillis = 1_500)
        val began = System.nanoTime()
        until("the usual look") { ask.release(); looked.get() == 1 }
        assertTrue(System.nanoTime() - began > 1_000_000_000, "not before its time")
        // The polls above leave permits over: take them back, and wait until the sync is parked with none, so it
        // can't look again until the test lets it.
        until("the sync is parked") { ask.drainPermits(); ask.hasQueuedThreads() && ask.availablePermits() == 0 }
        val round = assertNotNull(run.checkNow())
        assertFalse(run.checked(round))
        ask.release()
        until("a look at once") { run.checked(round) }
        assertEquals(2, looked.get())
        assertNull(run.problemOf(round))
    }

    @Test
    fun `a first sync's look learns what a round's end would, long before it (#275)`() {
        val go = Semaphore(0)
        val engine = object : MailSync {
            override val progress = Progress()
            override val account = acct
            override var silentSince: Long? = null
            override fun retryNow() {}
            override fun run() = error("asked with its looks")
            override fun run(looks: Looks) {
                looks.began()
                looks.worked()
                go.acquire()
            }
        }
        val learned = AtomicInteger()
        val ended = AtomicInteger()
        run(engine, afterLook = { learned.incrementAndGet() }, afterSync = { ended.incrementAndGet() })
        until("learned") { learned.get() == 1 }
        assertEquals(0, ended.get())
        go.release()
        until("the first sync's end") { ended.get() == 1 }
    }

    @Test
    fun `an account that doesn't sync isn't asked`() {
        val rounds = Rounds()
        val gmail = gmail()
        val content = ContentFetcher(GmailContent(gmail), store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {})
        val run = AccountRun(acct, "me@example.com", rounds, content, Outbox { _, _ -> "sent" }, ThreadChanges(store, gmail), LinkedBlockingQueue(), 600_000, {})
        assertNull(run.checkNow())
        assertEquals(0, rounds.woken.get())
    }

    @Test
    fun `what went wrong is told from how the round ended, its cause included`() {
        for ((e, problem) in listOf(
            UnknownHostException("x") to SyncProblem.UNREACHABLE,
            ExecutionException(IOException("reset")) to SyncProblem.UNREACHABLE,
            MessagingException("no connection", IOException("reset")) to SyncProblem.UNREACHABLE,
            FolderClosedException(null) to SyncProblem.UNREACHABLE,
            ImapSignInException("off", refused = false) to SyncProblem.UNREACHABLE,
            ImapSignInException("no", refused = true) to SyncProblem.SIGN_IN,
            SignInEndedException("invalid_grant") to SyncProblem.SIGN_IN,
            GmailException(401, "Gmail HTTP 401") to SyncProblem.SIGN_IN,
            GmailException(403, "Gmail HTTP 403 userRateLimitExceeded after 8 attempts") to SyncProblem.LIMITED,
            GmailException(403, "Gmail HTTP 403 forbidden") to SyncProblem.FAILED,
            GmailException(503, "Gmail HTTP 503") to SyncProblem.FAILED,
            IllegalStateException("a bug") to SyncProblem.FAILED,
        )) assertEquals(problem, SyncProblem.of(e), "$e")
    }

    @Test
    fun `Gmail's wait after a lost network ends when asked`() {
        // Each connection ends with no answer at first: each try fails at once, and the waits between grow to a minute. The
        // port is held all the while: let go of and taken again, it may be another program's by then (#693).
        val lost = AtomicBoolean(true)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/gmail") { ex ->
            if (lost.get()) return@createContext ex.close()
            val bytes = jacksonObjectMapper().writeValueAsBytes(mapOf("emailAddress" to "me@example.com", "messagesTotal" to 0, "threadsTotal" to 0, "historyId" to "1"))
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val gmail = gmail("http://127.0.0.1:${server.address.port}/gmail")
        var done = 0L
        val call = thread { gmail.profile(); done = System.nanoTime() }
        try {
            until("no answer") { gmail.silentSince != null }
            Thread.sleep(6_000) // Into the third wait, with a second or more of it left.
            lost.set(false)
            val asked = System.nanoTime()
            gmail.retryNow()
            call.join(20_000)
            assertTrue(done != 0L && done - asked < 900_000_000, "tried again at once")
            assertNull(gmail.silentSince)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `Gmail's wait after a rate limit isn't cut short`() {
        val asks = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/gmail") { ex ->
            asks.incrementAndGet()
            ex.sendResponseHeaders(429, -1)
            ex.close()
        }
        server.start()
        val gmail = gmail("http://127.0.0.1:${server.address.port}/gmail")
        val call = thread { runCatching { gmail.profile() } }
        try {
            until("turned away a few times") { asks.get() == 3 }
            repeat(50) { gmail.retryNow(); Thread.sleep(10) }
            assertEquals(3, asks.get(), "the wait is 4 s or more by now")
            assertNull(gmail.silentSince, "Gmail answered")
        } finally {
            call.interrupt()
            call.join(5_000)
            server.stop(0)
        }
    }

    @Test
    fun `older mail's names are read only while the sync rests after a round that worked, and rounds come as often as ever (#376)`() {
        val account = AccountNode(id = acct, provider = "gmail", email = "me@example.com")
        store.saveAccount(account)
        store.saveFetched(acct, (1..2000).map { Mapping.parse(acct, GmailMessage("m$it", "t$it", listOf("INBOX"), null, 1000L + it, 100, "text/plain", mapOf("from" to "Tess <tess@example.com>", "to" to "Bobby <bo@example.com>"))) })
        store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
        val rounds = Rounds()
        val asked = AtomicInteger()
        val names = NamesAgain(store, acct, object : NamesSource {
            override fun headers(messages: List<MailStore.Unnamed>): Map<String, Map<String, String>> {
                asked.addAndGet(messages.size)
                Thread.sleep(5)
                return messages.associate { it.providerId to mapOf("to" to "Bobby <bo@example.com>") }
            }
        })
        val run = run(rounds, everyMillis = 1_500, names = names)
        until("the first round") { rounds.started.get() == 1 }
        Thread.sleep(600)
        assertEquals(0, asked.get(), "not while a round runs")
        rounds.outcome = IllegalStateException("the disk is full")
        rounds.go.release()
        until("it failed") { run.problemOf(1) == SyncProblem.FAILED }
        Thread.sleep(600)
        assertEquals(0, asked.get(), "nor after one that failed")
        until("the next") { rounds.started.get() == 2 }
        rounds.outcome = null
        val ended = System.nanoTime()
        rounds.go.release()
        until("the third round") { rounds.started.get() == 3 }
        val after = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - ended)
        assertTrue(after in 1_400..2_500, "$after ms, with names still to read")
        assertTrue(asked.get() > 0)
        // One on its way as the round began ends; no other begins.
        Thread.sleep(300)
        val then = asked.get()
        assertTrue(then < 2000, "still some to read")
        Thread.sleep(600)
        assertEquals(then, asked.get())
        // Signed out of: at once.
        assertTrue(run.stop(5_000))
    }
}
