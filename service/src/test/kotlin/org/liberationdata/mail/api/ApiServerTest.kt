package org.liberationdata.mail.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Samples
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The API over a temp store of made-up mail. */
class ApiServerTest {
    private val dir = Files.createTempDirectory("api-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val port = ServerSocket(0).use { it.localPort }
    private val files = ContentFiles(dir.resolve("data"))
    private val index = SearchIndex(dir.resolve("search.db"))
    private val server = ApiServer(store, null, port, files = files, search = index, heartbeatMillis = 200, coalesceMillis = 50,
        gather = { millis -> burst?.await(20, java.util.concurrent.TimeUnit.SECONDS) ?: Thread.sleep(millis) })
    /** Set: the events stream gathers until it opens, not for its 50 ms, so a burst written on a loaded machine is still one (#346). */
    @Volatile private var burst: java.util.concurrent.CountDownLatch? = null
    private val http = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com", phase = "ready", historyId = "42"))
        fun gm(id: String, thread: String, at: Long, labels: List<String>, from: String) =
            GmailMessage(id, thread, labels, "snippet $id", at, 100, "text/plain", mapOf("from" to from, "to" to "Me <me@example.com>", "subject" to "About $thread"))
        store.saveFetched(acct, listOf(
            Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX"), "Ada <ada@example.org>")),
            Mapping.parse(acct, gm("m2", "t1", 3000, listOf("INBOX", "UNREAD"), "me@example.com")),
            Mapping.parse(acct, gm("m3", "t2", 2000, listOf("INBOX", "CATEGORY_PROMOTIONS"), "News <news@example.com>")),
            Mapping.parse(acct, gm("m4", "t3", 500, listOf("INBOX"), "Bo <bo@example.net>")),
        ))
        // m2 has its body: HTML with a remote picture and one of its own, and a PDF on disk.
        val m2 = Ids.message(acct, "m2")
        val t1 = Ids.thread(acct, "t1")
        val body = BodyNode(m2, t1, acct, 3000, "About t1", "Me", "The kiwi plan, in words.", true, files.saveHtml(m2, """<p onclick="x()">The <b>kiwi</b> plan<img src="https://x.example/t.gif"><img src="cid:pic"></p><script>alert(1)</script>"""))
        store.saveContent(listOf(MailStore.Content(m2, t1, body, listOf(
            AttachmentNode("$m2:a:1", m2, acct, t1, 3000, "1", null, "Plan + notes.pdf", "application/pdf", 3, inline = false, listed = true, localPath = files.saveFile("$m2:a:1", "PDF".toByteArray())),
            AttachmentNode("$m2:a:2", m2, acct, t1, 3000, "2", null, "pic.png", "image/png", 3, contentId = "pic", inline = true, listed = false, localPath = files.saveFile("$m2:a:2", "PNG".toByteArray())),
            AttachmentNode("$m2:a:3", m2, acct, t1, 3000, "3", null, "page.html", "text/html", 3, inline = false, listed = true, localPath = files.saveFile("$m2:a:3", "<script>alert(1)</script>".toByteArray())),
            AttachmentNode("$m2:a:4", m2, acct, t1, 3000, "4", null, "photo.jpg", "image/jpeg", 3, inline = false, listed = true, localPath = files.saveFile("$m2:a:4", Samples.picture(600, 400)),
                thumbPath = files.saveThumb("$m2:a:4", Samples.picture(256, 171))),
            AttachmentNode("$m2:a:5", m2, acct, t1, 3000, "5", null, "deck.pdf", "application/pdf", 3, inline = false, listed = true, localPath = files.saveFile("$m2:a:5", Samples.pdf(pages = 2))),
            // Not in the files list: only served, to show how a picture the window shows, and one it doesn't, are sent.
            AttachmentNode("$m2:a:6", m2, acct, t1, 3000, "6", null, "x.avif", "image/avif", 3, inline = false, listed = false, localPath = files.saveFile("$m2:a:6", "<html><script>alert(1)</script>".toByteArray())),
            AttachmentNode("$m2:a:7", m2, acct, t1, 3000, "7", null, "IMG_7.heic", "image/heic", 3, inline = false, listed = false, localPath = files.saveFile("$m2:a:7", "HEIC".toByteArray())),
            // Types padded or with parameters: read as FileKind reads them, and sent as the base type only.
            AttachmentNode("$m2:a:8", m2, acct, t1, 3000, "8", null, "padded.pdf", " Application/PDF ; name=\"x\"", 3, inline = false, listed = false, localPath = files.saveFile("$m2:a:8", "PDF".toByteArray())),
            AttachmentNode("$m2:a:9", m2, acct, t1, 3000, "9", null, "pic.png", "image/png; x=\"<script>\"", 3, inline = false, listed = false, localPath = files.saveFile("$m2:a:9", "PNG".toByteArray())),
        ))))
        // Another account's file, not signed in here: never served.
        val other = Ids.account("other@example.com")
        val om = Ids.message(other, "o1")
        store.saveContent(listOf(MailStore.Content(om, Ids.thread(other, "t9"), null, listOf(
            AttachmentNode("$om:a:1", om, other, Ids.thread(other, "t9"), 3000, "1", null, "x.jpg", "image/jpeg", 3, inline = false, listed = true,
                localPath = files.saveFile("$om:a:1", Samples.picture(10, 10)), thumbPath = files.saveThumb("$om:a:1", Samples.picture(10, 10))),
        ))))
        index.index(listOf(body))
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop()
        index.close()
        store.close()
    }

