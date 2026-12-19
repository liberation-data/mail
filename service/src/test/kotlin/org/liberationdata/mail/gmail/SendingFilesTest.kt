package org.liberationdata.mail.gmail

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.DraftCopyNode
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.OutgoingFiles
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Base64
import java.util.Properties
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Files through a made-up Gmail on this computer: a small message in the JSON, a big one by the upload address. */
class SendingFilesTest {
    private class Asked(val path: String, val query: String?, val about: JsonNode, val message: ByteArray)

    private val json = jacksonObjectMapper()
    private val dir = Files.createTempDirectory("sending-files-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val files = OutgoingFiles(store, dir)
    private val asked = java.util.Collections.synchronizedList(mutableListOf<Asked>())
    private val answers = ArrayDeque<Int>()
    private var draftMessage = "dm1"
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = ex.requestBody.readAllBytes()
            val status = if (ex.requestMethod == "POST") {
                val type = ex.requestHeaders.getFirst("Content-Type")
                asked += if (type.startsWith("multipart/related")) {
                    // Read as Google's guide has it: the JSON part, then the message.
                    val boundary = type.substringAfter("boundary=\"").substringBefore("\"")
                    val (_, about, message) = String(body, Charsets.ISO_8859_1).split("--$boundary\r\n", "\r\n--$boundary--\r\n").also { assertEquals(4, it.size) }
                    assertTrue(about.startsWith("Content-Type: application/json; charset=UTF-8\r\n\r\n"))
                    assertTrue(message.startsWith("Content-Type: message/rfc822\r\n\r\n"))
                    Asked(path, ex.requestURI.query, json.readTree(about.substringAfter("\r\n\r\n")), message.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                } else {
                    val about = json.readTree(body)
                    Asked(path, ex.requestURI.query, about, Base64.getUrlDecoder().decode((if (about.has("message")) about["message"] else about)["raw"].asText()))
                }
                answers.removeFirstOrNull() ?: 200
            } else 200
            val answer = (if (ex.requestMethod == "GET") """{"id":"r1","message":{"id":"$draftMessage"}}""" else if (status == 200) """{"id":"sent1"}""" else "{}").toByteArray()
            ex.sendResponseHeaders(status, answer.size.toLong())
            ex.responseBody.use { it.write(answer) }
        }
        server.start()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        server.stop(0)
        store.close()
        dir.deleteRecursively()
    }

