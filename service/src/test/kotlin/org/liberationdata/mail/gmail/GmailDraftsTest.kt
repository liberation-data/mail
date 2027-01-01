package org.liberationdata.mail.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.drafts.DraftUploader
import org.liberationdata.mail.drafts.readForTest
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.DraftCopyNode
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.sync.ContentFetcher
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A draft's copy in Gmail's drafts (#43), through a made-up Gmail on localhost that keeps drafts and records every request. */
class GmailDraftsTest {
    private val json = jacksonObjectMapper()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val dir = Files.createTempDirectory("gmail-drafts-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val id = "d0000000-0000-4000-8000-000000000001"

    /** "METHOD /path" for every request. */
    private val requests = Collections.synchronizedList(mutableListOf<String>())

    /** Gmail's drafts: id to (message id, the message). */
    private val drafts = Collections.synchronizedMap(LinkedHashMap<String, Pair<String, String>>())

    /** Mail that isn't a draft: Gmail's id to its headers. */
    private val mail = Collections.synchronizedMap(LinkedHashMap<String, String>())

    /** The Gmail thread each write of a draft, or send, named. */
    private val threads = Collections.synchronizedList(mutableListOf<String?>())

    /** Messages sent: the Message-ID header each was given with, to Gmail's id. */
    private val sent = Collections.synchronizedMap(LinkedHashMap<String, String>())

    /** The same, as Gmail keeps them: under Message-IDs of its own. */
    private val inSent = MadeUpSent()

    /** The statuses drafts.send answers with, in turn (500: it went, but the answer was lost; 0: no answer, the connection closed); 200 once they run out. */
    private val sendAnswers = Collections.synchronizedList(mutableListOf<Int>())

    /** The JSON that came with each upload, and whether Gmail turns them down as too large. */
    private val uploadedAbout = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var tooLarge = false

    /** Every upload tried, and whether each is cut off as it begins. */
    private val uploadTries = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var cutOff = false
    private var n = 0

    /** Gmail's answer to every write of a draft instead, while set: its status and reason. */
    @Volatile private var turnAway: Pair<Int, String>? = null

    /** Each message messages.send took, and the Gmail thread it named. */
    private val plainSends = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())

    /** drafts.send puts the message in its draft, then fails (5xx) without sending it. */
    @Volatile private var keepsDraft = false

    /** Run as drafts.send sends: what happens here meanwhile. */
    @Volatile private var whileSending: () -> Unit = {}

    init {
        server.createContext("/gmail") { ex -> ex.use { handle(it) } }
        // drafts.create and drafts.update at the upload address (multipart/related: the draft's JSON, then the message).
        server.createContext("/upload/gmail") { ex ->
            ex.use {
                uploadTries.incrementAndGet()
                if (cutOff) return@use
                val whole = String(ex.requestBody.readAllBytes(), StandardCharsets.ISO_8859_1)
                if (tooLarge) return@use ex.sendResponseHeaders(413, -1)
                val boundary = ex.requestHeaders.getFirst("Content-Type").substringAfter("boundary=\"").substringBefore('"')
                val (about, message) = whole.split("--$boundary").drop(1).take(2).map { it.substringAfter("\r\n\r\n").removeSuffix("\r\n") }
                val path = ex.requestURI.path.removePrefix("/upload/gmail")
                val d = synchronized(this) {
                    requests += "${ex.requestMethod} /upload$path"
                    uploadedAbout += about
                    val d = if (ex.requestMethod == "POST") "r-${++n}" else path.removePrefix("/drafts/")
                    drafts[d] = "m-${++n}" to message
                    d
                }
                val bytes = json.writeValueAsBytes(mapOf("id" to d, "message" to mapOf("id" to drafts.getValue(d).first)))
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.write(bytes)
            }
        }
        server.start()
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        store.close()
    }

    private fun messageIdOf(rfc: String) = Regex("(?m)^Message-ID: (<[^>]+>)").find(rfc)?.groupValues?.get(1)

    @Synchronized
    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path.removePrefix("/gmail")
        val query = ex.requestURI.rawQuery.orEmpty().split('&').filter { '=' in it }.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), StandardCharsets.UTF_8) }
        requests += "${ex.requestMethod} $path"
        fun body(): Map<String, Any?> = json.readValue(ex.requestBody.readAllBytes())
        fun rawOf(b: Map<String, Any?>) = (b["message"] as Map<*, *>).let { threads += it["threadId"] as String?; String(Base64.getUrlDecoder().decode(it["raw"] as String)) }
        fun draftJson(d: String) = mapOf("id" to d, "message" to mapOf("id" to drafts.getValue(d).first))
        val draftPath = Regex("/drafts/([A-Za-z0-9-]+)").matchEntire(path)?.groupValues?.get(1)
        val (status, answer) = when {
            turnAway != null && ex.requestMethod != "GET" -> turnAway!!.let { (status, reason) -> status to mapOf("error" to mapOf("errors" to listOf(mapOf("reason" to reason)))) }
            ex.requestMethod == "GET" && path == "/drafts" -> {
                val q = query["q"]?.removePrefix("rfc822msgid:")
                200 to mapOf("drafts" to drafts.keys.filter { q == null || messageIdOf(drafts.getValue(it).second)?.trim('<', '>') == q }.map(::draftJson))
            }
            ex.requestMethod == "POST" && path == "/drafts" -> {
                val d = "r-${++n}"
                drafts[d] = "m-$n" to rawOf(body())
                200 to draftJson(d)
            }
            ex.requestMethod == "POST" && path == "/drafts/send" -> {
                val b = body()
                val d = b["id"] as String
                if (d !in drafts) 404 to mapOf("error" to "no")
                else {
                    val status = if (sendAnswers.isEmpty()) 200 else sendAnswers.removeAt(0)
                    if (status in 400..499) status to mapOf("error" to mapOf("code" to status))
                    else if (keepsDraft) {
                        drafts[d] = "m-${++n}" to rawOf(b)
                        status to mapOf("error" to "no")
                    }
                    else {
                        // Sent (also when the answer is lost: a 5xx), with the message as given; the draft gone.
                        whileSending()
                        drafts.remove(d)
                        val m = "sent-${++n}"
                        val raw = rawOf(b)
                        sent[messageIdOf(raw)!!] = m
                        inSent.send(m, raw)
                        status to mapOf("id" to m)
                    }
                }
            }
            ex.requestMethod == "POST" && path == "/messages/send" -> {
                val b = body()
                val raw = String(Base64.getUrlDecoder().decode(b["raw"] as String))
                plainSends += raw to b["threadId"] as String?
                val m = "sent-${++n}"
                sent[messageIdOf(raw)!!] = m
                inSent.send(m, raw)
                200 to mapOf("id" to m)
            }
            ex.requestMethod == "GET" && path == "/messages" -> {
                // Drafts are listed too, as Gmail lists them, unless only Sent is asked for.
                val inDrafts = if (query["labelIds"] == "SENT") emptyList() else drafts.values.map { mapOf("id" to it.first) }
                200 to inSent.answer(path, ex.requestURI.rawQuery)!!.let { it + ("messages" to it["messages"] as List<*> + inDrafts) }
            }
            ex.requestMethod == "GET" && path == "/settings/sendAs" -> 200 to mapOf("sendAs" to listOf(mapOf("sendAsEmail" to "me@example.com", "displayName" to "Alex Morgan")))
            ex.requestMethod == "GET" && path.removePrefix("/messages/") in sent.values -> 200 to inSent.answer(path, ex.requestURI.rawQuery)
            ex.requestMethod == "GET" && path.startsWith("/messages/") -> {
                // messages.get, metadata: the headers asked for, from the draft holding the message.
                val asking = path.removePrefix("/messages/")
                val held = drafts.values.firstOrNull { it.first == asking } ?: mail[asking]?.let { asking to it }
                if (held == null) 404 to mapOf("error" to "no")
                else {
                    val asked = query.getOrDefault("metadataHeaders", "").lowercase().split(',')
                    val headers = held.second.split("\r\n").takeWhile { it.isNotEmpty() }.filter { ':' in it && it.substringBefore(':').lowercase() in asked }
                        .map { mapOf("name" to it.substringBefore(':'), "value" to it.substringAfter(':').trim()) }
                    200 to mapOf("id" to held.first, "threadId" to (if (asking in mail) "gt-tess" else "gt"), "payload" to mapOf("headers" to headers))
                }
            }
            draftPath != null && ex.requestMethod == "GET" -> if (draftPath in drafts) 200 to draftJson(draftPath) else 404 to mapOf("error" to "no")
            draftPath != null && ex.requestMethod == "PUT" -> if (draftPath in drafts) {
                drafts[draftPath] = "m-${++n}" to rawOf(body())
                200 to draftJson(draftPath)
            } else 404 to mapOf("error" to "no")
            draftPath != null && ex.requestMethod == "DELETE" -> if (drafts.remove(draftPath) != null) 204 to null else 404 to mapOf("error" to "no")
            else -> 404 to mapOf("error" to "no")
        }
        if (status == 0) return ex.close()
        if (answer == null) {
            ex.sendResponseHeaders(status, -1)
            return
        }
        val bytes = json.writeValueAsBytes(answer)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private val gmail by lazy {
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
    }

    private val logged = Collections.synchronizedList(mutableListOf<String>())
    /** Checks every round (rule 3), not every 5 minutes. */
    private fun uploader() = DraftUploader(acct, store, GmailDrafts(gmail), forget = org.liberationdata.mail.sync.ForgetsBeside(store), nameFor = { "Alex Morgan" }, log = { logged += it }, quietMillis = 0, maxWaitMillis = 0, checkEveryMillis = 0)

    private fun outbox(): OnceOutbox {
        val g = GmailOutbox(gmail, store)
        return OnceOutbox(g, g::findSent)
    }

    private fun save(rev: Long, subject: String = "Plans", open: Boolean = false, draftId: String = id, adopt: String? = null, sendId: String? = null, bcc: String = "boss@example.com") = store.saveDraftIfNewer(
        DraftNode(
            id = draftId, rev = rev, account = acct, kind = "new", route = "new", to = "tess@example.org", bcc = bcc, subject = subject,
            html = "<p>Draft $rev</p>", open = open, modifiedAt = 0, adopt = adopt, sendId = sendId,
        ),
    )

    /** The draft's copy in the account, as the store knows it. */
    private fun copy(draftId: String = id) = store.draftCopy(draftId, acct)

    private fun writes() = requests.filter { !it.startsWith("GET ") }

    private fun send(retry: Boolean = false, o: OnceOutbox = outbox()) = o.send(
        acct, SendRequest(to = "tess@example.org", subject = "Plans", text = "Hi", html = "<p>Hi</p>", sendId = "0b5b1a52-6c6e-4c1f-draft", draft = id, retry = retry),
    )

    @Test
    fun `a draft is made with drafts create, and its next revision updates the same draft`() {
        save(1)
        val up = uploader()
        up.round()
        assertEquals(listOf("POST /drafts"), writes())
        val (message, raw) = drafts.getValue("r-1")
        assertTrue("\r\nSubject: Plans\r\n" in raw && "\r\nBcc: boss@example.com\r\n" in raw && "\r\nTo: tess@example.org\r\n" in raw)
        val kept = copy()!!
        assertEquals("r-1", kept.serverId)
        assertEquals(message, kept.serverMessage)
        assertEquals(messageIdOf(raw), kept.messageId)
        assertEquals(1, kept.rev)

        up.round()
        assertEquals(1, writes().size)

        save(2, subject = "Plans for Friday")
        up.round()
        // Checked, then replaced in place: still one Gmail draft, a new message, the same Message-ID.
        assertEquals(listOf("POST /drafts", "PUT /drafts/r-1"), writes())
        assertEquals(listOf("r-1"), drafts.keys.toList())
        assertTrue("\r\nSubject: Plans for Friday\r\n" in drafts.getValue("r-1").second)
        assertEquals(kept.messageId, messageIdOf(drafts.getValue("r-1").second))
        assertEquals(drafts.getValue("r-1").first, copy()!!.serverMessage)
        assertTrue(writes().all { w -> GmailClient.WRITES.any { it.matches(w) } })
    }

    @Test
    fun `Mail's own copy, brought by the sync, isn't stored as the server's draft`() {
        save(1)
        uploader().round()
        val copy = GmailMessage(drafts.getValue("r-1").first, "gt-draft", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "Plans"))
        val made = GmailMessage("m-phone", "gt-phone", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "From the phone"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, copy), Mapping.parse(acct, made)))
        assertEquals(listOf("From the phone"), store.threads(acct, Place.DRAFTS, 10, null).map { it.subject })
    }

    @Test
    fun `discard deletes the draft in Gmail`() {
        save(1)
        val up = uploader()
        up.round()
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev = 1)
        up.round()
        assertEquals("DELETE /drafts/r-1", writes().last())
        assertTrue(drafts.isEmpty())
        assertNull(copy())
    }

    @Test
    fun `an uploaded draft is sent with drafts send, once, and nothing is removed after`() {
        save(1, sendId = "0b5b1a52-6c6e-4c1f-draft")
        val up = uploader()
        up.round()
        val o = outbox()
        send(o = o)
        assertEquals(listOf("POST /drafts", "POST /drafts/send"), writes())
        // The message as sending makes it: its Message-ID from the send id (Gmail then gives it one of its own).
        assertEquals(setOf(Outgoing.messageIdFor("0b5b1a52-6c6e-4c1f-draft", "me@example.com")), sent.keys)
        assertTrue(drafts.isEmpty())
        assertNull(copy()!!.serverId)
        // Asked again (a retry): still once.
        send(o = o)
        store.removeDraft(id, DraftTombstoneNode.SENT)
        up.round()
        assertEquals(listOf("POST /drafts", "POST /drafts/send"), writes())
        assertNull(copy())
    }

    @Test
    fun `a draft whose copy was changed or deleted elsewhere is sent with messages send, the one changed there left alone`() {
        save(1)
        val up = uploader()
        up.round()
        drafts["r-1"] = "m-web" to "Subject: Edited on the phone\r\n"
        send()
        store.removeDraft(id, DraftTombstoneNode.SENT)
        up.round()
        assertEquals(listOf("POST /drafts", "POST /messages/send"), writes())
        assertEquals("m-web", drafts.getValue("r-1").first)

        val other = "d0000000-0000-4000-8000-000000000002"
        save(1, draftId = other)
        up.round()
        drafts.remove(copy(other)!!.serverId)
        requests.clear()
        outbox().send(acct, SendRequest(to = "tess@example.org", subject = "Plans", text = "Hi", html = "<p>Hi</p>", sendId = "0b5b1a52-6c6e-4c1f-other", draft = other))
        assertEquals(listOf("POST /messages/send"), writes())
        assertNull(copy(other)!!.messageId)
    }

    @Test
    fun `a draft not uploaded yet is sent with messages send`() {
        save(1)
        send()
        assertEquals(listOf("POST /messages/send"), writes())
    }

    @Test
    fun `drafts send whose answer was lost, then a retry, sends once`() {
        save(1)
        uploader().round()
        sendAnswers += 500
        val o = outbox()
        assertFailsWith<SendUncertainException> { send(o = o) }
        // The same run: it is looked for, found, not sent again.
        assertEquals("sent-2", send(retry = true, o = o))
        // After a restart (a new outbox): looked for first, found, not sent again.
        assertEquals("sent-2", send(retry = true))
        assertEquals(1, sent.size)
        assertEquals(1, writes().count { it == "POST /drafts/send" || it == "POST /messages/send" })
    }

    @Test
    fun `a retry still says its copy has gone from Drafts, so it probably went, once Send has asked whether another device sent it (#179)`() {
        save(1)
        val up = uploader()
        up.round()
        store.updateDraftCopy(copy()!!) { it.copy(madeAt = System.currentTimeMillis() - 61_000) }
        drafts.remove("r-1")
        assertNull(up.sentElsewhere(id))
        assertTrue(GmailOutbox(gmail, store).findSent(acct, SendRequest(to = "tess@example.org", subject = "Plans", text = "Hi", html = "<p>Hi</p>", sendId = "0b5b1a52-6c6e-4c1f-draft", draft = id, retry = true), System.currentTimeMillis()).copyGone)
    }

    @Test
    fun `a draft left holding the message by a drafts send that failed isn't taken for the message sent`() {
        save(1)
        uploader().round()
        sendAnswers += 500
        keepsDraft = true
        // How far it got is kept in the store, as the service keeps it, so a new outbox is a restart.
        fun started() = GmailOutbox(gmail, store).let { OnceOutbox(it, it::findSent, outcomes = OnceOutbox.Outcomes(store)) }
        val o = started()
        assertFailsWith<SendUncertainException> { send(o = o) }
        // In the same run, and after a restart: not found, so the person is asked, and nothing is told as sent.
        for (again in listOf(o, started())) assertTrue(assertFailsWith<SendUncertainException> { send(retry = true, o = again) }.looked)
        assertTrue(sent.isEmpty())
        assertEquals(1, store.drafts().size)
    }

    @Test
    fun `drafts send whose connection was lost says so in words, with no exception's class name`() {
        save(1)
        uploader().round()
        sendAnswers += 0
        assertEquals("the connection to Gmail failed", assertFailsWith<SendUncertainException> { send() }.message)
    }

    @Test
    fun `drafts send refused, then a retry, sends once`() {
        save(1)
        uploader().round()
        // 400: Gmail took nothing; the draft is still there. The retry sends it with drafts.send, once.
        sendAnswers += 400
        val o = outbox()
        assertFailsWith<GmailException> { send(o = o) }
        assertTrue(sent.isEmpty())
        send(retry = true, o = o)
        assertEquals(1, sent.size)
        assertEquals(2, writes().count { it == "POST /drafts/send" })
        assertEquals(0, writes().count { it == "POST /messages/send" })
    }

    @Test
    fun `a Gmail draft changed elsewhere, with this one changed too, keeps both`() {
        save(1)
        val up = uploader()
        up.round()
        // Edited in Gmail on the web: the same draft, another message.
        drafts["r-1"] = "m-web" to "Subject: Edited on the web\r\n"
        save(2, subject = "Edited here")
        up.round()
        assertEquals(listOf("POST /drafts", "POST /drafts"), writes())
        assertEquals("m-web", drafts.getValue("r-1").first)
        val after = copy()!!
        assertEquals("r-2", after.serverId)
        assertNotEquals(messageIdOf(drafts.getValue("r-2").second), null)
        assertEquals(after.messageId, messageIdOf(drafts.getValue("r-2").second))
    }

    @Test
    fun `a Gmail draft sent elsewhere while this one is unchanged and closed goes from here too`() {
        save(1)
        val up = uploader()
        up.round()
        // Sent from Gmail on the web: the draft gone, a sent message carrying its Message-ID (that it keeps it is taken, not known: #151).
        inSent.hold("sent-web", "Message-ID: ${copy()!!.messageId}\r\n")
        drafts.remove("r-1")
        up.round()
        assertNull(store.draft(id))
        assertNull(copy())
        assertEquals(listOf("POST /drafts"), writes())
    }

    @Test
    fun `a Gmail draft sent from Gmail's own app, which gives it another Message-ID, stays and says so, and goes from here only as asked (#179)`() {
        save(1)
        val up = uploader()
        up.round()
        drafts.remove("r-1")
        val phone = GmailMessage("m-phone", "gt-draft", listOf("SENT"), "s", System.currentTimeMillis(), 100, "text/plain", mapOf("from" to "me@example.com", "to" to "Tess <tess@example.org>", "subject" to "Plans", "message-id" to "<CA+1@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, phone)))
        up.round()
        val found = store.draft(id)!!
        assertEquals("m-phone", store.messages(listOf(found.sentAs!!)).single().providerId)
        assertEquals("<p>Draft 1</p>", found.html)
        assertEquals(found.sentAs, up.sentElsewhere(id)!!.message)
        // Send anyway: as any draft without a copy, once.
        send()
        assertEquals(1, plainSends.size)
    }

    @Test
    fun `a Gmail draft gone elsewhere with nothing sent is kept here, unlinked, and copied again once it changes`() {
        save(1)
        val up = uploader()
        up.round()
        drafts.remove("r-1")
        up.round()
        // Nothing says it was finished elsewhere: kept, no longer naming a copy.
        assertEquals("<p>Draft 1</p>", store.draft(id)!!.html)
        val kept = copy()!!
        assertNull(kept.serverId)
        assertNull(kept.messageId)
        assertEquals(1, kept.rev)
        assertTrue(logged.none { "Plans" in it })
        up.round()
        assertEquals(listOf("POST /drafts"), writes())
        save(2, subject = "Plans, again")
        up.round()
        assertEquals(listOf("POST /drafts", "POST /drafts"), writes())
        assertEquals(copy()!!.serverId, drafts.keys.single())
    }

    @Test
    fun `quitting's flush never removes a draft here, however its copy changed`() {
        save(1)
        val up = uploader()
        up.round()
        inSent.hold("sent-web", "Message-ID: ${copy()!!.messageId}\r\n")
        drafts.remove("r-1")
        up.round(all = true)
        // Still here and still linked: no check at quit.
        assertEquals("r-1", copy()!!.serverId)
        up.round()
        assertNull(store.draft(id))
    }

    @Test
    fun `a draft made elsewhere whose text wasn't all read is never replaced by the part Compose had`() {
        fun web(n: Int) = store.messages(listOf(Ids.message(acct, "m-web$n"))).single()
        for (n in 1..3) {
            drafts["r-web$n"] = "m-web$n" to "Message-ID: <web-$n@mail.gmail.com>\r\nSubject: From the web\r\n"
            store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m-web$n", "gt-web$n", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "From the web", "message-id" to "<web-$n@mail.gmail.com>")))))
        }
        // The first not read yet, the second not to be had, the third longer than Mail keeps: Compose had the start of it only.
        store.markBodyless(listOf(web(2).id))
        store.readForTest(web(3), acct, "x".repeat(ContentFetcher.MAX_TEXT))
        for (n in 1..3) save(1, subject = "From the web, edited", adopt = web(n).id, open = true, draftId = "d0000000-0000-4000-8000-00000000002$n")
        uploader().round(all = true)
        assertEquals(List(3) { "POST /drafts" }, writes())
        assertEquals(3, store.threads(acct, Place.DRAFTS, 10, null).size)
    }

    @Test
    fun `a plain-text draft made elsewhere that is markup isn't replaced by its words, all Compose had of it`() {
        val mid = "<web-5@mail.gmail.com>"
        drafts["r-web"] = "m-web" to "Message-ID: $mid\r\nSubject: Snippet\r\n"
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "Snippet", "message-id" to mid)))))
        val m = store.messages(listOf(Ids.message(acct, "m-web"))).single()
        // As ContentFetcher keeps it (#27): its words, `plain` false, no HTML file.
        store.saveContent(listOf(MailStore.Content(m.id, m.threadId, BodyNode(m.id, m.threadId, acct, 1000, "Snippet", "me", "Hi", false), emptyList())))
        save(1, subject = "Snippet, edited", adopt = m.id, open = true)
        uploader().round(all = true)
        assertEquals(listOf("POST /drafts"), writes())
        assertEquals(1, store.threads(acct, Place.DRAFTS, 10, null).size)
    }

    @Test
    fun `written here, carried on with elsewhere, opened here again and sent from here, it is one draft all along and sent once`() {
        save(1)
        val up = uploader()
        up.round()
        val mid = copy()!!.messageId!!
        // On the phone: the same Gmail draft, its text changed, brought here by the sync; the one here goes.
        drafts["r-1"] = "m-web" to "Message-ID: $mid\r\nTo: tess@example.org\r\nSubject: Plans\r\n\r\nFrom the phone"
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "tess@example.org", "subject" to "Plans", "message-id" to mid)))))
        up.round()
        assertNull(store.draft(id))
        val made = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
        // Opened and changed here: the phone's is taken over, listed once.
        val again = "d0000000-0000-4000-8000-000000000031"
        save(1, adopt = made.id, open = true, draftId = again)
        up.round()
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
        assertEquals(setOf("r-1"), drafts.keys)
        outbox().send(acct, SendRequest(to = "tess@example.org", subject = "Plans", text = "Hi", html = "<p>Hi</p>", sendId = "0b5b1a52-6c6e-4c1f-again", draft = again))
        store.removeDraft(again, DraftTombstoneNode.SENT)
        up.round()
        assertEquals(listOf("POST /drafts", "PUT /drafts/r-1", "POST /drafts/send"), writes())
        assertEquals(1, sent.size)
        assertTrue(drafts.isEmpty() && store.drafts().isEmpty())
    }

    @Test
    fun `a draft made elsewhere, edited here, is adopted and updated in place`() {
        drafts["r-web"] = "m-web" to "Message-ID: <web-1@mail.gmail.com>\r\nSubject: From the web\r\n"
        val made = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "From the web", "message-id" to "<web-1@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        val listed = store.threads(acct, Place.DRAFTS, 10, null).single()
        val message = store.messagesOf(listOf(listed.id)).single().also { store.readForTest(it, acct) }
        save(1, subject = "From the web, edited", adopt = message.id, open = true)
        uploader().round(all = true)
        assertEquals(listOf("PUT /drafts/r-web"), writes())
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
        val kept = copy()!!
        assertEquals("r-web", kept.serverId)
        assertEquals(1, kept.rev)
        assertTrue("\r\nSubject: From the web, edited\r\n" in drafts.getValue("r-web").second)
    }

    @Test
    fun `a draft begun in Gmail and sent from here unchanged is sent as that draft, so none is left in Gmail`() {
        val message = begunInGmail()
        // Send keeps it here first, naming the one it was opened from.
        save(1, adopt = message.id, open = true, sendId = "0b5b1a52-6c6e-4c1f-draft", bcc = "")
        val up = uploader()
        up.round()
        send()
        store.removeDraft(id, DraftTombstoneNode.SENT)
        up.round()
        assertEquals("POST /drafts/send", writes().last())
        assertTrue(writes().none { it.startsWith("DELETE ") || it.startsWith("POST /messages") }, "${writes()}")
        assertEquals(1, sent.size)
        assertTrue(drafts.isEmpty())
    }

    @Test
    fun `a draft begun in Gmail that no draft here was kept from is never changed or deleted there`() {
        begunInGmail()
        val up = uploader()
        up.round(all = true)
        // Discarded as it opened: the page asks to remove a draft the service never had.
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev = 0)
        up.round(all = true)
        up.round()
        assertEquals(emptyList(), writes())
        assertEquals(setOf("r-web"), drafts.keys)
        assertEquals(1, store.threads(acct, Place.DRAFTS, 10, null).size)
    }

    /** A draft begun in Gmail, there and as the sync stored it, read. */
    private fun begunInGmail(): MessageNode {
        drafts["r-web"] = "m-web" to "Message-ID: <web-1@mail.gmail.com>\r\nTo: tess@example.org\r\nSubject: Plans\r\n"
        val made = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "tess@example.org", "subject" to "Plans", "message-id" to "<web-1@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        return store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
    }

    /** A message in the account, in Gmail and stored: its store id. */
    private fun received(gid: String, headers: Map<String, String>, account: String = acct): String {
        mail[gid] = headers.entries.joinToString("") { (k, v) -> "$k: $v\r\n" }
        store.saveFetched(account, listOf(Mapping.parse(account, GmailMessage(gid, "gt-tess", listOf("INBOX"), "s", 900, 100, "text/plain", mapOf("from" to "tess@example.org", "subject" to "Lunch") + headers.mapKeys { it.key.lowercase() }))))
        return Ids.message(account, gid)
    }

    /** A reply begun in Gmail elsewhere, with [headers], stored and read; and one here opened from it, answering [answers]. */
    private fun replyElsewhere(n: Int, headers: Map<String, String>, answers: String?): String {
        val mid = "<phone-$n@mail.gmail.com>"
        drafts["r-phone$n"] = "m-phone$n" to "Message-ID: $mid\r\nSubject: Re: Lunch\r\n"
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m-phone$n", "gt-tess", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "tess@example.org", "subject" to "Re: Lunch", "message-id" to mid) + headers))))
        val m = store.messages(listOf(Ids.message(acct, "m-phone$n"))).single().also { store.readForTest(it, acct) }
        val draftId = "d0000000-0000-4000-8000-00000000004$n"
        store.saveDraftIfNewer(DraftNode(
            id = draftId, rev = 1, account = acct, kind = if (answers == null) "new" else "reply", route = "reply:t", inReplyTo = answers, to = "tess@example.org",
            subject = "Re: Lunch, edited", html = "<p>edited</p>", open = true, modifiedAt = 0, adopt = m.id,
        ))
        return draftId
    }

    @Test
    fun `a reply begun elsewhere is adopted by a reply to the same message, stays in its thread, and is sent once as that reply`() {
        val answered = received("m-in", mapOf("Message-ID" to "<in@example.org>", "References" to "<first@example.org>"))
        received("m-later", mapOf("Message-ID" to "<later@example.org>", "In-Reply-To" to "<in@example.org>"))
        val draftId = replyElsewhere(1, mapOf("in-reply-to" to "<in@example.org>", "references" to "<in@example.org>"), answered)
        val up = uploader()
        up.round(all = true)
        assertEquals(listOf("PUT /drafts/r-phone1"), writes())
        assertEquals("r-phone1", copy(draftId)!!.serverId)
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
        val copied = drafts.getValue("r-phone1").second
        assertTrue("\r\nIn-Reply-To: <in@example.org>\r\nReferences: <first@example.org>\r\n <in@example.org>\r\n" in copied, copied)
        outbox().send(acct, SendRequest(to = "tess@example.org", subject = "Re: Lunch", text = "Hi", html = "<p>Hi</p>", sendId = "0b5b1a52-6c6e-4c1f-reply", draft = draftId, inReplyTo = answered))
        store.removeDraft(draftId, DraftTombstoneNode.SENT)
        up.round()
        assertEquals(listOf("PUT /drafts/r-phone1", "POST /drafts/send"), writes())
        assertEquals(listOf<String?>("gt-tess"), threads.distinct())
        assertTrue(sent.size == 1 && drafts.isEmpty())
    }

    @Test
    fun `a reply whose message was deleted for good in Gmail keeps its headers, and its thread while that has other mail`() {
        for (alone in listOf(false, true)) for (synced in listOf(true, false)) {
            val n = "${if (alone) "alone" else "more"}-$synced"
            val answered = received("m-in-$n", mapOf("Message-ID" to "<in@example.org>", "References" to "<first@example.org>"))
            val later = received("m-later-$n", mapOf("Message-ID" to "<later@example.org>"))
            val draftId = "d0000000-0000-4000-8000-0000000000${50 + sent.size}"
            fun reply(rev: Long) = store.saveDraftIfNewer(DraftNode(id = draftId, rev = rev, account = acct, kind = "reply", route = "reply:t", inReplyTo = answered, to = "tess@example.org", subject = "Re: Lunch", html = "<p>$rev</p>", open = true, modifiedAt = 0))
            reply(1)
            mail.remove("m-in-$n")
            // Synced: the store knows it is gone; not yet: Gmail says so as it is asked.
            store.deleteMessages(listOfNotNull(answered.takeIf { synced }, later.takeIf { alone }))
            reply(2)
            threads.clear()
            if (synced) {
                uploader().round(all = true)
                assertEquals(listOf(if (alone) null else "gt-tess"), threads)
                val copied = drafts.values.single().second
                assertTrue("\r\nIn-Reply-To: <in@example.org>\r\nReferences: <first@example.org>\r\n <in@example.org>\r\n" in copied, copied)
            }
            outbox().send(acct, SendRequest(to = "tess@example.org", subject = "Re: Lunch", text = "Hi", html = "<p>Hi</p>", sendId = "0b5b1a52-6c6e-4c1f-$n", draft = draftId, inReplyTo = answered))
            // Through its copy when it has one; plainly when not.
            if (synced) assertEquals(List(2) { if (alone) null else "gt-tess" }, threads)
            else plainSends.single().let { (raw, thread) ->
                plainSends.clear()
                assertEquals(if (alone) null else "gt-tess", thread)
                assertTrue("\r\nIn-Reply-To: <in@example.org>\r\nReferences: <first@example.org>\r\n <in@example.org>\r\n" in raw, raw)
            }
            store.removeDraft(draftId, DraftTombstoneNode.SENT)
            store.deleteMessages(listOf(answered, later))
        }
        assertEquals(4, sent.size)
    }

    @Test
    fun `a reply begun elsewhere isn't replaced by a draft that doesn't answer the same message, or whose copy couldn't say so`() {
        val answered = received("m-in", mapOf("Message-ID" to "<in@example.org>"))
        val later = received("m-later", mapOf("Message-ID" to "<later@example.org>"))
        val bare = received("m-bare", mapOf("Message-ID" to "<no-host>"))
        // The same message, as another account holds it.
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        val theirs = received("m-theirs", mapOf("Message-ID" to "<in@example.org>"), other)
        val same = mapOf("in-reply-to" to "<in@example.org>")
        replyElsewhere(1, same, null)
        replyElsewhere(2, same, later)
        replyElsewhere(3, same, theirs)
        replyElsewhere(4, mapOf("references" to "<in@example.org>"), answered)
        replyElsewhere(5, mapOf("in-reply-to" to "<in@example.org> <later@example.org>"), answered)
        replyElsewhere(6, mapOf("in-reply-to" to "<gone@example.org>"), null)
        replyElsewhere(7, mapOf("in-reply-to" to "<no-host>"), bare)
        uploader().round(all = true)
        assertEquals(List(7) { "POST /drafts" }, writes())
        for (n in 1..7) assertEquals("m-phone$n", drafts.getValue("r-phone$n").first)
    }

    @Test
    fun `a reply begun elsewhere from another address of the account isn't replaced by one from its own`() {
        val answered = received("m-in", mapOf("Message-ID" to "<in@example.org>"))
        replyElsewhere(1, mapOf("in-reply-to" to "<in@example.org>", "from" to "Sales <sales@example.com>"), answered)
        replyElsewhere(2, mapOf("in-reply-to" to "<in@example.org>", "from" to "Alex <Me@Example.com>"), answered)
        uploader().round(all = true)
        assertEquals(setOf("POST /drafts", "PUT /drafts/r-phone2"), writes().toSet())
        assertEquals("m-phone1", drafts.getValue("r-phone1").first)
    }

    @Test
    fun `a draft made elsewhere from gmail_com is adopted by its googlemail_com account, the same mailbox`() {
        val german = Ids.account("me@googlemail.com")
        store.saveAccount(AccountNode(id = german, provider = "gmail", email = "me@googlemail.com"))
        drafts["r-web"] = "m-web" to "Message-ID: <web-1@mail.gmail.com>\r\nSubject: From the web\r\n"
        store.saveFetched(german, listOf(Mapping.parse(german, GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "Alex <me@gmail.com>", "subject" to "From the web", "message-id" to "<web-1@mail.gmail.com>")))))
        val made = store.messages(listOf(Ids.message(german, "m-web"))).single().also { store.readForTest(it, german) }
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = german, kind = "new", route = "new", subject = "Edited", html = "<p>edited</p>", open = true, modifiedAt = 0, adopt = made.id))
        DraftUploader(german, store, GmailDrafts(gmail), log = { logged += it }, quietMillis = 0, maxWaitMillis = 0).round(all = true)
        assertEquals(listOf("PUT /drafts/r-web"), writes())
    }

    @Test
    fun `a Discard undone brings back the draft and its copy in Gmail, written here or begun elsewhere, adopted yet or not`() {
        for ((i, from) in listOf("here", "elsewhere", "elsewhere, not adopted yet").withIndex()) {
            drafts.clear()
            val draftId = "d0000000-0000-4000-8000-00000000004$i"
            var adopt: String? = null
            if (from != "here") {
                drafts["r-web$i"] = "m-web$i" to "Message-ID: <web-$i@mail.gmail.com>\r\nSubject: Plans\r\n"
                val made = GmailMessage("m-web$i", "gt-web$i", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "Plans", "message-id" to "<web-$i@mail.gmail.com>"))
                store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
                adopt = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }.id
            }
            val up = uploader()
            save(1, draftId = draftId, adopt = adopt)
            if ("not adopted" !in from) {
                up.round()
                assertEquals(1, drafts.size, from)
            }
            store.removeDraft(draftId, DraftTombstoneNode.DISCARDED, rev = 1)
            up.round()
            if ("not adopted" !in from) assertTrue(drafts.isEmpty(), from)
            // As the page keeps it again: it isn't told what the draft was opened from.
            save(2, draftId = draftId)
            up.round()
            up.round()
            assertEquals(2, store.draft(draftId)!!.rev, from)
            assertEquals(copy(draftId)!!.serverId, drafts.keys.single(), from)
            assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty(), from)
            store.removeDraft(draftId, DraftTombstoneNode.DISCARDED, rev = 2)
            up.round()
        }
    }

    @Test
    fun `Mail's copy edited elsewhere, keeping its Message-ID, is listed once this one goes (rule 3)`() {
        save(1)
        val up = uploader()
        up.round()
        val mid = copy()!!.messageId!!
        // Edited in another app: the same draft, another message, the copy's Message-ID kept.
        drafts["r-1"] = "m-web" to "Message-ID: $mid\r\nSubject: Edited on the web\r\n"
        val web = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "Edited on the web", "message-id" to mid))
        store.saveFetched(acct, listOf(Mapping.parse(acct, web)))
        up.round()
        assertNull(store.draft(id))
        // The server's version is the draft now: listed, not hidden as Mail's own copy.
        assertEquals(listOf("Edited on the web"), store.threads(acct, Place.DRAFTS, 10, null).map { it.subject })
    }

    @Test
    fun `a Discard here doesn't delete the Gmail draft changed elsewhere since`() {
        save(1)
        val up = uploader()
        up.round()
        drafts["r-1"] = "m-web" to "Subject: Edited on the phone\r\n"
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev = 1)
        up.round()
        assertEquals(listOf("POST /drafts"), writes())
        assertEquals("m-web", drafts.getValue("r-1").first)
        assertNull(copy())
    }

    /** A draft made in Gmail on the web Bcc'd to boss@example.com, stored and read, and one here opened from it holding [bcc]. */
    private fun bccElsewhere(bcc: String) {
        drafts["r-web"] = "m-web" to "Message-ID: <web-2@mail.gmail.com>\r\nBcc: The Boss <boss@example.com>\r\nSubject: From the web\r\n"
        val made = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "From the web", "message-id" to "<web-2@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        val message = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
        save(1, subject = "From the web, edited", adopt = message.id, open = true, bcc = bcc)
    }

    @Test
    fun `a Gmail draft made elsewhere with a Bcc this one still holds is adopted, its copy keeping the Bcc (#254)`() {
        bccElsewhere("boss@example.com")
        uploader().round(all = true)
        assertEquals(listOf("PUT /drafts/r-web"), writes())
        assertTrue("\r\nBcc: boss@example.com\r\n" in drafts.getValue("r-web").second)
        assertTrue("\r\nSubject: From the web, edited\r\n" in drafts.getValue("r-web").second)
        assertEquals("r-web", copy()!!.serverId)
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
    }

    @Test
    fun `a Gmail draft taken here, changed or deleted elsewhere as it was going, isn't as opened once that send was refused (#347)`() {
        for (deleted in listOf(false, true)) {
            bccElsewhere("boss@example.com")
            val up = uploader()
            up.round(all = true)
            assertTrue(up.asOpened(id, null).same)
            if (deleted) drafts.remove("r-web") else drafts["r-web"] = "m-phone" to "Message-ID: <web-2@mail.gmail.com>\r\nSubject: Edited on the phone\r\n"
            turnAway = 400 to "invalidArgument"
            assertFailsWith<GmailException> { send() }
            turnAway = null
            assertEquals(false to !deleted, up.asOpened(id, null).let { it.same to it.changed })
            store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftCopy DETACH DELETE n")
            drafts.clear()
        }
    }

    @Test
    fun `a Gmail draft made elsewhere Bcc'd to someone this one no longer is isn't replaced, both are kept (#254)`() {
        bccElsewhere("ana@example.com")
        uploader().round(all = true)
        assertEquals(listOf("POST /drafts"), writes())
        assertTrue("\r\nBcc: The Boss <boss@example.com>\r\n" in drafts.getValue("r-web").second)
        assertEquals(1, store.threads(acct, Place.DRAFTS, 10, null).size)
        assertNotEquals("r-web", copy()!!.serverId)
    }

    @Test
    fun `a Gmail draft made elsewhere has its Bcc read from Gmail, as the page asks as it opens it (#254)`() {
        bccElsewhere("")
        val m = store.messages(listOf(Ids.message(acct, "m-web"))).single()
        assertEquals(listOf(Address("boss@example.com", "The Boss")), uploader().bccOf(m))
        drafts["r-web"] = "m-web" to "Message-ID: <web-2@mail.gmail.com>\r\nSubject: From the web\r\n"
        assertEquals(emptyList(), uploader().bccOf(m))
        drafts.remove("r-web")
        assertNull(uploader().bccOf(m))
        // Only the account's own drafts: never a message of another, nor one not a draft.
        assertNull(uploader().bccOf(m.copy(labelIds = listOf("SENT"))))
        assertNull(uploader().bccOf(m.copy(account = "gmail:other@example.com")))
        assertTrue(writes().isEmpty())
    }

    /** A draft made in Gmail on the web as [made] (multipart/alternative), stored, and one here opened from it: its draft id. */
    private fun alternativeElsewhere(made: String, mid: String, read: Boolean, picture: Boolean, draftId: String): String {
        drafts["r-$made"] = made to "Message-ID: $mid\r\nSubject: From the web\r\n"
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage(made, "gt-$made", listOf("DRAFT"), "s", 1000, 100, "multipart/alternative", mapOf("from" to "me@example.com", "subject" to "From the web", "message-id" to mid)))))
        val m = Ids.message(acct, made)
        val t = store.messages(listOf(m)).single().threadId
        if (read) store.saveContent(listOf(MailStore.Content(m, t, BodyNode(m, t, acct, 1000, "From the web", "me", "Hi", true), listOfNotNull(
            AttachmentNode("$m:a:1", m, acct, t, 1000, "1.2.2", null, "photo.png", "image/png", 3, contentId = "pic", inline = true, listed = false).takeIf { picture },
        ))))
        save(1, subject = "From the web, edited", adopt = m, open = true, draftId = draftId)
        return "r-$made"
    }

    @Test
    fun `a multipart alternative draft made elsewhere is adopted only once read and holding no picture`() {
        // Not read yet: a picture may be inside (multipart/related within it), so not adopted.
        val unread = alternativeElsewhere("m-a", "<web-a@mail.gmail.com>", read = false, picture = false, draftId = "d0000000-0000-4000-8000-000000000011")
        // Read: an inline picture in it, so not adopted.
        val pictured = alternativeElsewhere("m-b", "<web-b@mail.gmail.com>", read = true, picture = true, draftId = "d0000000-0000-4000-8000-000000000012")
        // Read: text and HTML only, so adopted and updated in place.
        val plain = alternativeElsewhere("m-c", "<web-c@mail.gmail.com>", read = true, picture = false, draftId = "d0000000-0000-4000-8000-000000000013")
        uploader().round(all = true)
        assertEquals(listOf("POST /drafts", "POST /drafts", "PUT /drafts/$plain").sorted(), writes().sorted())
        assertTrue("Subject: From the web\r\n" in drafts.getValue(unread).second)
        assertTrue("Subject: From the web\r\n" in drafts.getValue(pictured).second)
        assertEquals(plain, copy("d0000000-0000-4000-8000-000000000013")!!.serverId)
    }

    @Test
    fun `a draft made elsewhere to an address this one dropped isn't replaced by it, both are kept`() {
        // Written on the phone to the account's own address, taken out of To here.
        drafts["r-web"] = "m-web" to "Message-ID: <web-3@mail.gmail.com>\r\nTo: me@example.com\r\nSubject: Note to self\r\n"
        val made = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "me@example.com", "subject" to "Note to self", "message-id" to "<web-3@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        val message = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", to = "", subject = "Note to self, edited", html = "<p>edited</p>", open = true, modifiedAt = 0, adopt = message.id))
        uploader().round(all = true)
        assertEquals(listOf("POST /drafts"), writes())
        assertTrue("\r\nTo: me@example.com\r\n" in drafts.getValue("r-web").second)
        assertEquals(1, store.threads(acct, Place.DRAFTS, 10, null).size)
    }

    @Test
    fun `Gmail's rate limit isn't a refused sign-in, so the copy is made later`() {
        save(1)
        turnAway = 403 to "userRateLimitExceeded"
        val up = uploader()
        up.round()
        assertTrue(!up.refused)
        turnAway = null
        up.round(all = true)
        assertEquals(1, drafts.size)
        // Nor is a 403 for another reason (a sync round that met it wouldn't say to sign in again): tried again later.
        turnAway = 403 to "insufficientPermissions"
        save(2)
        up.round()
        assertTrue(!up.refused)
        // A 401 after a refresh is one.
        val token = dir.resolve("renewed.json")
        server.createContext("/renew") { ex -> ex.use { val b = """{"access_token":"t2"}""".toByteArray(); it.sendResponseHeaders(200, b.size.toLong()); it.responseBody.write(b) } }
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:${server.address.port}/renew","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        val client = GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
        turnAway = 401 to "authError"
        val turnedDown = DraftUploader(acct, store, GmailDrafts(client), log = { logged += it }, quietMillis = 0, maxWaitMillis = 0)
        turnedDown.round()
        assertTrue(turnedDown.refused)
    }

    @Test
    fun `signed out and in again as its copy is sent, the send's answer leaves alone the copy made since`() {
        save(1)
        uploader().round()
        val since = DraftCopyNode(DraftCopyNode.idOf(id, acct), id, acct, "<d-since.mail@example.com>", "r-since", "m-since", 2)
        whileSending = {
            store.removeAccount(acct)
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
            save(2)
            store.saveDraftCopy(since)
        }
        send()
        assertEquals(since, copy())
    }

    @Test
    fun `Google's sign-in failing isn't a refused sign-in, one it withdrew is`() {
        var status = 503
        var error = "internal_failure"
        server.createContext("/token") { ex -> ex.use { val b = """{"error":"$error"}""".toByteArray(); it.sendResponseHeaders(status, b.size.toLong()); it.responseBody.write(b) } }
        val token = dir.resolve("expired.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:${server.address.port}/token","client_id":"c","client_secret":"s","expiry":"2001-01-01T00:00:00Z"}""")
        val client = GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
        val up = DraftUploader(acct, store, GmailDrafts(client), log = { logged += it }, quietMillis = 0)
        save(1)
        up.round()
        assertTrue(!up.refused)
        // Any answer but that the sign-in is withdrawn, a 4xx too, may pass.
        status = 400
        error = "invalid_request"
        up.round(all = true)
        assertTrue(!up.refused)
        error = "invalid_grant"
        up.round(all = true)
        assertTrue(up.refused)
    }

    @Test
    fun `a copy carries its draft's files, a large one by the upload address, and one too large for Gmail stays here (#157)`() {
        val id = "d0000000-0000-4000-8000-00000000f157"
        fun file(name: String, content: ByteArray, size: Long = content.size.toLong()) {
            Files.write(dir.resolve(name), content)
            store.saveOutgoing(org.liberationdata.mail.store.OutgoingFileNode(id = name, name = name, type = "application/pdf", size = size, sha256 = java.security.MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }, at = 0))
        }
        file("small.pdf", ByteArray(1000) { 7 })
        val large = ByteArray(5_000_000) { (it % 251).toByte() }
        file("large.pdf", large)
        // As recorded, over what Gmail takes: its bytes are never read.
        file("huge.pdf", ByteArray(1), size = 26L * 1024 * 1024)
        val up = DraftUploader(acct, store, GmailDrafts(gmail), log = { logged += it }, quietMillis = 0, maxWaitMillis = 0, filesOf = { ids ->
            store.outgoing(ids).map { OutgoingFile(it.name, it.type, null, it.size, it.sha256, dir.resolve(it.id)) }
        })
        fun save(rev: Long, vararg files: String) = store.saveDraftIfNewer(DraftNode(id = id, rev = rev, account = acct, kind = "new", route = "new", subject = "Plans", html = "<p>v$rev</p>", attachments = files.toList(), open = false, modifiedAt = 0))
        save(1, "small.pdf")
        up.round()
        assertEquals(listOf("POST /drafts"), writes())
        assertTrue("filename=\"small.pdf\"" in drafts.values.single().second)
        save(2, "small.pdf", "large.pdf")
        up.round()
        assertEquals("PUT /upload/drafts/r-1", writes().last())
        assertEquals("r-1", json.readTree(uploadedAbout.single())["id"].asText())
        val there = drafts.values.single().second
        assertTrue(Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(large) in there)
        assertEquals(store.draftCopy(id, acct)!!.messageId, messageIdOf(there))
        save(3, "huge.pdf")
        repeat(2) { up.round(all = true) }
        assertEquals("DELETE /drafts/r-1", writes().last())
        assertEquals("Kept on this computer only: too large for Gmail’s Drafts", up.keptHere(store.draft(id)!!))
        save(4, "large.pdf")
        up.round()
        assertEquals("POST /upload/drafts", writes().last())
        assertEquals(null, up.keptHere(store.draft(id)!!))
        // Gmail's own word for it, its text long besides.
        tooLarge = true
        save(5, "large.pdf")
        repeat(2) { up.round(all = true) }
        assertTrue(drafts.isEmpty())
        assertEquals("Kept on this computer only: too large for Gmail’s Drafts", up.keptHere(store.draft(id)!!))
    }

    @Test
    fun `an upload in a copy's place cut off before its end isn't sent again at once, and doesn't say Gmail is away (#157)`() {
        val content = ByteArray(12_000_000) { (it % 251).toByte() }
        Files.write(dir.resolve("film.mp4"), content)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
        val film = OutgoingFile("film.mp4", "video/mp4", null, content.size.toLong(), sha, dir.resolve("film.mp4"))
        fun mail() = Outgoing.written(OutgoingMessage(from = Address("me@example.com", null), to = emptyList(), subject = "Plans", text = "v1", html = "<p>v1</p>", draft = true, files = listOf(film)))
        cutOff = true
        assertFailsWith<java.io.IOException> { gmail.updateDraft("r-1", mail(), null) }
        assertEquals(1, uploadTries.get())
        assertEquals(null, gmail.silentSince)
        // Nor is a new one: made on the next try, once.
        assertFailsWith<java.io.IOException> { gmail.createDraft(mail(), null) }
        assertEquals(2, uploadTries.get())
        cutOff = false
        gmail.createDraft(mail(), null)
        assertEquals(1, drafts.size)
    }
}