    private fun raw(path: String): HttpResponse<ByteArray> =
        http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofByteArray())

    private fun enc(s: String) = java.net.URLEncoder.encode(s, Charsets.UTF_8)

    private fun get(path: String): Pair<Int, Map<String, Any?>> {
        val res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofString())
        @Suppress("UNCHECKED_CAST")
        return res.statusCode() to json.readValue(res.body(), Map::class.java) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a message's Reply-To is given by address, only when it has one (#272)`() {
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m9", "t9", listOf("INBOX"), "s", 9000, 100, "text/plain",
            mapOf("from" to "Ada <ada@example.org>", "to" to "me@example.com", "reply-to" to "List <List@example.org>", "subject" to "Rides")))))
        val threads = get("/api/threads?place=inbox").second["threads"] as List<Map<String, Any?>>
        val messages = threads.flatMap { it["messages"] as List<Map<String, Any?>> }.associateBy { it["id"] }
        assertEquals(listOf(mapOf("email" to "list@example.org", "name" to null)), messages[Ids.message(acct, "m9")]!!["replyTo"])
        assertFalse(messages[Ids.message(acct, "m1")]!!.containsKey("replyTo"))
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `threads by place, newest first, with their messages`() {
        val (status, body) = get("/api/threads?place=inbox&limit=1")
        assertEquals(200, status)
        assertEquals("me@example.com", body["me"])
        val threads = body["threads"] as List<Map<String, Any?>>
        val t = threads.single()
        assertEquals(Ids.thread(acct, "t1"), t["id"])
        assertEquals("About t1", t["subject"])
        assertEquals(true, t["unread"])
        assertEquals(2, t["messageCount"])
        val messages = t["messages"] as List<Map<String, Any?>>
        assertEquals(listOf("snippet m1", "snippet m2"), messages.map { it["snippet"] })
        assertEquals(mapOf("email" to "ada@example.org", "name" to "Ada"), messages[0]["from"])
        // A recipient's name comes from the Person node; what the message itself calls them is given beside it.
        assertEquals(listOf(mapOf("email" to "me@example.com", "name" to "Me", "given" to "Me")), messages[0]["to"])
        assertEquals("1970-01-01T00:00:03.000Z", (t["latest"] as Map<String, Any?>)["at"])
        assertEquals("3000:" + Ids.thread(acct, "t1"), body["next"])
        assertEquals(2, body["total"])

        val page2 = get("/api/threads?place=inbox&limit=1&before=3000").second["threads"] as List<Map<String, Any?>>
        assertEquals(listOf(Ids.thread(acct, "t3")), page2.map { it["id"] })
        val quiet = get("/api/threads?place=quiet").second["threads"] as List<Map<String, Any?>>
        assertEquals(listOf("newsletter"), quiet.map { it["quiet"] })

        val (one, thread) = get("/api/threads/" + java.net.URLEncoder.encode(Ids.thread(acct, "t2"), Charsets.UTF_8))
        assertEquals(200, one)
        assertEquals("About t2", thread["subject"])
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a place's first page through a thread far down - one run of rows, the next page after it, and the plain page when it can't be reached`() {
        // t1 (3000) is above these, t3 (500) below them; two of them at one time.
        store.saveFetched(acct, (1..600).map { i ->
            Mapping.parse(acct, GmailMessage("n$i", "n$i", listOf("INBOX"), "s", 2900L - (if (i == 70) 69 else i), 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "to" to "me@example.com", "subject" to "N $i")))
        })
        fun page(through: String, rest: String = "&limit=20") = get("/api/threads?place=inbox$rest&through=$through").second
        fun ids(body: Map<String, Any?>) = (body["threads"] as List<Map<String, Any?>>).map { it["id"] as String }
        fun t(id: String) = enc(Ids.thread(acct, id))
        val plain = ids(get("/api/threads?place=inbox&limit=20").second)
        assertEquals(20, plain.size)

        val body = page(t("n69"))
        assertEquals(true, body["through"])
        // t1, n1 to n70 (as old as n69), and 50 after.
        assertEquals(listOf(Ids.thread(acct, "t1")) + (1..68).map { Ids.thread(acct, "n$it") }, ids(body).take(69))
        assertEquals(listOf(Ids.thread(acct, "n70"), Ids.thread(acct, "n69")), ids(body).subList(69, 71))
        assertEquals(71 + 50, ids(body).size)
        val after = ids(get("/api/threads?place=inbox&limit=20&before=${enc(body["next"] as String)}").second)
        assertEquals(Ids.thread(acct, "n121"), after.first())
        // A row's threads: its newest, as that is where the row is. Near the top, no fewer than a page.
        assertEquals(1 + 30 + 50, ids(page("${t("n300")},${t("gone")},${t("n30")}")).size)
        assertEquals(1 + 2 + 50, ids(page(t("n2"))).size)
        assertEquals(100, ids(page(t("n2"), "&limit=100")).size)
        // As far down as it goes, and one further; not in this place; gone; not a first page.
        assertEquals(500 + 50, ids(page(t("n499"))).size)
        for (b in listOf(page(t("n500")), page(t("t2")), page(t("gone")))) {
            assertEquals(false, b["through"])
            assertEquals(plain, ids(b))
            assertEquals("2881:" + Ids.thread(acct, "n19"), b["next"])
        }
        assertEquals(20, ids(page(t("n69"), "&limit=20&before=2890")).size)
        assertFalse("through" in get("/api/threads?place=inbox&limit=20").second)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `status, and what is refused`() {
        val (ready, said) = get("/api/ready")
        assertEquals(200, ready)
        assertEquals(mapOf("service" to "mail", "ready" to true), said)
        val (status, body) = get("/api/sync/status")
        assertEquals(200, status)
        assertEquals("42", body["historyId"])
        assertEquals(3, (body["stored"] as Map<String, Any?>)["threads"])
        assertEquals(mapOf("inbox" to 2, "quiet" to 1, "flagged" to 0, "sent" to 0, "drafts" to 0, "archive" to 0, "trash" to 0, "media" to 1), body["places"])
        assertEquals(1, ((body["content"] as Map<String, Any?>)["stored"] as Map<String, Any?>)["bodies"])
        // Light: the same, without the counts, for the app's sign-in check.
        val (lightStatus, light) = get("/api/sync/status?light=1")
        assertEquals(200, lightStatus)
        assertEquals(body.keys, light.keys)
        assertEquals("42", light["historyId"])
        assertEquals(null, light["stored"])
        assertEquals(null, light["places"])
        assertTrue("lastError" in light && "lastSyncAt" in light)
        assertEquals(null, (light["content"] as Map<String, Any?>)["stored"])
        assertEquals(listOf("me@example.com"), (light["accounts"] as List<Map<String, Any?>>).map { it["account"] })
        assertEquals(null, (light["accounts"] as List<Map<String, Any?>>).single()["stored"])
        assertEquals(400, get("/api/threads?place=spam").first)
        assertEquals(404, get("/api/threads/nope").first)
        assertEquals(404, get("/api/nothing").first)
        // A page on another site that resolves its name to this machine is not answered.
        // The ready check too, though it reads nothing.
        for (path in listOf("/api/sync/status", "/api/ready")) java.net.Socket("127.0.0.1", port).use { sock ->
            sock.getOutputStream().write("GET $path HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n".toByteArray())
            assertEquals("HTTP/1.1 403", sock.getInputStream().bufferedReader().readLine().take(12))
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `threads by id, for what changed, and the files each message lists`() {
        val t1 = Ids.thread(acct, "t1")
        val (status, body) = get("/api/threads?ids=${enc(t1)},${enc(Ids.thread(acct, "gone"))}")
        assertEquals(200, status)
        val t = (body["threads"] as List<Map<String, Any?>>).single()
        assertEquals(t1, t["id"])
        assertEquals(listOf(Ids.thread(acct, "gone")), body["missing"])
        val files = (t["messages"] as List<Map<String, Any?>>).last()["attachments"] as List<Map<String, Any?>>
        // Listed files only: the picture shown in the body is not one.
        assertEquals(listOf("Plan + notes.pdf", "page.html", "photo.jpg", "deck.pdf"), files.map { it["name"] })
        // Which have a thumbnail to load.
        assertEquals(listOf(false, false, true, false), files.map { it["thumb"] })
        // What each is, as the service decides it once (HTML is a file, never text).
        assertEquals(listOf("pdf", "file", "photo", "pdf"), files.map { it["kind"] })
        assertEquals(listOf(t1), (get("/api/threads?place=media").second["threads"] as List<Map<String, Any?>>).map { it["id"] })
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a message whose HTML is gone from the disk still lists its files, whether it can be fetched again or not`() {
        fun listed() = ((get("/api/threads?ids=${enc(Ids.thread(acct, "t1"))}").second["threads"] as List<Map<String, Any?>>).single()["messages"] as List<Map<String, Any?>>).last()["attachments"] as List<*>
        val m2 = Ids.message(acct, "m2")
        store.forgetHtml(listOf(m2))
        assertEquals(4, listed().size)
        store.markBodyless(listOf(m2))
        assertEquals(4, listed().size)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `bodies come made safe, with pictures of its own served here`() {
        val (status, body) = get("/api/threads/${enc(Ids.thread(acct, "t1"))}/bodies")
        assertEquals(200, status)
        val messages = body["messages"] as List<Map<String, Any?>>
        assertEquals(listOf(Ids.message(acct, "m1"), Ids.message(acct, "m2")), messages.map { it["id"] })
        val m1 = messages[0]
        assertEquals(null, m1["html"])
        assertEquals(false, m1["fetched"])
        val m2 = messages[1]
        val html = m2["html"] as String
        assertEquals(true, m2["remoteImages"])
        assertEquals("The kiwi plan, in words.", m2["text"])
        assertTrue("<b>kiwi</b>" in html)
        assertFalse("script" in html || "onclick" in html)
        assertTrue("""data-remote-src="https://x.example/t.gif"""" in html)
        assertTrue("""src="/api/attachments/${enc("${Ids.message(acct, "m2")}:a:2")}/content"""" in html, html)
        // The one in its text that isn't among its files (#149); one with none says nothing of them.
        assertEquals(listOf("${Ids.message(acct, "m2")}:a:2"), (m2["pictures"] as List<Map<String, Any?>>).map { it["id"] })
        assertFalse("pictures" in m1)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a body's pictures are only those not among its files, and only pictures`() {
        val m3 = Ids.message(acct, "m3")
        val t2 = Ids.thread(acct, "t2")
        fun file(n: Int, name: String, type: String, listed: Boolean) =
            AttachmentNode("$m3:a:$n", m3, acct, t2, 2000, "$n", null, name, type, 3, contentId = "c$n", inline = true, listed = listed)
        store.saveContent(listOf(MailStore.Content(m3, t2, null, listOf(
            file(1, "photo.jpg", "image/jpeg", true), file(2, "logo.png", "Image/PNG", false), file(3, "style.css", "text/css", false),
        ))))
        val message = (get("/api/threads/${enc(t2)}/bodies").second["messages"] as List<Map<String, Any?>>).single()
        assertEquals(listOf("logo.png"), (message["pictures"] as List<Map<String, Any?>>).map { it["name"] })
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a message whose body can't be had counts as fetched, so its snippet is all there is, but a draft doesn't, so it isn't opened as if whole`() {
        val parsed = Mapping.parse(acct, GmailMessage("d1", "t4", listOf("DRAFT"), "Hi Te", 4000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "From the phone")))
        store.saveFetched(acct, listOf(parsed))
        store.markBodyless(listOf(Ids.message(acct, "d1"), Ids.message(acct, "m4")))
        fun fetched(thread: String) = (get("/api/threads/${enc(Ids.thread(acct, thread))}/bodies").second["messages"] as List<Map<String, Any?>>).single()["fetched"]
        assertEquals(true, fetched("t3"))
        assertEquals(false, fetched("t4"))
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a draft made elsewhere with words that aren't in what is given says so, so Compose can (#438)`() {
        val d1 = Ids.message(acct, "d1")
        val t4 = Ids.thread(acct, "t4")
        val html = files.saveHtml(d1, "<p>Hi Tess</p>")
        val body = BodyNode(id = d1, threadId = t4, account = acct, text = "Hi Tess", plain = true)
        val whole = "x".repeat(org.liberationdata.mail.sync.ContentFetcher.MAX_TEXT - 1)
        fun apart(b: BodyNode, label: String = "DRAFT"): Any? {
            store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("d1", "t4", listOf(label), "Hi Te", 4000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "From the phone")))))
            store.saveContent(listOf(MailStore.Content(d1, t4, b, emptyList())))
            return (get("/api/threads/${enc(t4)}/bodies").second["messages"] as List<Map<String, Any?>>).single()["apart"]
        }
        assertEquals(null, apart(body))
        assertEquals(null, apart(body.copy(text = whole)))
        assertEquals(true, apart(body.copy(text = whole + "x")))
        assertEquals(true, apart(body.copy(plain = false)))
        // Beside HTML, which is kept whole: only words that aren't in it, once that was noted.
        assertEquals(null, apart(body.copy(htmlFile = html, text = whole + "x")))
        assertEquals(null, apart(body.copy(htmlFile = html, textApart = false)))
        assertEquals(true, apart(body.copy(htmlFile = html, textApart = true)))
        // Not a draft: nothing is written on from it.
        assertEquals(null, apart(body.copy(htmlFile = html, textApart = true), label = "INBOX"))
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a message whose text part is blank has the words of its HTML, not only its snippet`() {
        val m4 = Ids.message(acct, "m4")
        val html = files.saveHtml(m4, "<p>Every word,</p><p>to the last.</p>")
        store.saveContent(listOf(MailStore.Content(m4, Ids.thread(acct, "t3"), BodyNode(id = m4, threadId = Ids.thread(acct, "t3"), account = acct, text = "\r\n", plain = true, htmlFile = html), emptyList())))
        val m = (get("/api/threads/${enc(Ids.thread(acct, "t3"))}/bodies").second["messages"] as List<Map<String, Any?>>).single()
        assertEquals("Every word,\nto the last.", m["text"])
    }

    @Test
    fun `files are served so they can do no harm here`() {
        val m2 = Ids.message(acct, "m2")
        val pdf = raw("/api/attachments/${enc("$m2:a:1")}/content")
        assertEquals(200, pdf.statusCode())
        assertEquals("PDF", String(pdf.body()))
        assertEquals("application/pdf", pdf.headers().firstValue("Content-Type").get())
        assertEquals("nosniff", pdf.headers().firstValue("X-Content-Type-Options").get())
        assertTrue(pdf.headers().firstValue("Content-Disposition").get().startsWith("inline; filename=\"Plan + notes.pdf\"; filename*=UTF-8''Plan%20%2B%20notes.pdf"))
        // HTML someone sent downloads, and even opened is sandboxed.
        val page = raw("/api/attachments/${enc("$m2:a:3")}/content")
        assertTrue(page.headers().firstValue("Content-Disposition").get().startsWith("attachment;"))
        assertTrue(page.headers().firstValue("Content-Security-Policy").get().startsWith("sandbox"))
        assertEquals("image/png", raw("/api/attachments/${enc("$m2:a:2")}/content").headers().firstValue("Content-Type").get())
        // A photo the window shows (FileKind) opens in place as its own type, never sniffed: AVIF that is really HTML
        // is never HTML here. A picture the window doesn't show (HEIC) is a file, and downloads, as any other file.
        val avif = raw("/api/attachments/${enc("$m2:a:6")}/content").headers()
        assertEquals("image/avif", avif.firstValue("Content-Type").get())
        assertEquals("nosniff", avif.firstValue("X-Content-Type-Options").get())
        assertTrue(avif.firstValue("Content-Security-Policy").get().startsWith("sandbox"))
        assertTrue(avif.firstValue("Content-Disposition").get().startsWith("inline;"))
        val heic = raw("/api/attachments/${enc("$m2:a:7")}/content").headers()
        assertEquals("image/heic", heic.firstValue("Content-Type").get())
        assertTrue(heic.firstValue("Content-Disposition").get().startsWith("attachment;"))
        val padded = raw("/api/attachments/${enc("$m2:a:8")}/content").headers()
        assertEquals("application/pdf", padded.firstValue("Content-Type").get())
        assertTrue(padded.firstValue("Content-Disposition").get().startsWith("inline;"))
        val withParameters = raw("/api/attachments/${enc("$m2:a:9")}/content").headers()
        assertEquals("image/png", withParameters.firstValue("Content-Type").get())
        assertTrue(withParameters.firstValue("Content-Disposition").get().startsWith("inline;"))
        assertEquals(404, raw("/api/attachments/nope/content").statusCode())
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `search finds threads by their bodies, with the passage and who wrote it`() {
        val (status, body) = get("/api/search?q=${enc("kiwi pl")}")
        assertEquals(200, status)
        val hit = (body["hits"] as List<Map<String, Any?>>).single()
        assertEquals(Ids.thread(acct, "t1"), (hit["thread"] as Map<String, Any?>)["id"])
        assertEquals(Ids.message(acct, "m2"), hit["messageId"])
        assertTrue((hit["passage"] as String).contains("kiwi"))
        assertEquals("me@example.com", (hit["from"] as Map<String, Any?>)["email"])
        assertEquals(emptyList<Any>(), get("/api/search?q=nothing").second["hits"])
        assertEquals(emptyList<Any>(), get("/api/search?q=").second["hits"])
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `search gives every match a page at a time - next says where the page after starts, null at the end`() {
        val t1 = Ids.thread(acct, "t1")
        // Two more threads with the word, so three in all, a page of one at a time.
        index.index(listOf(BodyNode(Ids.message(acct, "m3"), Ids.thread(acct, "t2"), acct, 2000, "About t2", "News", "A kiwi sale", true)))
        index.index(listOf(BodyNode(Ids.message(acct, "m4"), Ids.thread(acct, "t3"), acct, 500, "About t3", "Bo", "kiwi", true)))
        val threads = mutableListOf<Any?>()
        var after: String? = null
        do {
            val (status, body) = get("/api/search?q=kiwi&limit=1" + (after?.let { "&after=${enc(it)}" } ?: ""))
            assertEquals(200, status)
            threads.addAll((body["hits"] as List<Map<String, Any?>>).map { (it["thread"] as Map<String, Any?>)["id"] })
            after = body["next"] as String?
        } while (after != null)
        assertEquals(3, threads.size)
        assertEquals(setOf(t1, Ids.thread(acct, "t2"), Ids.thread(acct, "t3")), threads.toSet())
        assertEquals(null, get("/api/search?q=kiwi").second["next"])
        for (bad in listOf("1000", "x:1", "1000:-1", "1000:")) assertEquals(400, get("/api/search?q=kiwi&after=${enc(bad)}").first, bad)
    }

    @Test
    fun `who to write to, as it is typed - by name and address, not who is in Quiet, in the field already or oneself`() {
        fun ask(q: String, not: String = "") = get("/api/people?q=${enc(q)}" + if (not.isEmpty()) "" else "&not=${enc(not)}").let { (status, body) ->
            assertEquals(200, status)
            body["people"]
        }
        fun heard(name: String, email: String) = mapOf("name" to name, "email" to email, "saved" to false, "foundBy" to null, "foundBySaved" to false)
        val ada = heard("Ada", "ada@example.org")
        assertEquals(listOf(ada), ask("Ad"))
        assertEquals(emptyList<Any>(), ask("news"))
        assertEquals(emptyList<Any>(), ask("ad", not = "x@example.org, ADA@example.org"))
        assertEquals(emptyList<Any>(), ask(""))
        assertEquals(emptyList<Any>(), get("/api/people").second["people"])
        assertEquals(listOf("me@example.com"), (ask("me") as List<*>).map { (it as Map<*, *>)["email"] })
        // Someone who writes now is there at the next letter.
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("n1", "n1", listOf("INBOX"), "", 9000, 1, "text/plain", mapOf("from" to "Adele <adele@example.net>", "to" to "me@example.com")))))
        assertEquals(setOf(ada, heard("Adele", "adele@example.net")), (ask("ad") as List<*>).toSet())
        // Read only, and only by this machine's name, as the rest.
        val post = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/people?q=ad")).POST(HttpRequest.BodyPublishers.noBody()).build()
        assertEquals(405, http.send(post, HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    @Test
    fun `a sender's earlier mail, for the app's first-time sender check`() {
        // Ada's one message arrived at 1000.
        assertEquals(0, get("/api/sender?address=${enc("ada@example.org")}&before=1000").second["earlier"])
        assertEquals(1, get("/api/sender?address=${enc("Ada@Example.org")}&before=1001").second["earlier"])
        assertEquals(1, get("/api/sender?address=${enc("ada@example.org")}").second["earlier"])
        assertEquals(0, get("/api/sender?address=${enc("nobody@example.org")}").second["earlier"])
        assertEquals(400, get("/api/sender?address=nobody").first)
        assertEquals(400, get("/api/sender").first)
    }

    @Test
    fun `a sender's mail in Spam, or in an account not shown, is not earlier mail`() {
        fun gm(id: String, thread: String, labels: List<String>) =
            GmailMessage(id, thread, labels, "snippet", 100, 100, "text/plain", mapOf("from" to "Bank <x@evil.example>", "to" to "me@example.com", "subject" to "Hi"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("s1", "ts1", listOf("SPAM")))))
        val other = Ids.account("other@example.com")
        store.saveFetched(other, listOf(Mapping.parse(other, gm("o2", "to2", listOf("INBOX")))))
        assertEquals(0, get("/api/sender?address=${enc("x@evil.example")}&before=1000").second["earlier"])
        assertEquals(emptyList<Any>(), get("/api/search?from=${enc("x@evil.example")}").second["hits"])
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `search by sender lists their threads, newest first`() {
        val ada = get("/api/search?q=&from=${enc("ada@example.org")}").second["hits"] as List<Map<String, Any?>>
        assertEquals(listOf(Ids.thread(acct, "t1")), ada.map { (it["thread"] as Map<String, Any?>)["id"] })
        assertEquals(Ids.message(acct, "m1"), ada.single()["messageId"])
        assertEquals("ada@example.org", (ada.single()["from"] as Map<String, Any?>)["email"])
        val two = get("/api/search?from=${enc("BO@example.net,news@example.com")}").second["hits"] as List<Map<String, Any?>>
        assertEquals(listOf(Ids.thread(acct, "t2"), Ids.thread(acct, "t3")), two.map { (it["thread"] as Map<String, Any?>)["id"] })
        assertEquals(emptyList<Any>(), get("/api/search?from=${enc("nobody@example.org")}").second["hits"])
        assertEquals(emptyList<Any>(), get("/api/search?q=nothing&from=${enc("ada@example.org")}").second["hits"])
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `search narrows by what its parameters say, with words and without`() {
        fun found(query: String) = (get("/api/search?$query").second["hits"] as List<Map<String, Any?>>).map { it["messageId"] }
        val m2 = Ids.message(acct, "m2")
        // The words are in m2, mine, at 3000.
        assertEquals(listOf<Any?>(m2), found("q=kiwi&from=${enc("me@example.com")}&since=1970-01-01T00:00:03Z&until=${enc("1970-01-01T00:00:03.001Z")}"))
        assertEquals(emptyList(), found("q=kiwi&from=${enc("ada@example.org")}"))
        assertEquals(emptyList(), found("q=kiwi&until=1970-01-01T00:00:03Z"))
        assertEquals(listOf<Any?>(m2), found("since=1970-01-01T00:00:03Z&unread=1&from=${enc("me@example.com")}"))
        // Nothing to look for is nothing, not everything.
        assertEquals(emptyList(), found("limit=200"))
    }

    @Test
    fun `search refuses a value it can't read, which left out would find too much`() {
        for (bad in listOf("since=June", "until=1000", "unread=yes", "flagged=", "kind=picture", "from=Ada")) {
            assertEquals(400, get("/api/search?q=kiwi&$bad").first, bad)
        }
    }

    @Test
    fun `events name the threads that changed, as they change`() {
        val lines = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/events")).build(), HttpResponse.BodyHandlers.ofLines())
        assertEquals(200, lines.statusCode())
        assertEquals("text/event-stream; charset=utf-8", lines.headers().firstValue("Content-Type").get())
        val it = lines.body().iterator()
        // Connected, then quiet: a keep-alive.
        assertEquals("retry: 3000", it.next())
        while (it.next() != ": ping") Unit
        // New mail in one thread, a relabel in another: one burst, one event. The stream gathers until both are written.
        val written = java.util.concurrent.CountDownLatch(1).also { burst = it }
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m9", "t9", listOf("INBOX"), "s", 9000, 1, "text/plain", mapOf("from" to "a@example.org")))))
        store.setLabels(acct, mapOf(Ids.message(acct, "m4") to setOf("INBOX", "UNREAD")))
        written.countDown()
        var line = it.next()
        while (!line.startsWith("event:")) line = it.next()
        assertEquals("event: threads", line)
        val data = json.readValue(it.next().removePrefix("data: "), Map::class.java)
        assertEquals("mail", data["kind"])
        assertEquals(listOf(Ids.thread(acct, "t3"), Ids.thread(acct, "t9")), data["ids"])
        // An account's sign-in is an event of its own name, which a page from before it never hears.
        store.changes.publish(Changes.Kind.ACCOUNTS, setOf(acct))
        while (!line.startsWith("event: accounts")) line = it.next().also { l -> assertTrue(l != "event: threads") }
        assertEquals(mapOf("ids" to listOf(acct)), json.readValue(it.next().removePrefix("data: "), Map::class.java))
        // A guest's answer counted (#244): the event, by a name of its own too.
        store.changes.publish(Changes.Kind.ANSWERS, setOf("$acct:o:abc"))
        while (!line.startsWith("event: answers")) line = it.next().also { l -> assertTrue(l != "event: threads") }
        assertEquals(mapOf("ids" to listOf("$acct:o:abc")), json.readValue(it.next().removePrefix("data: "), Map::class.java))
        lines.body().close()
    }

    @Test
    fun `thumbnails are served as files are, JPEG only, and only an account's own`() {
        val m2 = Ids.message(acct, "m2")
        val t = raw("/api/attachments/${enc("$m2:a:4")}/thumb")
        assertEquals(200, t.statusCode())
        assertEquals("image/jpeg", t.headers().firstValue("Content-Type").get())
        assertEquals("nosniff", t.headers().firstValue("X-Content-Type-Options").get())
        assertTrue(t.headers().firstValue("Content-Security-Policy").get().startsWith("sandbox"))
        assertEquals(256, javax.imageio.ImageIO.read(t.body().inputStream()).width)
        // None made: 404, never the file itself.
        assertEquals(404, raw("/api/attachments/${enc("$m2:a:1")}/thumb").statusCode())
        assertEquals(404, raw("/api/attachments/nope/thumb").statusCode())
        assertEquals(404, raw("/api/attachments/${enc("${Ids.message(Ids.account("other@example.com"), "o1")}:a:1")}/thumb").statusCode())
        assertEquals(404, raw("/api/attachments/${enc("${Ids.message(Ids.account("other@example.com"), "o1")}:a:1")}/content").statusCode())
    }

    @Test
    fun `a Microsoft message's file is never shown from what was kept of another that had its id (#600)`() {
        // Any other provider's never change.
        assertEquals("private, max-age=86400", raw("/api/attachments/${enc("${Ids.message(acct, "m2")}:a:4")}/thumb").headers().firstValue("Cache-Control").get())
        store.removeAccount(acct)
        val ms = "microsoft:me@example.com"
        store.saveAccount(AccountNode(id = ms, provider = "microsoft", email = "me@example.com", phase = "ready"))
        store.saveFetched(ms, listOf(Mapping.parse(ms, GmailMessage("g1", "g1", listOf("INBOX"), "s", 9000, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "subject" to "Plans")))))
        val (m, id) = Ids.message(ms, "g1").let { it to "$it:a:2" }
        fun save(name: String, pages: Int, fetchedAt: Long = 1) = store.saveContent(listOf(MailStore.Content(m, Ids.thread(ms, "g1"), null, listOf(
            AttachmentNode(id, m, ms, Ids.thread(ms, "g1"), 9000, "2", null, name, "application/pdf", 3, inline = false, listed = true,
                localPath = files.saveFile(id, Samples.pdf(pages = pages)), fetchedAt = fetchedAt, thumbPath = files.saveThumb(id, Samples.picture(10, 10))),
        ))))
        save("a.pdf", 2)
        for (what in listOf("content", "thumb", "pages/1", "pages/1")) {
            val r = raw("/api/attachments/${enc(id)}/$what")
            assertEquals(200 to "private, no-cache", r.statusCode() to r.headers().firstValue("Cache-Control").get(), what)
        }
        save("b.pdf", 1)
        assertEquals(404, raw("/api/attachments/${enc(id)}/pages/1").statusCode())
        // One just like it, fetched later.
        save("b.pdf", 2, fetchedAt = 2)
        assertEquals(200, raw("/api/attachments/${enc(id)}/pages/1").statusCode())
        save("b.pdf", 1, fetchedAt = 3)
        assertEquals(404, raw("/api/attachments/${enc(id)}/pages/1").statusCode())
    }

    @Test
    fun `Quick Look's pages of a PDF, and nothing for what isn't one`() {
        val m2 = Ids.message(acct, "m2")
        assertEquals(200 to mapOf<String, Any?>("count" to 2, "of" to 2), get("/api/attachments/${enc("$m2:a:5")}/pages"))
        val page = raw("/api/attachments/${enc("$m2:a:5")}/pages/1")
        assertEquals(200, page.statusCode())
        assertEquals("image/jpeg", page.headers().firstValue("Content-Type").get())
        assertEquals(1600, javax.imageio.ImageIO.read(page.body().inputStream()).height)
        assertEquals(404, raw("/api/attachments/${enc("$m2:a:5")}/pages/2").statusCode())
        assertEquals(404, raw("/api/attachments/${enc("$m2:a:5")}/pages/-1").statusCode())
        assertEquals(404, raw("/api/attachments/${enc("$m2:a:5")}/pages/x").statusCode())
        assertEquals(404, raw("/api/attachments/${enc("$m2:a:4")}/pages").statusCode())
        // A page shown again comes from memory, not drawn again: here, with its file gone from disk.
        Files.delete(files.file(store.attachment("$m2:a:5")!!.localPath!!)!!)
        val again = raw("/api/attachments/${enc("$m2:a:5")}/pages/1")
        assertEquals(200, again.statusCode())
        assertTrue(page.body().contentEquals(again.body()))
        assertEquals("image/jpeg", again.headers().firstValue("Content-Type").get())
        // "PDF" in three bytes: can't be shown, said in words.
        assertEquals(422, raw("/api/attachments/${enc("$m2:a:1")}/pages").statusCode())
        // A kept page is served only while its file is: its message gone, so is the page.
        store.deleteMessages(listOf(m2))
        assertEquals(404, raw("/api/attachments/${enc("$m2:a:5")}/pages/1").statusCode())
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `Media's files of a kind and words, a page at a time, with the threads to open them`() {
        val m2 = Ids.message(acct, "m2")
        val t1 = Ids.thread(acct, "t1")
        fun files(body: Map<String, Any?>) = (body["files"] as List<Map<String, Any?>>)
        val (status, docs) = get("/api/media?kind=document")
        assertEquals(200, status)
        assertEquals(setOf("$m2:a:1", "$m2:a:5"), files(docs).map { it["id"] }.toSet())
        assertTrue(files(docs).all { it["thread"] == t1 && it["message"] == m2 })
        val thread = (docs["threads"] as List<Map<String, Any?>>).single()
        assertEquals(t1, thread["id"])
        val shown = (thread["messages"] as List<Map<String, Any?>>).single { it["id"] == m2 }["attachments"] as List<Map<String, Any?>>
        assertTrue(shown.map { it["id"] }.containsAll(listOf("$m2:a:1", "$m2:a:5")))
        assertEquals(null, docs["next"])
        assertEquals("me@example.com", docs["me"])
        // Words: the file's name, its thread's subject, its sender.
        assertEquals(listOf("$m2:a:5"), files(get("/api/media?q=${enc("DECK")}").second).map { it["id"] })
        assertEquals(4, files(get("/api/media?q=${enc("about t1")}").second).size)
        assertEquals(emptyList<Any>(), get("/api/media?kind=photo&q=deck").second["files"])
        // The other account's picture is not this one's.
        assertEquals(listOf("$m2:a:4"), files(get("/api/media?kind=photo").second).map { it["id"] })
        // Pages: `next` is where the next one starts, until there are no more.
        val seen = mutableListOf<Any?>()
        var page = get("/api/media?limit=3").second
        seen.addAll(files(page).map { it["id"] })
        assertEquals(3, seen.size)
        page = get("/api/media?limit=3&before=${enc(page["next"] as String)}").second
        seen.addAll(files(page).map { it["id"] })
        assertEquals(setOf("$m2:a:1", "$m2:a:3", "$m2:a:4", "$m2:a:5"), seen.toSet())
        assertEquals(4, seen.size)
        assertEquals(400, get("/api/media?kind=pdf").first)
        assertEquals(400, get("/api/media?before=soon").first)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a file far back in a long thread comes with its message`() {
        fun gm(id: String, at: Long) = GmailMessage(id, "long", listOf("INBOX"), "snippet $id", at, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "subject" to "A long one"))
        store.saveFetched(acct, (0 until 35).map { Mapping.parse(acct, gm("l$it", 10_000L + it)) })
        val first = Ids.message(acct, "l0")
        val long = Ids.thread(acct, "long")
        store.saveContent(listOf(MailStore.Content(first, long, null, listOf(
            AttachmentNode("$first:a:1", first, acct, long, 10_000, "1", null, "minutes.pdf", "application/pdf", 3, inline = false, listed = true),
        ))))
        val body = get("/api/media?q=minutes").second
        val thread = (body["threads"] as List<Map<String, Any?>>).single()
        val messages = thread["messages"] as List<Map<String, Any?>>
        // The newest 30, and the one with the file before them, oldest first.
        assertEquals(31, messages.size)
        assertEquals(first, messages.first()["id"])
        assertEquals(listOf("$first:a:1"), (messages.first()["attachments"] as List<Map<String, Any?>>).map { it["id"] })
        // A list's page of the same thread has the newest 30 only.
        val listed = (get("/api/threads?ids=${enc(long)}").second["threads"] as List<Map<String, Any?>>).single()
        assertEquals(30, (listed["messages"] as List<*>).size)
    }
}
