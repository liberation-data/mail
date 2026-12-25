package org.liberationdata.mail.imap

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Copies in an IMAP account's Sent that Mail still has to make as it is signed out of (#571). Against GreenMail: never a real mail server. */
class SignOutCopiesTest {
    private val green = GreenMail(
        arrayOf(
            ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort(),
            ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP).dynamicPort(),
        ),
    ).apply { start() }
    private val email = "ada@example.org"
    private val password = "made-up-app-password"
    private val user = green.setUser(email, email, password)
    private val dir = Files.createTempDirectory("sign-out-copies-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account(email, "imap")
    private val secret = "s".repeat(64)
    private val port = ServerSocket(0).use { it.localPort }
    private val accounts = Accounts(
        store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {}, copyDraftsWithin = Duration.ofSeconds(6),
    )
    private val server = ApiServer(store, null, port, files = ContentFiles(dir), secret = secret, accounts = accounts)
    private var greenGone = false

    init {
        green.managers.imapHostManager.createMailbox(user, "Sent")
        accounts.migrate(dir.resolve("no-token.json"))
        server.start()
        signIn()
    }

    @AfterTest
    fun stop() {
        server.stop()
        accounts.runs().forEach { it.stop() }
        if (!greenGone) green.stop()
        store.close()
    }

    private fun signIn(smtpPort: Int = green.smtp.port) = accounts.addImap(
        ImapRequest(
            email = email, service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = green.imap.port, imapSecurity = Security.NONE,
            smtpHost = "127.0.0.1", smtpPort = smtpPort, smtpSecurity = Security.NONE,
        ),
        password,
    )

    /** A message that went, Mail stopping or its server going away before its copy was made. */
    private fun unfiled(sendId: String, account: String = acct) = OnceOutbox.Outcomes(store).taken(
        account, SendRequest(to = "bo@example.net", subject = "Lunch", text = "Noon?", html = "<p>Noon?</p>", sendId = sendId), filed = false,
    )

    private fun sent() = green.managers.imapHostManager.getFolder(user, "Sent").messages.map { it.mimeMessage.subject }

    private fun ask(method: String, path: String, secret: String = this.secret): Pair<Int, String> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/accounts/$path")).method(method, HttpRequest.BodyPublishers.noBody()).header("X-Mail-Secret", secret).build()
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to it.body() }
    }

    private val mine = URLEncoder.encode(acct, Charsets.UTF_8)

    @Test
    fun `asked before signing out, the copies left unmade are made, and there once signed in again`() {
        unfiled("sign-out-copy-00000001")
        unfiled("sign-out-copy-00000002")
        assertEquals(200 to """{"notInSent":0,"sending":0}""", ask("POST", "$mine/copies"))
        assertEquals(listOf("Lunch", "Lunch"), sent())
        // Asked again, none is made twice.
        assertEquals(200 to """{"notInSent":0,"sending":0}""", ask("POST", "$mine/copies"))
        assertEquals(200, ask("DELETE", mine).first)
        signIn()
        accounts.run(acct)!!.let { run ->
            run.engine.run()
            run.afterSync!!.invoke { run.stopped }
        }
        assertEquals(2, sent().size)
    }

    @Test
    fun `with its server away, says how many would be lost, this account's only, and still signs out`() {
        unfiled("sign-out-copy-00000001")
        unfiled("sign-out-copy-00000002")
        // Kept only for an account the store has.
        store.saveAccount(AccountNode(id = "imap:bob@example.org", provider = "imap", email = "bob@example.org"))
        unfiled("sign-out-copy-00000003", "imap:bob@example.org")
        green.stop()
        greenGone = true
        assertEquals(200 to """{"notInSent":2,"sending":0}""", ask("POST", "$mine/copies"))
        assertEquals(200, ask("DELETE", mine).first)
        assertEquals(listOf("imap:bob@example.org"), store.sendsToFile().map { it.account })
    }

    /** An SMTP server that has [taking] a message whole and answers for it only once [release]d, as one taking long over its files does. */
    private fun slowSmtp(taking: CountDownLatch, release: CountDownLatch): ServerSocket = ServerSocket(0).also { server ->
        Thread {
            while (true) runCatching { server.accept() }.getOrNull()?.use { c ->
                val input = c.getInputStream().bufferedReader(Charsets.US_ASCII)
                fun say(line: String) = c.getOutputStream().run { write("$line\r\n".toByteArray()); flush() }
                say("220 slow ESMTP")
                while (true) {
                    val line = input.readLine() ?: break
                    say(if (line.startsWith("DATA")) "354 go ahead" else if (line.startsWith("QUIT")) "221 bye" else "250 ok")
                    if (!line.startsWith("DATA")) continue
                    while (input.readLine().let { it != null && it != "." }) Unit
                    taking.countDown()
                    release.await(60, TimeUnit.SECONDS)
                    say("250 taken")
                }
            } ?: break
        }.apply { isDaemon = true; start() }
    }

    @Test
    fun `signed out of while a message is still being sent - the question says so, and its copy is in Sent all the same (#574)`() {
        val taking = CountDownLatch(1)
        val release = CountDownLatch(1)
        slowSmtp(taking, release).use { smtp ->
            signIn(smtp.localPort)
            val run = accounts.run(acct)!!
            val request = SendRequest(to = "bo@example.net", subject = "Lunch", text = "Noon?", html = "<p>Noon?</p>", sendId = "sign-out-copy-00000001")
            val sending = CompletableFuture.supplyAsync { run.outbox.send(acct, request) }
            assertTrue(taking.await(20, TimeUnit.SECONDS))
            val said = ask("POST", "$mine/copies")
            val leaving = CompletableFuture.supplyAsync { ask("DELETE", mine).first }
            Thread.sleep(500)
            release.countDown()
            assertEquals(200, leaving.get(40, TimeUnit.SECONDS))
            sending.get(20, TimeUnit.SECONDS)
            assertEquals(200 to """{"notInSent":0,"sending":1}""", said)
            assertEquals(listOf("Lunch"), sent())
        }
    }

    /** A message being sent, by the account's work, to [slowSmtp]: [block] is run once that has it whole. */
    private fun whileSending(block: (release: CountDownLatch, sending: CompletableFuture<String>) -> Unit) {
        val taking = CountDownLatch(1)
        val release = CountDownLatch(1)
        slowSmtp(taking, release).use { smtp ->
            signIn(smtp.localPort)
            val run = accounts.run(acct)!!
            val request = SendRequest(to = "bo@example.net", subject = "Lunch", text = "Noon?", html = "<p>Noon?</p>", sendId = "sign-out-copy-00000001")
            val sending = CompletableFuture.supplyAsync { run.outbox.send(acct, request) }
            try {
                assertTrue(taking.await(20, TimeUnit.SECONDS))
                block(release, sending)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `asked while a message is still being sent, waits for it (#574)`() = whileSending { release, sending ->
        val asking = CompletableFuture.supplyAsync { ask("POST", "$mine/copies") }
        Thread.sleep(500)
        assertTrue(!asking.isDone)
        release.countDown()
        val (status, said) = asking.get(20, TimeUnit.SECONDS)
        assertEquals(200, status)
        assertTrue(""""sending":0""" in said, said)
        sending.get(20, TimeUnit.SECONDS)
    }

    @Test
    fun `signed in to again while a message is still being sent, doesn't wait for it, and the next round makes its copy`() = whileSending { release, sending ->
        // The message isn't let go until this is over: waited for, it would take the 15 s Mail gives the server to answer.
        CompletableFuture.supplyAsync { signIn() }.get(10, TimeUnit.SECONDS)
        assertTrue(!sending.isDone)
        release.countDown()
        sending.get(20, TimeUnit.SECONDS)
        accounts.run(acct)!!.let { run ->
            run.engine.run()
            run.afterSync!!.invoke { run.stopped }
        }
        assertEquals(listOf("Lunch"), sent())
        assertTrue(store.sendsToFile().isEmpty())
    }

    @Test
    fun `signed in to again, then signed out of, while a message is still being sent - its copy is made once, by the new work (#574)`() = whileSending { release, sending ->
        signIn()
        val leaving = CompletableFuture.supplyAsync { ask("DELETE", mine).first }
        Thread.sleep(500)
        assertTrue(!leaving.isDone)
        release.countDown()
        assertEquals(200, leaving.get(40, TimeUnit.SECONDS))
        sending.get(20, TimeUnit.SECONDS)
        assertEquals(listOf("Lunch"), sent())
    }

    @Test
    fun `only the Mail app may ask, and of an account there is`() {
        unfiled("sign-out-copy-00000001")
        assertEquals(403, ask("POST", "$mine/copies", secret = "x".repeat(64)).first)
        assertEquals(404, ask("POST", "nobody/copies").first)
        assertTrue(sent().isEmpty())
    }
}
