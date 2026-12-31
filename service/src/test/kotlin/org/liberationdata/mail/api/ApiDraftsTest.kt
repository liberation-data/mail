package org.liberationdata.mail.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.DraftCopyNode
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Drafts (#42): kept on this computer as Compose saves them, forgotten on Discard or once their message has been sent. */
class ApiDraftsTest {
    private val dir = Files.createTempDirectory("api-drafts-test")
    private val file = dir.resolve("mail.db")
    private var store = MailStore(file)
    private val acct = Ids.account("me@example.com")
    private val secret = "s".repeat(64)
    private val sent = Collections.synchronizedList(mutableListOf<SendRequest>())
    @Volatile private var fails: Exception? = null
    private val outbox = Outbox { _, request ->
        fails?.let { throw it }
        sent += request
        "sent1"
    }
    private val servers = mutableListOf<ApiServer>()
    private val http = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()
    private val draftId = "7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c8d"
    private val sendId = "0b5b1a52-6c6e-4c1f-8a7d-2e9f1c3b5a7d"

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @AfterTest
    fun stop() {
        servers.forEach { it.stop() }
        store.close()
    }

    private fun serve(): Int {
        val port = ServerSocket(0).use { it.localPort }
        servers += ApiServer(store, null, port, outbox = outbox, secret = secret).also { it.start() }
        return port
    }

    private fun draft(
        to: String = "tess@example.org", html: String = "<p>Hello Tess</p>", open: Boolean = true, id: String = draftId, rev: Long = 1,
        account: String = "me@example.com",
    ) =
        """{"id":"$id","rev":$rev,"account":"$account","kind":"reply","route":"reply:t1","threadId":"t1","inReplyTo":"gmail:me@example.com:m:1",""" +
            """"to":"$to","cc":"","bcc":"","subject":"Re: Hi","html":"$html","attachments":[],"sendId":"$sendId","open":$open}"""

    private fun call(port: Int, method: String, path: String, body: String? = null, withSecret: Boolean = true): Pair<Int, Map<String, Any?>> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
            .header("Content-Type", "application/json")
        if (withSecret) req.header("X-Mail-Secret", secret)
        val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readValue(res.body())
    }

    @Suppress("UNCHECKED_CAST")
    private fun listed(port: Int): List<Map<String, Any?>> = call(port, "GET", "/api/drafts").second["drafts"] as List<Map<String, Any?>>

    private fun send(port: Int, retry: Boolean = false) = call(
        port, "POST", "/api/send",
        """{"to":"tess@example.org","subject":"Re: Hi","text":"Hello","html":"<p>Hello Tess</p>","sendId":"$sendId","draft":"$draftId"${if (retry) ""","retry":true""" else ""}}""",
    )

    @Test
    fun `a save names a draft made elsewhere to adopt, and no save, Discard or Undo changes its copy`() {
        val port = serve()
        fun gm(id: String, labels: List<String>) = org.liberationdata.mail.gmail.GmailMessage(id, "gt-$id", labels, "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "Plans"))
        store.saveFetched(acct, listOf(org.liberationdata.mail.gmail.Mapping.parse(acct, gm("web1", listOf("DRAFT"))), org.liberationdata.mail.gmail.Mapping.parse(acct, gm("in1", listOf("INBOX")))))
        val web = Ids.message(acct, "web1")
        // Shown as a draft made elsewhere, for the page to open in Compose.
        val (_, page) = call(port, "GET", "/api/threads?place=drafts")
        @Suppress("UNCHECKED_CAST")
        val shown = ((page["threads"] as List<Map<String, Any?>>).single()["messages"] as List<Map<String, Any?>>).single()
        assertEquals(true, shown["draft"])
        // Only a draft, in the account it goes from, is adopted; the answer never gives it back.
        val (_, saved) = call(port, "PUT", "/api/drafts/$draftId", draft().dropLast(1) + ""","server":"$web"}""")
        assertNull(saved["server"])
        assertEquals(web, store.draft(draftId)!!.adopt)
        // Given back as the one it is still to adopt, listed too (after a restart, the page's one link to it: #260).
        assertEquals(web, saved["adopt"])
        assertEquals(false, saved["apart"])
        assertEquals(web, listed(port).single()["adopt"])
        val other = "7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c90"
        val (_, notOne) = call(port, "PUT", "/api/drafts/$other", draft(id = other).dropLast(1) + ""","server":"${Ids.message(acct, "in1")}"}""")
        assertNull(store.draft(other)!!.adopt)
        assertNull(notOne["adopt"])
        // Gone from here before the first save (changed on another device, say), or in another account of Mail's than it goes from, it is named still, so Send asks after it (#347).
        val gone = "7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c91"
        val (_, late) = call(port, "PUT", "/api/drafts/$gone", draft(id = gone).dropLast(1) + ""","server":"${Ids.message(acct, "web0")}"}""")
        assertEquals(Ids.message(acct, "web0"), late["openedFrom"])
        val (_, moved) = call(port, "PUT", "/api/drafts/$gone", draft(id = gone, rev = 2))
        assertEquals(Ids.message(acct, "web0"), moved["openedFrom"])
        val b = "gmail:other@example.com"
        store.saveAccount(AccountNode(id = b, provider = "gmail", email = "other@example.com"))
        val (_, fromB) = call(port, "PUT", "/api/drafts/7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c92", draft(id = "7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c92", account = "other@example.com").dropLast(1) + ""","server":"$web"}""")
        assertEquals(web, fromB["openedFrom"])
        // One Compose can't hold all of (a picture, a table) isn't asked to be adopted, only named: it is given back still,
        // so opened again, after a restart too, Send asks after it; and it stays a draft of its own.
        val apart = "7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c93"
        for (rev in 1L..2L) {
            val (_, named) = call(port, "PUT", "/api/drafts/$apart", draft(id = apart, rev = rev).dropLast(1) + ""","server":null,"openedFrom":"$web"}""")
            assertEquals(web, named["openedFrom"])
            assertNull(named["adopt"])
            // Compose says so (#67).
            assertEquals(true, named["apart"])
        }
        assertEquals("apart", store.draft(apart)!!.adopted)
        // That Compose put its files on this one is kept from the save that names it (#157), and means nothing for one only named.
        val withFiles = "7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c94"
        for ((rev, more) in listOf(""","server":"$web","serverFiles":true""", "").withIndex()) {
            val (_, took) = call(port, "PUT", "/api/drafts/$withFiles", draft(id = withFiles, rev = rev + 1L).dropLast(1) + "$more}")
            assertNull(took["serverFiles"])
            assertEquals(true, store.draft(withFiles)!!.tookFiles)
        }
        store.removeDraft(withFiles, org.liberationdata.mail.store.DraftTombstoneNode.DISCARDED)
        call(port, "PUT", "/api/drafts/$apart", draft(id = apart, rev = 3).dropLast(1) + ""","openedFrom":"$web","serverFiles":true}""")
        assertNull(store.draft(apart)!!.tookFiles)
        // One it is to adopt, saved again as the service gave it back (no `server`), is still to be adopted.
        call(port, "PUT", "/api/drafts/$draftId", draft(rev = 2).dropLast(1) + ""","openedFrom":"$web"}""")
        assertNull(store.draft(draftId)!!.adopted)
        assertEquals(web, listed(port).single { it["id"] == draftId }["adopt"])
        store.removeDraft(apart, org.liberationdata.mail.store.DraftTombstoneNode.DISCARDED)
        store.removeAccount(b)
        store.removeDraft(gone, org.liberationdata.mail.store.DraftTombstoneNode.DISCARDED)
        // A save giving `adopt` back (the page saving a draft as listed) asks for nothing.
        call(port, "PUT", "/api/drafts/$other", draft(id = other, rev = 2).dropLast(1) + ""","adopt":"$web"}""")
        assertEquals(2, store.draft(other)!!.rev)
        assertNull(store.draft(other)!!.adopt)
        call(port, "DELETE", "/api/drafts/$other?rev=2")
        // The uploader's: it stays as it is through the page's saves, a Discard and its Undo, which know nothing of it.
        val copy = store.saveDraftCopy(DraftCopyNode(DraftCopyNode.idOf(draftId, acct), draftId, acct, "<d-1.mail@example.com>", "r-1", "m-1", 1))
        // Adopted (or found it couldn't be: a copy of its own either way), it has none to adopt.
        assertNull(listed(port).single()["adopt"])
        val (_, later) = call(port, "PUT", "/api/drafts/$draftId", draft(rev = 3, html = "<p>Later</p>"))
        assertNull(later["adopt"])
        assertEquals(3, store.draft(draftId)!!.rev)
        assertEquals(copy, store.draftCopy(draftId, acct))
        call(port, "DELETE", "/api/drafts/$draftId?rev=3")
        assertNull(store.draft(draftId))
        assertEquals(copy, store.draftCopy(draftId, acct))
        call(port, "PUT", "/api/drafts/$draftId", draft(rev = 4))
        assertEquals(copy, store.draftCopy(draftId, acct))
        assertNull(store.draftTombstone(draftId))
    }

    @Test
    fun `a draft names the draft made elsewhere whose Bcc Compose hasn't read yet, and one kept before #254 names the one it adopts (#257)`() {
        val port = serve()
        fun gm(id: String) = org.liberationdata.mail.gmail.GmailMessage(id, "gt-$id", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "Plans"))
        store.saveFetched(acct, listOf(org.liberationdata.mail.gmail.Mapping.parse(acct, gm("web1"))))
        val web = Ids.message(acct, "web1")
        // Not read yet: given back, so Compose reads it as the draft opens again.
        call(port, "PUT", "/api/drafts/$draftId", draft().dropLast(1) + ""","server":"$web","bccFrom":"$web"}""")
        assertEquals(web, listed(port).single()["bccFrom"])
        // Read: none.
        call(port, "PUT", "/api/drafts/$draftId", draft(rev = 2).dropLast(1) + ""","server":"$web","bccFrom":""}""")
        assertEquals("", listed(port).single()["bccFrom"])
        assertEquals(web, store.draft(draftId)!!.adopt)
        // Kept before #254 (no bccFrom): the one it adopts, read as it opens.
        store.transaction { store.count("MATCH (d:Draft {id: ${'$'}id}) REMOVE d.bccFrom RETURN count(d)", mapOf("id" to draftId)) }
        assertNull(store.draft(draftId)!!.bccFrom)
        assertEquals(web, listed(port).single()["bccFrom"])
        // A draft never opened from one names none.
        val other = "7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c90"
        call(port, "PUT", "/api/drafts/$other", draft(id = other))
        assertEquals("", listed(port).single { it["id"] == other }["bccFrom"])
    }

    @Test
    fun `a draft made elsewhere names the message it is a reply to, only when its own account holds it and it is one message`() {
        val port = serve()
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        fun save(account: String, id: String, thread: String, label: String, vararg headers: Pair<String, String>) = store.saveFetched(
            account, listOf(org.liberationdata.mail.gmail.Mapping.parse(account, org.liberationdata.mail.gmail.GmailMessage(id, thread, listOf(label), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to id) + headers))),
        )
        save(acct, "in1", "gt-in", "INBOX", "message-id" to "<in1@example.org>")
        save(acct, "in2", "gt-in", "INBOX", "message-id" to "<in2@example.org>", "in-reply-to" to "<in1@example.org>")
        save(other, "theirs", "gt-theirs", "INBOX", "message-id" to "<theirs@example.org>")
        // A newer message has come; References name others too. And a draft, which isn't what another answers.
        save(acct, "reply", "gt-in", "DRAFT", "message-id" to "<reply@phone>", "in-reply-to" to "<in1@example.org>", "references" to "<old@example.org> <in1@example.org>")
        save(acct, "to-draft", "gt-a", "DRAFT", "in-reply-to" to "<reply@phone>")
        save(acct, "references-alone", "gt-b", "DRAFT", "references" to "<in1@example.org>")
        save(acct, "several", "gt-c", "DRAFT", "in-reply-to" to "<in1@example.org> <in2@example.org>")
        save(acct, "unknown", "gt-d", "DRAFT", "in-reply-to" to "<gone@example.org>")
        save(acct, "in-another-account", "gt-e", "DRAFT", "in-reply-to" to "<theirs@example.org>")
        save(acct, "new", "gt-f", "DRAFT")
        val ids = listOf("gt-in", "gt-a", "gt-b", "gt-c", "gt-d", "gt-e", "gt-f").joinToString(",") { Ids.thread(acct, it) }
        val (_, page) = call(port, "GET", "/api/threads?ids=$ids")
        @Suppress("UNCHECKED_CAST")
        val shown = (page["threads"] as List<Map<String, Any?>>).flatMap { it["messages"] as List<Map<String, Any?>> }
        assertEquals(9, shown.size)
        val named = shown.filter { "answers" in it }
        assertEquals(listOf<Any?>(Ids.message(acct, "reply")), named.map { it["id"] })
        assertEquals<Any?>(mapOf("id" to Ids.message(acct, "in1"), "thread" to Ids.thread(acct, "gt-in")), named.single()["answers"])
    }

    @Test
    fun `a draft is kept, changed in place, listed and deleted`() {
        val port = serve()
        val (status, saved) = call(port, "PUT", "/api/drafts/$draftId", draft())
        assertEquals(200, status)
        assertEquals("me@example.com", saved["account"])
        assertTrue((saved["modifiedAt"] as Number).toLong() > 0)
        assertEquals(acct, store.draft(draftId)!!.account)

        assertEquals(200, call(port, "PUT", "/api/drafts/$draftId", draft(to = "kai@example.org", html = "<p>Hello Kai</p>", open = false, rev = 2)).first)
        val one = listed(port).single()
        assertEquals("kai@example.org", one["to"])
        assertEquals("<p>Hello Kai</p>", one["html"])
        assertEquals(false, one["open"])
        assertEquals("reply:t1", one["route"])
        assertEquals(sendId, one["sendId"])
        assertEquals("kai@example.org", call(port, "GET", "/api/drafts/$draftId").second["to"])

        // Newest first.
        val other = "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d"
        call(port, "PUT", "/api/drafts/$other", draft(id = other))
        assertEquals(listOf(other, draftId), listed(port).map { it["id"] })

        assertEquals(200 to mapOf<String, Any?>("removed" to true), call(port, "DELETE", "/api/drafts/$draftId"))
        assertEquals(200 to mapOf<String, Any?>("removed" to false), call(port, "DELETE", "/api/drafts/$draftId"))
        assertEquals(listOf(other), listed(port).map { it["id"] })
        assertEquals(404, call(port, "GET", "/api/drafts/$draftId").first)
    }

    @Test
    fun `changes need the secret, and what isn't a draft is refused`() {
        val port = serve()
        assertEquals(403, call(port, "PUT", "/api/drafts/$draftId", draft(), withSecret = false).first)
        call(port, "PUT", "/api/drafts/$draftId", draft())
        assertEquals(403, call(port, "DELETE", "/api/drafts/$draftId", withSecret = false).first)
        assertEquals(1, listed(port).size)

        assertEquals(400, call(port, "PUT", "/api/drafts/$draftId", "{").first)
        // The id in the path is the draft's own.
        assertEquals(400, call(port, "PUT", "/api/drafts/$draftId", draft(id = "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d")).first)
        assertEquals(400, call(port, "PUT", "/api/drafts/$draftId", draft().replace("\"reply\"", "\"other\"")).first)
        assertEquals(404, call(port, "PUT", "/api/drafts/short", draft(id = "short")).first)
        assertEquals(405, call(port, "POST", "/api/drafts", draft()).first)
    }

    @Test
    fun `a draft over 10 MB is too large to keep (413), counted in UTF-8 bytes as sent, and the version kept stays (#445)`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft())
        // ApiServer.MAX_SEND_BYTES, as the page has it too (drafts.ts, MOST_DRAFT_BYTES).
        val most = 10 * 1024 * 1024
        // Fewer characters than the limit, but two bytes each: the page measures it the same way (drafts.ts, overLimit).
        val accents = draft(html = "é".repeat(most / 2), rev = 2)
        assertTrue(accents.length < most)
        assertEquals(413 to mapOf<String, Any?>("error" to "This draft is too large to keep."), call(port, "PUT", "/api/drafts/$draftId", accents))
        assertEquals(413, call(port, "PUT", "/api/drafts/$draftId", draft(html = "a".repeat(most), rev = 2)).first)
        assertEquals("<p>Hello Tess</p>", store.draft(draftId)!!.html)
        // Just under it, whole: kept.
        val fits = draft(html = "a", rev = 2).let { draft(html = "a".repeat(most - it.toByteArray().size + 1), rev = 2) }
        assertEquals(most, fits.toByteArray().size)
        assertEquals(200, call(port, "PUT", "/api/drafts/$draftId", fits).first)
        assertEquals(most - draft(html = "", rev = 2).toByteArray().size, store.draft(draftId)!!.html.length)
    }

    @Test
    fun `a send that went forgets its draft, and a save that comes after doesn't bring it back`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft())
        assertEquals(200, send(port).first)
        assertEquals(draftId, sent.single().draft)
        assertNull(store.draft(draftId))
        assertEquals(409, call(port, "PUT", "/api/drafts/$draftId", draft()).first)
        assertTrue(listed(port).isEmpty())
    }

    @Test
    fun `a send that fails, or may not have gone, keeps its draft`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft())
        fails = SendUncertainException("Gmail answered HTTP 503")
        assertEquals(502, send(port).first)
        fails = java.io.IOException("down")
        assertEquals(502, send(port).first)
        assertEquals("tess@example.org", store.draft(draftId)!!.to)
        // Still saved as it changes.
        assertEquals(200, call(port, "PUT", "/api/drafts/$draftId", draft(to = "kai@example.org", rev = 2)).first)
    }

    @Test
    fun `a crash between save and send leaves the draft at the next start, and its send still goes once`() {
        var port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft())
        // Send was pressed and the message waited in the Outbox when everything stopped: nothing was sent.
        servers.removeLast().stop()
        store.close()
        store = MailStore(file)
        port = serve()
        val kept = listed(port).single()
        assertEquals(true, kept["open"])
        assertEquals(sendId, kept["sendId"])
        // Opened again and sent, with the send id it had.
        assertEquals(200, send(port, retry = true).first)
        assertEquals(sendId, sent.single().sendId)
        assertTrue(listed(port).isEmpty())
    }

    @Test
    fun `signing out deletes the account's drafts`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft())
        store.removeAccount(acct)
        assertTrue(listed(port).isEmpty())
    }

    @Test
    fun `a save older than what is kept changes nothing, and is answered with what is kept`() {
        val port = serve()
        assertEquals(3L, (call(port, "PUT", "/api/drafts/$draftId", draft(to = "kai@example.org", rev = 3)).second["rev"] as Number).toLong())
        // A retry or a slow save of an earlier version, landing late: what is kept is newer, and stays.
        for (rev in listOf(2L, 3L)) {
            val (status, answer) = call(port, "PUT", "/api/drafts/$draftId", draft(to = "tess@example.org", rev = rev))
            assertEquals(200, status)
            assertEquals(3L, (answer["rev"] as Number).toLong())
            assertEquals("kai@example.org", answer["to"])
        }
        assertEquals("kai@example.org", store.draft(draftId)!!.to)
        assertEquals(200, call(port, "PUT", "/api/drafts/$draftId", draft(to = "ana@example.org", rev = 4)).first)
        assertEquals("ana@example.org", store.draft(draftId)!!.to)
        assertEquals(4L, store.draft(draftId)!!.rev)
    }

    @Test
    fun `a draft for an account not signed in is refused for good, and none is made`() {
        val port = serve()
        val (status, answer) = call(port, "PUT", "/api/drafts/$draftId", draft(account = "gone@example.com"))
        assertEquals(422, status)
        assertTrue((answer["error"] as String).isNotEmpty())
        assertNull(store.draft(draftId))
        // Signed out while it was being written: a save after that doesn't make it again.
        call(port, "PUT", "/api/drafts/$draftId", draft())
        store.removeAccount(acct)
        assertEquals(422, call(port, "PUT", "/api/drafts/$draftId", draft(rev = 2)).first)
        assertNull(store.draft(draftId))
    }

    @Test
    fun `a draft kept before drafts had revisions reads as revision 0, and the next save replaces it`() {
        store.transaction {
            store.count(
                """CREATE (d:Draft {id: ${'$'}id, account: ${'$'}a, kind: 'new', route: 'new', to: 'old@example.org', cc: '', bcc: '', subject: '',
                   html: '', attachments: [], open: true, modifiedAt: 1}) RETURN count(d)""",
                mapOf("id" to draftId, "a" to acct),
            )
        }
        val kept = store.draft(draftId)!!
        assertEquals(0L, kept.rev)
        assertEquals("old@example.org", kept.to)
        val port = serve()
        assertEquals(0L, (listed(port).single()["rev"] as Number).toLong())
        assertEquals(200, call(port, "PUT", "/api/drafts/$draftId", draft(rev = 1)).first)
        assertEquals("tess@example.org", store.draft(draftId)!!.to)
    }

    @Test
    fun `a discarded draft stays gone, a late save or an old copy of it is refused, and it isn't listed`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft(rev = 2))
        // Discarded by the page that had given out revisions up to 4 (3 and 4 still on their way).
        assertEquals(200 to mapOf<String, Any?>("removed" to true), call(port, "DELETE", "/api/drafts/$draftId?rev=4"))
        for (rev in listOf(1L, 2L, 3L, 4L)) assertEquals(410, call(port, "PUT", "/api/drafts/$draftId", draft(rev = rev)).first, "rev $rev")
        assertNull(store.draft(draftId))
        assertTrue(listed(port).isEmpty())
        assertEquals(404, call(port, "GET", "/api/drafts/$draftId").first)
        // And so after a restart: the marker is kept in the store.
        servers.removeLast().stop()
        store.close()
        store = MailStore(file)
        val again = serve()
        assertEquals(410, call(again, "PUT", "/api/drafts/$draftId", draft(rev = 4)).first)
        assertTrue(listed(again).isEmpty())
    }

    @Test
    fun `a discarded draft's tombstone is as new as the draft kept, though the Discard named no revision`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft(rev = 5))
        call(port, "DELETE", "/api/drafts/$draftId")
        assertEquals(410, call(port, "PUT", "/api/drafts/$draftId", draft(rev = 5)).first)
        assertEquals(5L, store.draftTombstone(draftId)!!.rev)
    }

    @Test
    fun `Undo of a Discard keeps the draft again, with a revision above the tombstone's`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft(rev = 2))
        call(port, "DELETE", "/api/drafts/$draftId?rev=2")
        val (status, kept) = call(port, "PUT", "/api/drafts/$draftId", draft(rev = 3, open = false))
        assertEquals(200, status)
        assertEquals(3L, (kept["rev"] as Number).toLong())
        assertEquals(false, listed(port).single()["open"])
        assertNull(store.draftTombstone(draftId))
        // A late save from before the Discard is older than what is kept now.
        assertEquals(3L, (call(port, "PUT", "/api/drafts/$draftId", draft(rev = 2)).second["rev"] as Number).toLong())
    }

    @Test
    fun `a sent draft never comes back, whatever its revision, after a restart, or a Discard`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft(rev = 2))
        assertEquals(200, send(port).first)
        assertEquals("sent", store.draftTombstone(draftId)!!.reason)
        // The page's own Discard of it after (drafts.sent) leaves it sent.
        call(port, "DELETE", "/api/drafts/$draftId?rev=9")
        assertEquals("sent", store.draftTombstone(draftId)!!.reason)
        for (rev in listOf(2L, 3L, 10L, 1000L)) assertEquals(409, call(port, "PUT", "/api/drafts/$draftId", draft(rev = rev)).first, "rev $rev")
        servers.removeLast().stop()
        store.close()
        store = MailStore(file)
        val again = serve()
        assertEquals(409, call(again, "PUT", "/api/drafts/$draftId", draft(rev = 11)).first)
        assertTrue(listed(again).isEmpty())
    }

    @Test
    fun `a send whose tombstone couldn't be written stays sent, not discarded, after the page's Discard`() {
        // The store fails as the send's tombstone is written: a damaged tombstone can't be read.
        val damaging = Outbox { _, request ->
            store.execForTest("CREATE (g:DraftTombstone {id: \$id})", mapOf("id" to draftId))
            sent += request
            "sent1"
        }
        val damagedPort = ServerSocket(0).use { it.localPort }
        servers += ApiServer(store, null, damagedPort, outbox = damaging, secret = secret).also { it.start() }
        call(damagedPort, "PUT", "/api/drafts/$draftId", draft(rev = 2))
        assertEquals(200, send(damagedPort).first)
        store.execForTest("MATCH (g:DraftTombstone {id: \$id}) DETACH DELETE g", mapOf("id" to draftId))
        // The page's drafts.sent: its Discard names a revision above every save, but the message has gone.
        assertEquals(200, call(damagedPort, "DELETE", "/api/drafts/$draftId?rev=9").first)
        assertEquals("sent", store.draftTombstone(draftId)!!.reason)
        servers.forEach { it.stop() }
        servers.clear()
        store.close()
        store = MailStore(file)
        val again = serve()
        assertEquals(409, call(again, "PUT", "/api/drafts/$draftId", draft(rev = 10)).first)
        assertTrue(listed(again).isEmpty())
    }

    @Test
    fun `a send of a draft never saved still leaves its tombstone`() {
        val port = serve()
        assertEquals(200, send(port).first)
        assertEquals(409, call(port, "PUT", "/api/drafts/$draftId", draft()).first)
    }

    @Test
    fun `tombstones are kept however old, so a copy the page kept that long can't bring a removed draft back`() {
        val year = 365 * 24 * 60 * 60 * 1000L
        val old = "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d"
        store.removeDraft(old, DraftTombstoneNode.DISCARDED, 3, at = System.currentTimeMillis() - year)
        store.removeDraft(draftId, DraftTombstoneNode.SENT, 3, at = System.currentTimeMillis() - year)
        val port = serve()
        assertEquals(410, call(port, "PUT", "/api/drafts/$old", draft(id = old, rev = 3)).first)
        assertEquals(409, call(port, "PUT", "/api/drafts/$draftId", draft(rev = 3)).first)
    }

    @Test
    fun `a Discard naming no revision or a bad one counts the kept draft's, and its tombstone goes with its account`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft(rev = 3))
        assertEquals(200, call(port, "DELETE", "/api/drafts/$draftId?rev=abc").first)
        assertEquals(3L, store.draftTombstone(draftId)!!.rev)
        call(port, "DELETE", "/api/drafts/$draftId?rev=-7")
        assertEquals(3L, store.draftTombstone(draftId)!!.rev)
        // Signed out: signing out erases the account's data from disk, its tombstones too, and a save of the draft, an old
        // copy or an Undo, is refused as its account isn't signed in.
        store.removeAccount(acct)
        assertNull(store.draftTombstone(draftId))
        assertEquals(422, call(port, "PUT", "/api/drafts/$draftId", draft(rev = 3)).first)
        assertEquals(422, call(port, "PUT", "/api/drafts/$draftId", draft(rev = 4)).first)
    }

    @Test
    fun `a sent draft's tombstone outlasts its account's sign-out, without the account, so a copy signed in again isn't sent twice`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft(rev = 3))
        store.removeDraft(draftId, DraftTombstoneNode.SENT)
        store.removeAccount(acct)
        // Nothing of the account is left on it.
        assertEquals(DraftTombstoneNode.SENT to null, store.draftTombstone(draftId)!!.let { it.reason to it.account })
        // Signed in again, a copy the page kept is still refused as sent.
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        assertEquals(409, call(port, "PUT", "/api/drafts/$draftId", draft(rev = 3)).first)
        assertNull(store.draft(draftId))
    }

    @Test
    fun `a tombstone stays while its account does, though another is signed out of`() {
        val port = serve()
        call(port, "PUT", "/api/drafts/$draftId", draft(rev = 3))
        call(port, "DELETE", "/api/drafts/$draftId?rev=3")
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        store.removeAccount(other)
        assertEquals(acct, store.draftTombstone(draftId)!!.account)
        assertEquals(410, call(port, "PUT", "/api/drafts/$draftId", draft(rev = 3)).first)
    }

    @Test
    fun `a tombstone of an account that stays forgets what it noted of the mail of one signed out of`() {
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        // A draft opened from one in the other account's Drafts, sent from this one, whose copy there was found gone; then discarded.
        store.saveDraftIfNewer(DraftNode(id = draftId, rev = 3, account = acct, kind = "new", route = "new", html = "<p>Hi</p>", adopt = Ids.message(other, "m1"), modifiedAt = 1))
        store.removeDraft(draftId, DraftTombstoneNode.DISCARDED, rev = 3)
        store.noteGone(draftId, other, from = 1, at = 2)
        store.removeAccount(other)
        val kept = store.draftTombstone(draftId)!!
        assertEquals(listOf(acct, DraftTombstoneNode.DISCARDED, 3L), listOf(kept.account, kept.reason, kept.rev))
        assertEquals(listOf(null, null, null, null), listOf(kept.adopt, kept.goneIn, kept.goneAt, kept.goneFrom))
        assertEquals(410, call(serve(), "PUT", "/api/drafts/$draftId", draft(rev = 3)).first)
    }

    @Test
    fun `a Discard of a draft never saved leaves no tombstone`() {
        val port = serve()
        assertEquals(200 to mapOf<String, Any?>("removed" to false), call(port, "DELETE", "/api/drafts/$draftId"))
        assertNull(store.draftTombstone(draftId))
        // One whose save may be on its way (the page gave out a revision) leaves one.
        call(port, "DELETE", "/api/drafts/$draftId?rev=1")
        assertEquals(410, call(port, "PUT", "/api/drafts/$draftId", draft(rev = 1)).first)
    }
}
