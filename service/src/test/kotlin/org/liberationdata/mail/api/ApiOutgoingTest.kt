package org.liberationdata.mail.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.OutgoingFiles
import org.liberationdata.mail.store.Samples
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.io.path.listDirectoryEntries
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The files to send over the API (#137): kept only for the app, given back only by id. */
class ApiOutgoingTest {
    private val dir = Files.createTempDirectory("api-outgoing-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val secret = "s".repeat(64)
    private val files = ContentFiles(dir)
    private val outgoing = OutgoingFiles(store, dir, oneFile = 300_000)
    private val sent = mutableListOf<SendRequest>()
    private val outbox = object : Outbox {
        override fun send(account: String, request: SendRequest): String = "sent1".also { sent += request }
        override fun filesLimit(account: String): Long = 1234
    }
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, files = files, outbox = outbox, secret = secret, outgoing = outgoing, log = { logged += it }).also { it.start() }
    private val http = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()
    private val m = Ids.message(acct, "m1")

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        val other = Ids.account("other@example.com")
        fun file(message: String, n: Int, account: String, path: String?) =
            AttachmentNode("$message:a:$n", message, account, Ids.thread(account, "t"), 1, "$n", null, "Kiwi $n.pdf", "text/html", 3, inline = false, listed = true, localPath = path)
        val o = Ids.message(other, "o1")
        store.saveContent(listOf(
            MailStore.Content(m, Ids.thread(acct, "t"), null, listOf(file(m, 1, acct, files.saveFile("$m:a:1", Samples.pdf(pages = 1))), file(m, 2, acct, null))),
            MailStore.Content(o, Ids.thread(other, "t"), null, listOf(file(o, 1, other, files.saveFile("$o:a:1", ByteArray(3))))),
        ))
    }

    @AfterTest
    fun stop() {
        server.stop()
        store.close()
    }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")

    private fun ask(method: String, path: String, body: ByteArray? = null, with: String? = secret): HttpResponse<ByteArray> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofInputStream { it.inputStream() } } ?: HttpRequest.BodyPublishers.noBody())
        if (with != null) req.header("X-Mail-Secret", with)
        return http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray())
    }
    private fun HttpResponse<ByteArray>.json(): JsonNode = json.readTree(body())
    private fun HttpResponse<ByteArray>.said() = statusCode() to json().path("error").asText()
    private fun onDisk() = dir.resolve("outgoing").listDirectoryEntries().size

    @Test
    fun `a file is kept with what the service says of it, and given back by its id alone`() {
        val png = Samples.picture(20, 20)
        val res = ask("POST", "/api/outgoing?name=${enc("Σάββατο & Κυριακή.txt")}", png)
        assertEquals(200, res.statusCode())
        val f = res.json()
        assertEquals(setOf("id", "name", "type", "size", "kind"), f.fieldNames().asSequence().toSet())
        assertEquals(listOf("Σάββατο & Κυριακή.txt", "image/jpeg", "${png.size}", "photo"), listOf("name", "type", "size", "kind").map { f[it].asText() })
        val id = f["id"].asText()
        val got = ask("GET", "/api/outgoing/$id/content", with = null)
        assertContentEquals(png, got.body())
        assertEquals(listOf("image/jpeg", "nosniff"), listOf("Content-Type", "X-Content-Type-Options").map { got.headers().firstValue(it).get() })
        val listed = ask("GET", "/api/outgoing?ids=$id,${"0".repeat(8)}-0000-0000-0000-000000000000,..").json()
        assertEquals(f, listed["files"].single())
        assertEquals(2, listed["missing"].size())
        assertEquals(400, ask("POST", "/api/outgoing", png).statusCode())
        assertTrue(logged.none { "Σάββατο" in it })
    }

    @Test
    fun `a page that could run is only ever saved`() {
        val id = ask("POST", "/api/outgoing?name=a.html", "<script>alert(1)</script>".toByteArray()).json()["id"].asText()
        val h = ask("GET", "/api/outgoing/$id/content").headers()
        assertTrue(h.firstValue("Content-Disposition").get().startsWith("attachment"))
        assertTrue(h.firstValue("Content-Security-Policy").get().startsWith("sandbox"))
    }

    @Test
    fun `without the app's secret nothing is kept`() {
        for (with in listOf(null, "x".repeat(64))) for (q in listOf("name=a.txt", "attachment=${enc("$m:a:1")}")) {
            assertEquals(403 to "Only the Mail app can attach files.", ask("POST", "/api/outgoing?$q", ByteArray(9), with).said())
        }
        assertEquals(0, onDisk())
    }

    @Test
    fun `one too big is said so though it was still being sent`() {
        val words = "This file is over 0.3 MB, more than Mail can attach. Send a link to it instead."
        assertEquals(413 to words, ask("POST", "/api/outgoing?name=a.bin", ByteArray(5_000_000)).said())
        assertEquals(0, onDisk())
    }

    @Test
    fun `a received file is attached by its id, by what it is here, and only one shown`() {
        val f = ask("POST", "/api/outgoing?attachment=${enc("$m:a:1")}")
        assertEquals(200, f.statusCode(), String(f.body()))
        assertEquals(listOf("Kiwi 1.pdf", "application/pdf", "pdf"), listOf("name", "type", "kind").map { f.json()[it].asText() })
        assertEquals(404 to "“Kiwi 2.pdf” isn't on this computer, and Gmail no longer has it, so it can't be attached.", ask("POST", "/api/outgoing?attachment=${enc("$m:a:2")}").said())
        for (id in listOf("${Ids.message(Ids.account("other@example.com"), "o1")}:a:1", "nothing", "../mail.db")) {
            assertEquals(404 to "That file isn't in Mail any more, so it can't be attached.", ask("POST", "/api/outgoing?attachment=${enc(id)}").said(), id)
        }
        assertEquals(1, onDisk())
    }

    @Test
    fun `a PDF to send has a thumbnail and pages, as a received one does (#148)`() {
        val pdf = ask("POST", "/api/outgoing?name=plan.pdf", Samples.pdf(pages = 2)).json()["id"].asText()
        val thumb = ask("GET", "/api/outgoing/$pdf/thumb", with = null)
        assertEquals(listOf("200", "image/jpeg", "nosniff"), listOf("${thumb.statusCode()}", thumb.headers().firstValue("Content-Type").get(), thumb.headers().firstValue("X-Content-Type-Options").get()))
        assertContentEquals(thumb.body(), ask("GET", "/api/outgoing/$pdf/thumb").body())
        assertEquals("""{"count":2,"of":2}""", ask("GET", "/api/outgoing/$pdf/pages").json().toString())
        val first = ask("GET", "/api/outgoing/$pdf/pages/0")
        assertEquals("image/jpeg", first.headers().firstValue("Content-Type").get())
        assertTrue(first.body().size > thumb.body().size)
        for (n in listOf("2", "-1", "x", "20", "0/1")) assertEquals(404, ask("GET", "/api/outgoing/$pdf/pages/$n").statusCode(), n)
        assertEquals(404, ask("GET", "/api/outgoing/$pdf/thumb/0").statusCode())

        val text = ask("POST", "/api/outgoing?name=a.txt", "hello".toByteArray()).json()["id"].asText()
        for (what in listOf("thumb", "pages", "pages/0")) assertEquals(404, ask("GET", "/api/outgoing/$text/$what").statusCode(), what)
        // Says it is a PDF and can't be drawn: no picture, and Quick Look says so.
        val broken = ask("POST", "/api/outgoing?name=broken.pdf", "%PDF-1.7 no more".toByteArray()).json()["id"].asText()
        assertEquals(404 to "no thumbnail", ask("GET", "/api/outgoing/$broken/thumb").said())
        assertEquals(422 to "This PDF can’t be shown here. Open it in another app.", ask("GET", "/api/outgoing/$broken/pages").said())
    }

    @Test
    fun `a PDF to send that is gone has no picture or pages, though they were drawn (#148)`() {
        val pdf = ask("POST", "/api/outgoing?name=plan.pdf", Samples.pdf(pages = 1)).json()["id"].asText()
        val drawn = listOf("thumb", "pages", "pages/0")
        for (what in drawn) assertEquals(200, ask("GET", "/api/outgoing/$pdf/$what").statusCode(), what)
        Files.delete(dir.resolve("outgoing/$pdf"))
        for (what in drawn) assertEquals(404 to "no such file", ask("GET", "/api/outgoing/$pdf/$what").said(), what)
    }

    @Test
    fun `no path and no other address gives anything`() {
        for (path in listOf("..%2Fmail.db/content", "%2e%2e/mail.db/content", "../mail.db", "x/content", "x/thumb", "..%2Fmail.db/pages", "x/pages/0", "${"0".repeat(8)}-0000-0000-0000-000000000000/content", "content")) {
            assertEquals(404, ask("GET", "/api/outgoing/$path").statusCode(), path)
        }
        for ((method, path) in listOf("DELETE" to "/api/outgoing/x", "PUT" to "/api/outgoing", "POST" to "/api/outgoing/x/content")) assertEquals(405, ask(method, path, ByteArray(1)).statusCode())
    }

    @Test
    fun `an account's limit is its outbox's, and one not signed in has none`() {
        assertEquals("""{"account":"me@example.com","bytes":1234,"file":300000}""", ask("GET", "/api/outgoing/limit?account=me%40example.com").json().toString())
        assertEquals(404, ask("GET", "/api/outgoing/limit?account=eve%40example.com").statusCode())
        assertEquals(400, ask("GET", "/api/outgoing/limit").statusCode())
    }

    @Test
    fun `a send names its files by their ids, and nothing else`() {
        val id = ask("POST", "/api/outgoing?name=a.txt", ByteArray(3)).json()["id"].asText()
        fun send(files: String): Int {
            val body = """{"to":"tess@example.org","subject":"Hi","text":"Hi","html":"Hi","sendId":"0b5b1a52-6c6e-4c1f-8a7d","attachments":$files}"""
            val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/send")).header("Content-Type", "application/json").header("X-Mail-Secret", secret).POST(HttpRequest.BodyPublishers.ofString(body)).build()
            return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode()
        }
        for (bad in listOf("""["../mail.db"]""", """["/etc/passwd"]""", """"$id"""", List(101) { "\"$id\"" }.toString())) assertEquals(400, send(bad), bad)
        assertTrue(sent.isEmpty())
        assertEquals(200, send("""["$id"]"""))
        assertEquals(listOf(id), sent.single().attachments)
    }
}
