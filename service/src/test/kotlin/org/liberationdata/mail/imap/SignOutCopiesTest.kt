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
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {}, copyDraftsWithin = Duration.ofMinutes(1),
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

    private fun signIn() = accounts.addImap(
        ImapRequest(
            email = email, service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = green.imap.port, imapSecurity = Security.NONE,
            smtpHost = "127.0.0.1", smtpPort = green.smtp.port, smtpSecurity = Security.NONE,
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
        assertEquals(200 to """{"notInSent":0}""", ask("POST", "$mine/copies"))
        assertEquals(listOf("Lunch", "Lunch"), sent())
        // Asked again, none is made twice.
        assertEquals(200 to """{"notInSent":0}""", ask("POST", "$mine/copies"))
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
        assertEquals(200 to """{"notInSent":2}""", ask("POST", "$mine/copies"))
        assertEquals(200, ask("DELETE", mine).first)
        assertEquals(listOf("imap:bob@example.org"), store.sendsToFile().map { it.account })
    }

    @Test
    fun `only the Mail app may ask, and of an account there is`() {
        unfiled("sign-out-copy-00000001")
        assertEquals(403, ask("POST", "$mine/copies", secret = "x".repeat(64)).first)
        assertEquals(404, ask("POST", "nobody/copies").first)
        assertTrue(sent().isEmpty())
    }
}