    private fun outbox(port: Int = server.address.port): GmailOutbox {
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/refresh","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        return GmailOutbox(GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:$port/gmail/v1/users/me"), store, nameFor = { "Ada" }, filesOf = files::forSending)
    }

    private fun attach(name: String, size: Int) = Random(size).nextBytes(size).let { files.keep(name, it.inputStream()).id to it }
    private fun request(vararg ids: String) = SendRequest(to = "tess@example.org", subject = "Plans", text = "Hi", html = "<p>Hi</p>", sendId = "0b5b1a52-6c6e-4c1f", attachments = ids.toList())
    private fun filesIn(message: ByteArray) = (MimeMessage(Session.getInstance(Properties()), message.inputStream()).content as MimeMultipart)
        .let { m -> (1 until m.count).map { i -> m.getBodyPart(i).let { it.fileName to it.inputStream.readAllBytes() } } }

    @Test
    fun `a small message goes in the JSON, its files with it`() {
        val (id, content) = attach("Χάρτης.bin", 20_000)
        assertEquals("sent1", outbox().send(acct, request(id)))
        val one = asked.single()
        assertEquals("/gmail/v1/users/me/messages/send", one.path)
        val (name, got) = filesIn(one.message).single()
        assertEquals("Χάρτης.bin", name)
        assertContentEquals(content, got)
    }

    @Test
    fun `a big one goes by the upload address, whole, and whole again when Gmail was busy`() {
        val (a, big) = attach("a.bin", 6_000_000)
        val (b, small) = attach("b.bin", 10)
        answers += 429
        assertEquals("sent1", outbox().send(acct, request(a, b)))
        assertEquals(2, asked.size)
        for (one in asked) {
            assertEquals("/upload/gmail/v1/users/me/messages/send" to "uploadType=multipart", one.path to one.query)
            assertEquals("{}", one.about.toString())
            val got = filesIn(one.message)
            assertEquals(listOf("a.bin", "b.bin"), got.map { it.first })
            assertContentEquals(big, got[0].second)
            assertContentEquals(small, got[1].second)
        }
        assertContentEquals(asked[0].message, asked[1].message)
    }

    @Test
    fun `an upload Gmail failed at once it was whole may have gone, and isn't tried again`() {
        val (a, _) = attach("a.bin", 6_000_000)
        answers += 500
        assertFailsWith<SendUncertainException> { outbox().send(acct, request(a)) }
        assertEquals(1, asked.size)
    }

    @Test
    fun `an upload cut off part way surely didn't go`() {
        val (a, _) = attach("a.bin", 24_000_000)
        ServerSocket(0).use { socket ->
            Thread {
                runCatching {
                    while (true) socket.accept().use { c ->
                        c.getInputStream().readNBytes(100_000)
                        // Closed with more on its way: the connection is reset.
                        c.setSoLinger(true, 0)
                    }
                }
            }.apply { isDaemon = true; start() }
            val e = assertFailsWith<NotSentException> { outbox(socket.localPort).send(acct, request(a)) }
            assertContains(e.message!!, "Nothing was sent: the connection to Gmail was lost")
        }
    }

    @Test
    fun `a file changed as it goes stops the upload, and Gmail never has a whole message`() {
        val (a, _) = attach("a.bin", 6_000_000)
        val token = dir.resolve("token.json").also { outbox() }
        // As though it changed, its size kept, once it had been looked through.
        val changed: FilesOf = { ids -> files.forSending(ids).map { it.copy(sha256 = "0".repeat(64)) } }
        val out = GmailOutbox(GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail/v1/users/me"), store, nameFor = { "Ada" }, filesOf = changed)
        assertContains(assertFailsWith<NotSentException> { out.send(acct, request(a)) }.message!!, "“a.bin” isn't on this computer any more, or has changed")
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `nothing is sent without a file, nor with more of them than Gmail takes`() {
        val (a, _) = attach("a.bin", 10)
        Files.delete(files.file(a)!!.second)
        assertContains(assertFailsWith<SendRefusedException> { outbox().send(acct, request(a)) }.message!!, "“a.bin” isn't on this computer any more")
        val most = GmailOutbox.FILE_LIMIT.toInt()
        val (b, _) = attach("b.bin", most - 10)
        val (c, _) = attach("c.bin", 11)
        assertEquals(
            "The files are 25.0 MB together, and Gmail takes 25.0 MB at most, so nothing was sent. Remove one, or send it another way.",
            assertFailsWith<SendRefusedException> { outbox().send(acct, request(b, c)) }.message,
        )
        // An outbox with no files to give never sends a message that names some.
        assertFailsWith<SendRefusedException> { GmailOutbox(GmailClient(OAuthToken(dir.resolve("token.json")), base = "http://127.0.0.1:1"), store).send(acct, request(c)) }
        assertTrue(asked.isEmpty())
        assertEquals(most.toLong(), outbox().filesLimit(acct))
    }

    @Test
    fun `sent from its copy in Drafts made before it had files, it goes with them`() {
        val (a, big) = attach("a.bin", 6_000_000)
        val draft = "7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c8d"
        store.saveDraftIfNewer(DraftNode(id = draft, rev = 2, account = acct, kind = "new", route = "new", attachments = listOf(a), modifiedAt = 1))
        store.saveDraftCopy(DraftCopyNode(DraftCopyNode.idOf(draft, acct), draft, acct, "<d-1.mail@example.com>", "r1", "dm1", 1))
        outbox().send(acct, request(a).copy(draft = draft))
        val one = asked.single()
        assertEquals("/upload/gmail/v1/users/me/drafts/send", one.path)
        assertEquals("""{"id":"r1","message":{}}""", one.about.toString())
        assertContentEquals(big, filesIn(one.message).single().second)
    }
}
