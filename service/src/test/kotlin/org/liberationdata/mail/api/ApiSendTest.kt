package org.liberationdata.mail.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.Look
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.gmail.SignInEndedException
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** POST /api/send: only with the app's secret and a JSON body, and Gmail's answers told plainly. */
class ApiSendTest {
    private val dir = Files.createTempDirectory("api-send-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val secret = "s".repeat(64)
    private val sent = Collections.synchronizedList(mutableListOf<Pair<String, SendRequest>>())
    /** What the fake outbox does next: null sends. */
    @Volatile private var fails: Exception? = null
    private val outbox = Outbox { account, request ->
        fails?.let { throw it }
        sent += account to request
        "sent1"
    }
    private val servers = mutableListOf<ApiServer>()
    private val http = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()
    private val message = """{"to":"tess@example.org","subject":"Hi","text":"Hello","html":"<p>Hello</p>","sendId":"0b5b1a52-6c6e-4c1f"}"""

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @AfterTest
    fun stop() {
        servers.forEach { it.stop() }
        store.close()
    }

    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun serve(secret: String? = this.secret, outbox: Outbox? = this.outbox): Int {
        val port = ServerSocket(0).use { it.localPort }
        servers += ApiServer(store, null, port, outbox = outbox, secret = secret, log = { logged += it }).also { it.start() }
        return port
    }

    private fun post(port: Int, body: String = message, path: String = "/api/send", headers: Map<String, String> = mapOf("X-Mail-Secret" to secret, "Content-Type" to "application/json")): Pair<Int, Map<String, Any?>> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).POST(HttpRequest.BodyPublishers.ofString(body))
        headers.forEach { (k, v) -> req.header(k, v) }
        val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readValue(res.body())
    }

    @Test
    fun `sends with the secret, as the account`() {
        val port = serve()
        assertEquals(200 to mapOf<String, Any?>("id" to "sent1"), post(port))
        val (account, request) = sent.single()
        assertEquals(acct, account)
        assertEquals(SendRequest(to = "tess@example.org", subject = "Hi", text = "Hello", html = "<p>Hello</p>", sendId = "0b5b1a52-6c6e-4c1f"), request)
        // A retry says so, for the outbox to look in Gmail before it sends.
        assertEquals(200, post(port, body = message.replace("}", ""","retry":true}""")).first)
        assertEquals(true, sent.last().second.retry)
    }

    @Test
    fun `each send is logged as it starts and as it ends, by a hash of its send id, never an address or a subject (#664)`() {
        val port = serve()
        val ref = SendLog.ref("0b5b1a52-6c6e-4c1f")
        assertEquals(200, post(port).first)
        fails = SendRefusedException("tess@example.org was turned down")
        assertEquals(400, post(port).first)
        val sends = logged.filter { it.startsWith("Send $ref: ") }
        assertEquals("Send $ref: started, a message from Gmail account 1 with no files", sends[0])
        assertTrue(Regex("Send $ref: sent, in \\d+ ms").matches(sends[1]), sends[1])
        assertEquals("Send $ref: started, a message from Gmail account 1 with no files", sends[2])
        assertTrue(Regex("Send $ref: not sent \\(HTTP 400\\), in \\d+ ms").matches(sends[3]), sends[3])
        assertTrue(logged.none { "example" in it || "Hi" in it }, logged.toString())
    }

    @Test
    fun `an invitation's answer, change or cancellation is logged from the invitation's account, not the one asked for (#664)`() {
        // The invitation is in an account Mail doesn't show; the request names the one it does.
        val port = serve()
        val ref = SendLog.ref("0b5b1a52-6c6e-4c1f")
        val invite = """{"to":"","subject":"","text":"","html":"","sendId":"0b5b1a52-6c6e-4c1f","account":"me@example.com","invite":{"message":"imap:me@example.org:m:1","answer":"accepted"}}"""
        post(port, invite)
        val cancel = """{"to":"tess@example.org","subject":"","text":"","html":"","sendId":"0b5b1a52-6c6e-4c1f","account":"me@example.com","cancel":{"event":"e1","sequence":1}}"""
        assertEquals(400, post(port, cancel).first)
        val started = logged.filter { it.startsWith("Send $ref: started") }
        assertEquals(listOf("Send $ref: started, an invitation answer from an account not signed in to with no files", "Send $ref: started, a cancellation from the invitation's account with no files"), started)
    }

    @Test
    fun `a retry that only finds an earlier try's message says it had gone already`() {
        val port = serve(outbox = OnceOutbox(outbox, find = { _, _, _ -> Look() }))
        assertEquals(200 to mapOf<String, Any?>("id" to "sent1"), post(port))
        assertEquals(200 to mapOf<String, Any?>("id" to "sent1", "already" to true), post(port, body = message.replace("}", ""","retry":true}""")))
        assertEquals(1, sent.size)
    }

    @Test
    fun `without the secret, or with another, nothing is sent`() {
        val port = serve()
        assertEquals(403, post(port, headers = mapOf("Content-Type" to "application/json")).first)
        assertEquals(403, post(port, headers = mapOf("X-Mail-Secret" to "t".repeat(64), "Content-Type" to "application/json")).first)
        assertEquals(403, post(port, headers = mapOf("X-Mail-Secret" to secret.take(10), "Content-Type" to "application/json")).first)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a service started without a secret sends nothing, whatever is given`() {
        val port = serve(secret = null)
        val (status, body) = post(port)
        assertEquals(403, status)
        assertTrue((body["error"] as String).startsWith("Sending needs the Mail app's own service"))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `only JSON, as a page on another site can't send that here without asking first`() {
        val port = serve()
        assertEquals(415, post(port, headers = mapOf("X-Mail-Secret" to secret, "Content-Type" to "text/plain")).first)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `no other write, and the reads stay reads`() {
        val port = serve()
        assertEquals(405, post(port, path = "/api/threads").first)
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/send")).GET().build()
        assertEquals(404, http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    @Test
    fun `what isn't a message is refused`() {
        val port = serve()
        assertEquals(400, post(port, body = "{").first)
        assertEquals(400, post(port, body = """{"to":"x@example.org"}""").first)
        // Every send names itself, so it can't go twice.
        assertEquals(400, post(port, body = message.replace(""","sendId":"0b5b1a52-6c6e-4c1f"""", "")).first)
        assertEquals(400, post(port, body = message.replace("0b5b1a52-6c6e-4c1f", "short")).first)
        assertTrue(sent.isEmpty())
    }

    /** The status and body given to a client that sends all of [body] before it reads anything, and so finds a connection closed on it meanwhile. */
    private fun sentWhole(port: Int, request: String, body: ByteArray): Pair<Int, Map<String, Any?>> = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = 60_000
        val head = "$request HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nX-Mail-Secret: $secret\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        s.getOutputStream().apply { write(head.toByteArray()); write(body); flush() }
        val said = String(s.getInputStream().readAllBytes())
        said.split(' ')[1].toInt() to json.readValue(said.substringAfter("\r\n\r\n"))
    }

    @Test
    fun `a message or a draft too large is said so to an app still sending it (#823)`() {
        val port = serve()
        // More than the connection's own buffers hold beyond the limit, and made once: as a string it would be held three times.
        val large = ByteArray(60 * 1024 * 1024) { 'a'.code.toByte() }
        assertEquals(413 to mapOf<String, Any?>("error" to "This message is too large to send."), sentWhole(port, "POST /api/send", large))
        assertEquals(413 to mapOf<String, Any?>("error" to "This draft is too large to keep."), sentWhole(port, "PUT /api/drafts/0b5b1a52-6c6e-4c1f", large))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `refusals and Gmail's failures are told plainly`() {
        val port = serve()
        fails = SendRefusedException("Add someone to send this to, in To or Cc.")
        assertEquals(400 to mapOf<String, Any?>("error" to "Add someone to send this to, in To or Cc."), post(port))
        fails = SendUncertainException("Gmail answered HTTP 503")
        val (status, body) = post(port)
        assertEquals(502, status)
        assertEquals(true, body["uncertain"])
        assertTrue((body["error"] as String).contains("Look in Sent; Send again won't send it twice"))
        assertTrue("looked" !in body)
        // Looked for and not there: the person is asked.
        fails = SendUncertainException("The connection was lost. It isn't in Sent", looked = true)
        val (_, asked) = post(port)
        assertEquals(true to true, asked["uncertain"] to asked["looked"])
        assertEquals("The connection was lost. It isn't in Sent. Send again in the Outbox sends it now, a second time if it did.", asked["error"])
        fails = org.liberationdata.mail.gmail.SendTooSlowException()
        val (slowStatus, slow) = post(port)
        assertEquals(503, slowStatus)
        assertTrue((slow["error"] as String).contains("Nothing was sent"))
        assertTrue("uncertain" !in slow)
    }

    @Test
    fun `an address the server turned down, with an earlier try that may have gone, is told and not logged`() {
        val logged = Collections.synchronizedList(mutableListOf<String>())
        val port = ServerSocket(0).use { it.localPort }
        val refused = OnceOutbox({ _, _ -> throw fails!! }, find = { _, _, _ -> Look() })
        servers += ApiServer(store, null, port, outbox = refused, secret = secret, log = { logged += it }).also { it.start() }
        fails = SendUncertainException("the connection to iCloud Mail was lost while sending")
        post(port)
        fails = SendRefusedException("iCloud Mail wouldn't send to tess@example.org. Check the address; nothing was sent.")
        val (_, body) = post(port, body = message.replace("}", ""","retry":true,"anyway":true}"""))
        assertTrue((body["error"] as String).startsWith("The first try's answer was lost, and sending it again didn't work. iCloud Mail wouldn't send to tess@example.org. Check the address. Mail didn't find it in Sent"), body.toString())
        assertEquals(2, logged.count { "may have gone" in it }, logged.toString())
        assertTrue(logged.none { "tess@" in it }, logged.toString())
    }

    @Test
    fun `Gmail refusing the sign-in says so, not to try again in a moment`() {
        val port = serve()
        fails = org.liberationdata.mail.gmail.GmailException(403, "Gmail HTTP 403: insufficientPermissions")
        val (status, body) = post(port)
        assertEquals(502, status)
        assertTrue((body["error"] as String).contains("sign-in"), body["error"] as String)
        assertTrue("uncertain" !in body)
    }

    @Test
    fun `only a sign-in Google withdrew asks to sign in again - a failure of the moment asks to try again`() {
        val port = serve()
        fun said(e: Exception): String {
            fails = e
            val (status, body) = post(port)
            assertEquals(502, status)
            assertTrue("uncertain" !in body)
            return body["error"] as String
        }
        val ended = "Gmail no longer accepts Mail's sign-in, so nothing was sent. Sign in to me@example.com again in Settings › Accounts."
        assertEquals(ended, said(SignInEndedException("Refreshing the OAuth token failed: HTTP 400 invalid_grant")))
        assertEquals(ended, said(GmailException(401, "Gmail HTTP 401: authError")))
        // Google down, or no connection to it.
        assertEquals("Gmail couldn't check Mail's sign-in just now. Nothing was sent; try again in a moment.", said(IllegalStateException("Refreshing the OAuth token failed: HTTP 503 ")))
        assertEquals("Mail couldn't reach Gmail. Nothing was sent; try again.", said(java.net.ConnectException()))
        // A rate limit that outlasted the tries is a 403 too.
        assertEquals("Gmail didn't send it (HTTP 403). Try again in a moment.", said(GmailException(403, "Gmail HTTP 403 userRateLimitExceeded after 2 attempts")))
    }

    @Test
    fun `a service with no Gmail can't send`() {
        assertEquals(503, post(serve(outbox = null)).first)
    }
}
