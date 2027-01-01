package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.drafts.DraftUploader
import org.liberationdata.mail.drafts.readForTest
import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.TokenStore
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A draft's copy in a Microsoft account's Drafts (#43, #217), against a made-up Graph: nothing here reaches Microsoft. */
class GraphDraftsTest {
    private val ms = FakeMicrosoft()
    private val dir = Files.createTempDirectory("graph-drafts-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val email = ms.email
    private val acct = Ids.account(email, "microsoft")
    private val json = jacksonObjectMapper()

    private class Kept(var node: ObjectNode?) : TokenStore {
        override fun read() = node?.deepCopy()
        override fun write(node: ObjectNode) {
            this.node = node.deepCopy()
        }
        override fun describe() = "the test's token"
    }

    private val token = OAuthToken(
        Kept(json.createObjectNode().put("refresh_token", ms.firstRefreshToken).put("token_uri", "${ms.root}/common/oauth2/v2.0/token").put("client_id", "00000000-0000-0000-0000-000000000001").put("account", email)),
        keepAccess = false,
    )
    private val logged = mutableListOf<String>()
    private val graph = GraphClient(token, base = ms.base, log = { logged += it }, maxAttempts = 2)
    private val id = "d0000000-0000-4000-8000-000000000001"

    init {
        sync()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        ms.close()
        store.close()
        dir.deleteRecursively()
    }

    private fun sync() = GraphSync(graph, store, email, log = { logged += it }, forget = org.liberationdata.mail.sync.ForgetsBeside(store)).run()

    /** Checks every round (rule 3), not every 5 minutes. */
    private fun uploader() = DraftUploader(acct, store, GraphDrafts(graph, store, acct), forget = org.liberationdata.mail.sync.ForgetsBeside(store), nameFor = { "Ada Lovelace" }, log = { logged += it }, quietMillis = 0, maxWaitMillis = 0, checkEveryMillis = 0)

    private fun save(rev: Long, subject: String = "Plans", open: Boolean = false, inReplyTo: String? = null, adopt: String? = null, to: String = "Tess <tess@example.com>, half-typed") = store.saveDraftIfNewer(
        DraftNode(
            id = id, rev = rev, account = acct, kind = if (inReplyTo != null) "reply" else "new", route = "new", to = to,
            bcc = "boss@example.com", subject = subject, html = "<p>Draft $rev</p>", open = open, modifiedAt = 0, inReplyTo = inReplyTo, adopt = adopt,
        ),
    )

    private fun copy(draftId: String = id) = store.draftCopy(draftId, acct)
    private fun drafts() = ms.messages.values.filter { it.folder == "F-DRAFTS" }

    @Test
    fun `a draft is copied to Drafts as a draft, and its next revision replaces it in place`() {
        save(1)
        val up = uploader()
        up.round()
        val first = drafts().single()
        assertTrue(first.isDraft)
        assertEquals("Plans", first.subjectNow)
        assertEquals("<p>Draft 1</p>", first.body)
        // Bcc kept in the copy; what isn't an address yet left out of it.
        assertEquals(listOf("boss@example.com"), first.bcc.map { it.first })
        assertEquals(listOf("tess@example.com" to "Tess"), first.to)
        val kept = copy()!!
        assertEquals(first.id, kept.serverId)
        assertEquals(first.changeKey, kept.serverMessage)
        assertEquals(kept.messageId, first.internetMessageId)

        // Nothing changed: nothing uploaded again.
        up.round()
        assertEquals(1, ms.requests.count { it == "POST /me/mailFolders/drafts/messages" })

        save(2, subject = "Plans for Friday")
        up.round()
        val second = drafts().single()
        assertEquals(first.id, second.id)
        assertEquals("Plans for Friday", second.subjectNow)
        assertEquals(2, copy()!!.rev)
        assertEquals(second.changeKey, copy()!!.serverMessage)

        // Mail's own copy isn't listed as the server's draft.
        sync()
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
        // Nothing of what it says in the log.
        assertTrue(logged.none { "Plans" in it || "tess" in it })
    }

    @Test
    fun `a draft's copy has every address as it was typed, in any script (#592)`() {
        save(1, subject = "Grüße", to = "Zoë “Zo” <zoë@exämple.org>, a..b@example.com, 田中@example.net")
        uploader().round()
        val made = drafts().single()
        assertEquals(listOf("zoë@exämple.org" to "Zoë “Zo”", "a..b@example.com" to null, "田中@example.net" to null), made.to)
        assertEquals("Grüße", made.subjectNow)
    }

    @Test
    fun `a copy whose making's answer was lost is found by its Message-ID, not made twice`() {
        save(1)
        ms.fail = FakeMicrosoft.Fail.DROP
        ms.failOnly = "/drafts/messages"
        ms.failWrites.set(1)
        uploader().round()
        assertEquals(1, drafts().size)
        assertNull(copy()!!.serverId)
        save(2, subject = "Plans, again")
        uploader().round()
        assertEquals(1, drafts().size)
        assertEquals("Plans, again", drafts().single().subjectNow)
        assertEquals(drafts().single().id, copy()!!.serverId)
    }

    @Test
    fun `a discarded draft's copy is removed for good, and one sent has its copy removed after the send`() {
        save(1)
        val up = uploader()
        up.round()
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev = 1)
        up.round()
        assertTrue(drafts().isEmpty())
        // For good: not left in Deleted Items.
        assertTrue(ms.messages.values.none { it.folder == "F-TRASH" })
        assertTrue(ms.requests.any { it.endsWith("/permanentDelete") })
        assertNull(copy())

        // Undo: copied again; then sent.
        save(2)
        up.round()
        assertEquals(1, drafts().size)
        val outbox = GraphOutbox(graph, store, acct, sentChecks = listOf(Duration.ofMillis(10)))
        OnceOutbox(outbox, outbox::findSent).send(acct, SendRequest(to = "tess@example.com", subject = "Plans", text = "Hi", html = "<p>Hi</p>", sendId = "send-id-draft-000001", draft = id))
        // The copy stays until the send has gone; then (as the API does) the draft goes, and the uploader removes its copy.
        assertEquals(1, drafts().size)
        store.removeDraft(id, DraftTombstoneNode.SENT)
        up.round()
        assertTrue(drafts().isEmpty())
        assertEquals(1, ms.sent.size)
    }

    @Test
    fun `a copy changed elsewhere is left as the server's own, and this draft, changed too, gets a copy of its own`() {
        save(1)
        val up = uploader()
        up.round()
        val theirs = drafts().single()
        // Edited in Outlook: a new changeKey.
        theirs.changeKey = "ck-elsewhere"
        theirs.subjectNow = "Edited in Outlook"
        save(2, subject = "Edited here")
        up.round()
        assertEquals(setOf("Edited in Outlook", "Edited here"), drafts().map { it.subjectNow }.toSet())
        assertNotEquals(theirs.id, copy()!!.serverId)
    }

    @Test
    fun `a discarded draft whose copy was edited in Outlook leaves that copy, never deleting it`() {
        save(1)
        val up = uploader()
        up.round()
        val theirs = drafts().single()
        theirs.changeKey = "ck-elsewhere"
        theirs.subjectNow = "Edited in Outlook"
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev = 1)
        up.round()
        assertEquals(listOf("Edited in Outlook"), drafts().map { it.subjectNow })
        assertTrue(ms.requests.none { it.endsWith("/permanentDelete") })
    }

    private fun listed() = store.threads(acct, Place.DRAFTS, 10, null).map { it.subject }

    @Test
    fun `an unchanged draft whose copy was edited in Outlook is listed as Outlook's, whether the sync or the check came first (#340)`() {
        for (syncFirst in listOf(true, false)) {
            save(if (syncFirst) 1 else 2, to = "tess@example.com")
            val up = uploader()
            up.round()
            val copy = copy()!!.serverId!!
            sync()
            assertEquals(emptyList(), listed())
            ms.edit(copy, "Edited in Outlook")
            // Still Mail's own copy as the sync is given the change, which it isn't given again.
            if (syncFirst) sync()
            up.round()
            assertNull(store.draft(id))
            assertNull(copy())
            assertEquals(listOf("Edited in Outlook"), listed())
            sync()
            assertEquals(listOf("Edited in Outlook"), listed())
            ms.delete(copy)
            sync()
            assertEquals(emptyList(), listed())
        }
    }

    @Test
    fun `a copy edited in Outlook is listed as Outlook's once the draft here has one of its own, or is discarded (#340)`() {
        save(1)
        val up = uploader()
        up.round()
        ms.edit(copy()!!.serverId!!, "Edited in Outlook")
        sync()
        save(2, subject = "Edited here")
        up.round()
        sync()
        assertEquals(listOf("Edited in Outlook"), listed())

        ms.edit(copy()!!.serverId!!, "Edited in Outlook too")
        sync()
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev = 2)
        up.round()
        assertEquals(setOf("Edited in Outlook", "Edited in Outlook too"), listed().toSet())
    }

    @Test
    fun `a draft made in Outlook, taken here and changed there again, is never taken a second time, so Outlook's words stay (#340)`() {
        val other = "microsoft:other@example.org"
        // How the draft here stops having the copy, and is then wanted again.
        val ways = mapOf<String, (DraftUploader) -> Unit>(
            "discarded and undone" to { up -> store.removeDraft(id, DraftTombstoneNode.DISCARDED); up.round() },
            "given a copy of its own, discarded and undone" to { up -> save(20, subject = "Edited here"); up.round(); store.removeDraft(id, DraftTombstoneNode.DISCARDED); up.round() },
            "gone by rule 3 and undone" to { up -> up.round() },
            "moved to another account and back" to { up -> store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 20, account = other)); up.round() },
        )
        for ((way, leave) in ways) {
            val phone = "phone-${ways.keys.indexOf(way)}"
            ms.deliver(FakeMicrosoft.Msg(phone, "F-DRAFTS", "From the phone", Instant.parse("2026-12-01T00:00:00Z"), isRead = true, from = email, isDraft = true, to = listOf("tess@example.com" to null)))
            sync()
            val made = store.heldAs(acct, listOf(phone)).single()
            store.readForTest(store.messages(listOf(made)).single(), acct)
            save(10, subject = "From the phone, edited", adopt = made)
            val up = uploader()
            up.round()
            assertEquals(phone, copy()!!.serverId, way)
            ms.edit(phone, "Edited in Outlook")
            sync()
            leave(up)
            assertEquals(listOf("Edited in Outlook"), listed(), way)
            // Its text read, as the content fetcher does soon; then the draft here again, as the page still names the one it opened.
            store.readForTest(store.messages(store.heldAs(acct, listOf(phone))).single(), acct)
            save(30, subject = "Edited here again", adopt = made)
            up.round()
            save(31, subject = "Edited here again")
            up.round()
            assertEquals("Edited in Outlook", ms.messages.getValue(phone).subjectNow, way)
            assertEquals(setOf("Edited in Outlook", "Edited here again"), drafts().map { it.subjectNow }.toSet(), way)
            assertEquals(listOf("Edited in Outlook"), listed(), way)
            // For the next way.
            store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftTombstone OR n:DraftCopy DETACH DELETE n")
            drafts().forEach { ms.delete(it.id) }
            sync()
            assertEquals(emptyList(), listed(), way)
        }
    }

    @Test
    fun `only a copy changed in Outlook and still in Drafts is read to be stored (#340)`() {
        save(1)
        uploader().round()
        val server = GraphDrafts(graph, store, acct)
        val c = copy()!!
        val h = org.liberationdata.mail.drafts.CopyHandle(c.serverId, c.serverMessage, c.messageId!!)
        assertNull(server.changed(h))
        ms.edit(h.id!!, "Edited in Outlook")
        assertEquals("Edited in Outlook", server.changed(h)!!.node.subject)
        ms.move(h.id!!, "F-ARCHIVE")
        assertNull(server.changed(h))
        ms.delete(h.id!!)
        assertNull(server.changed(h))
    }

    /** A draft made in Outlook, taken by draft [id] here, then edited in Outlook: the store id of the version taken. */
    private fun takenThenEdited(): String {
        ms.deliver(FakeMicrosoft.Msg("p1", "F-DRAFTS", "From the phone", Instant.parse("2026-12-01T00:00:00Z"), isRead = true, from = email, isDraft = true, to = listOf("tess@example.com" to null)))
        sync()
        val made = stored("p1").also { store.readForTest(it, acct) }.id
        save(1, subject = "From the phone, edited", adopt = made)
        uploader().round()
        assertEquals("p1", copy()!!.serverId)
        ms.edit("p1", "Edited in Outlook")
        sync()
        return made
    }

    @Test
    fun `Outlook's version, let go by the draft here and then opened from Written elsewhere, is taken by the draft that makes (#340)`() {
        takenThenEdited()
        save(2, subject = "Edited here")
        val up = uploader()
        up.round()
        assertEquals(listOf("Edited in Outlook"), listed())
        val second = "d0000000-0000-4000-8000-000000000002"
        val theirs = stored("p1").also { store.readForTest(it, acct) }
        store.saveDraftIfNewer(store.draft(id)!!.copy(id = second, rev = 1, subject = "Outlook's, edited here", adopt = theirs.id))
        up.round()
        assertEquals("p1", copy(second)!!.serverId)
        assertEquals("Outlook's, edited here", ms.messages.getValue("p1").subjectNow)
        assertEquals(setOf("Outlook's, edited here", "Edited here"), drafts().map { it.subjectNow }.toSet())
        assertEquals(emptyList(), listed())
    }

    @Test
    fun `words kept as a draft of their own from one that took Outlook's draft never take it either, once it was changed there (#340)`() {
        takenThenEdited()
        // The message went though its answer was lost, and was changed since: kept in place of the draft it was written in.
        val edited = "d0000000-0000-4000-8000-000000000003"
        store.keepEdited(store.draft(id)!!.copy(id = edited, rev = 1, subject = "Changed since", adopt = null), id)
        store.removeDraft(id, DraftTombstoneNode.SENT)
        val up = uploader()
        up.round()
        assertEquals(listOf("Edited in Outlook"), listed())
        store.readForTest(stored("p1"), acct)
        val kept = store.draft(edited)!!
        store.removeDraft(edited, DraftTombstoneNode.DISCARDED)
        up.round()
        store.saveDraftIfNewer(kept.copy(rev = 5, adopt = null))
        up.round()
        store.saveDraftIfNewer(kept.copy(rev = 6, adopt = null))
        up.round()
        assertEquals("Edited in Outlook", ms.messages.getValue("p1").subjectNow)
        assertEquals(listOf("Edited in Outlook"), listed())
    }

    @Test
    fun `a copy edited in Outlook is listed as Outlook's once the draft here is given files or goes from another account, and not as its account is signed out of (#340)`() {
        val ways = mapOf<String, () -> Unit>(
            "files" to { store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 20, attachments = listOf("f0000000-0000-4000-8000-000000000001"))) },
            "from" to { store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 20, account = "microsoft:other@example.org")) },
        )
        for ((way, change) in ways) {
            save(10)
            val up = uploader()
            up.round()
            val copy = copy()!!.serverId!!
            ms.edit(copy, "Edited in Outlook")
            sync()
            change()
            up.round()
            assertNotNull(store.draft(id), way)
            assertEquals(listOf("Edited in Outlook"), listed(), way)
            store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftCopy DETACH DELETE n")
            ms.delete(copy)
            sync()
        }
        save(10)
        val signsOut = object : org.liberationdata.mail.drafts.DraftServer by GraphDrafts(graph, store, acct) {
            override fun changed(h: org.liberationdata.mail.drafts.CopyHandle) = GraphDrafts(graph, store, acct).changed(h).also { store.removeAccount(acct) }
        }
        uploader().round()
        ms.edit(copy()!!.serverId!!, "Edited in Outlook")
        DraftUploader(acct, store, signsOut, log = { logged += it }, quietMillis = 0, maxWaitMillis = 0, checkEveryMillis = 0).round()
        assertEquals(emptyList(), store.held(acct))
    }

    /** A draft made in Outlook and stored here, its text read: its message. */
    private fun outlooks(id: String): org.liberationdata.mail.store.MessageNode {
        ms.deliver(FakeMicrosoft.Msg(id, "F-DRAFTS", "First words", Instant.parse("2026-12-01T00:00:00Z"), isRead = true, from = email, isDraft = true, to = listOf("tess@example.com" to null)))
        sync()
        return stored(id).also { store.readForTest(it, acct) }
    }
    private fun stored(id: String) = store.messages(store.heldAs(acct, listOf(id))).single()

    @Test
    fun `asked before a send, a draft edited in Outlook since it was opened isn't as opened, and its newer version is found once the sync has it (#347)`() {
        val first = outlooks("p1")
        val up = uploader()
        assertTrue(up.asOpened(id, first.id, first.messageId).same)
        ms.edit("p1", "Second words")
        assertEquals(DraftUploader.Opened(false, true, null), up.asOpened(id, first.id, first.messageId))
        sync()
        assertEquals(DraftUploader.Opened(false, true, stored("p1").id), up.asOpened(id, first.id, first.messageId))
        ms.delete("p1")
        assertEquals(DraftUploader.Opened(false), up.asOpened(id, first.id, first.messageId))
    }

    @Test
    fun `asked before a send, a draft made in Outlook, taken here and edited there since, is given as it is there now, and left there (#347)`() {
        val first = outlooks("p1")
        val up = uploader()
        save(1, adopt = first.id, open = true)
        up.round()
        assertEquals("p1", copy()!!.serverId)
        assertTrue(up.asOpened(id, first.id).same)
        ms.edit("p1", "Second words")
        // The sync passes it over as Mail's copy.
        sync()
        val now = up.asOpened(id, first.id)
        assertEquals(listOf("Second words"), listed())
        repeat(2) { assertEquals(DraftUploader.Opened(false, true, stored("p1").id), if (it == 0) now else up.asOpened(id, first.id)) }
        // Still open here: neither takes the other's place.
        up.round()
        assertNotNull(store.draft(id))
        store.removeDraft(id, DraftTombstoneNode.SENT)
        up.round()
        assertEquals("Second words", ms.messages.getValue("p1").subjectNow)
        assertEquals(listOf("Second words"), listed())
    }

    @Test
    fun `a draft edited again in Outlook is listed as it is now, its text read again (#343)`() {
        val first = outlooks("p1")
        sync()
        assertEquals(first.id, stored("p1").id)
        assertEquals(true, stored("p1").bodyFetched)
        ms.edit("p1", "Second words")
        sync()
        assertEquals(listOf("Second words"), listed())
        assertNull(stored("p1").bodyFetched)
        assertEquals(first.threadId, stored("p1").threadId)
        // Sent there: the message sent, not the draft before it.
        ms.edit("p1", "Last words")
        ms.messages.getValue("p1").isDraft = false
        ms.move("p1", "F-SENT")
        sync()
        assertEquals(emptyList(), listed())
        assertEquals("Last words", stored("p1").subject)
    }

    @Test
    fun `a draft edited in Outlook, then deleted there before the listing that gives the edit ends, goes (#343)`() {
        outlooks("p1")
        outlooks("p2")
        ms.edit("p1", "Second words")
        ms.edit("p2", "Second words too")
        ms.givenAgain += "p1"
        // Its new version stored from the first page; the next page says it is gone.
        GraphSync(GraphClient(token, base = ms.base, pageSize = 1), store, email, arrived = { ms.delete("p1") }).run()
        assertEquals(listOf("Second words too"), listed())
    }

    @Test
    fun `a draft edited in Outlook, then sent or put in the Trash there before the listing that gives the edit ends, has its last words (#355)`() {
        for ((n, folder) in listOf("F-SENT", "F-TRASH").withIndex()) {
            val (one, two) = "p$n" to "q$n"
            outlooks(one)
            outlooks(two)
            ms.edit(one, "Second words")
            ms.edit(two, "Second words too")
            ms.givenAgain += one
            // Its new version stored from the first page, its text read; the next page says it has left Drafts, after Sent was listed (the Trash is later).
            var left = false
            GraphSync(GraphClient(token, base = ms.base, pageSize = 1), store, email, arrived = {
                if (!left) {
                    left = true
                    assertEquals("Second words", stored(one).subject)
                    store.readForTest(stored(one), acct)
                    ms.edit(one, "Last words")
                    ms.messages.getValue(one).isDraft = folder != "F-SENT"
                    ms.move(one, folder)
                }
            }).run()
            assertTrue(left)
            assertEquals("Last words", stored(one).subject, folder)
            assertNull(stored(one).bodyFetched, folder)
            assertEquals(listOf("Second words too"), listed())
            ms.givenAgain.clear()
            sync()
            assertEquals("Last words", stored(one).subject, folder)
            ms.delete(two)
            sync()
        }
    }

    @Test
    fun `a draft edited and put in the Trash in Outlook between two rounds has its last words there, and those it is given as it is put back (#355)`() {
        outlooks("p1")
        ms.edit("p1", "Second words")
        ms.move("p1", "F-TRASH")
        sync()
        assertEquals(emptyList(), listed())
        assertEquals(listOf("Second words"), store.threads(acct, Place.TRASH, 10, null).map { it.subject })
        assertNull(stored("p1").bodyFetched)
        store.readForTest(stored("p1"), acct)
        // Put back and edited once Drafts has been listed, as Archive is: the Trash's listing says it left.
        ms.deliver(FakeMicrosoft.Msg("a1", "F-ARCHIVE", "Archived", Instant.parse("2026-12-02T00:00:00Z")))
        var back = false
        GraphSync(graph, store, email, arrived = {
            if (!back) {
                back = true
                ms.move("p1", "F-DRAFTS")
                ms.edit("p1", "Last words")
            }
        }).run()
        assertTrue(back)
        assertEquals(listOf("Last words"), listed())
        assertNull(stored("p1").bodyFetched)
        assertEquals(GraphSync.draftId(acct, json.valueToTree(ms.fields(ms.messages.getValue("p1")))), stored("p1").id)
        val whole = stored("p1").id
        sync()
        assertEquals(whole, stored("p1").id)
        assertEquals(emptyList(), store.threads(acct, Place.TRASH, 10, null).map { it.subject })
    }

    @Test
    fun `a draft edited in Outlook, then put in the Trash from Mail, has its last words there, read once, and Undo puts it back (#358)`() {
        outlooks("p1")
        ms.edit("p1", "Second words")
        val changes = GraphChanges(graph, store, acct)
        val did = mutableListOf<org.liberationdata.mail.gmail.Did>()
        changes.apply(stored("p1").threadId, org.liberationdata.mail.gmail.ThreadChange(mailbox = "trash"), null) { did += it }
        sync()
        assertEquals("F-TRASH", ms.messages.getValue("p1").folder)
        assertEquals(listOf("Second words"), store.threads(acct, Place.TRASH, 10, null).map { it.subject })
        assertNull(stored("p1").bodyFetched)
        // Its text read, a later round that gives it again leaves it.
        store.readForTest(stored("p1"), acct)
        ms.flag("p1")
        sync()
        assertEquals(true, stored("p1").bodyFetched)
        assertTrue("STARRED" in stored("p1").labelIds.orEmpty())
        changes.undo(did)
        assertEquals(listOf("Second words"), listed())
        sync()
        assertEquals(listOf("Second words"), listed())
        assertEquals("F-DRAFTS", ms.messages.getValue("p1").folder)
        assertEquals(emptyList(), store.threads(acct, Place.TRASH, 10, null).map { it.subject })
    }

    @Test
    fun `a draft put in the Trash from Mail before Mail was started again, or while Drafts lags behind it, has its last words there (#358)`() {
        // Started again, Mail no longer knows it changed it lately.
        outlooks("p1")
        ms.edit("p1", "Second words")
        GraphChanges(graph, store, acct).apply(stored("p1").threadId, org.liberationdata.mail.gmail.ThreadChange(mailbox = "trash"), null)
        GraphSync(GraphClient(token, base = ms.base), store, email).run()
        assertEquals(listOf("Second words"), store.threads(acct, Place.TRASH, 10, null).map { it.subject })
        assertNull(stored("p1").bodyFetched)
        ms.delete("p1")
        sync()
        // Drafts listed from the start gives it again after it was put in the Trash: asked for by itself, it is there.
        outlooks("p2")
        outlooks("p3")
        ms.expireDeltas()
        ms.lagging += "p2"
        val client = GraphClient(token, base = ms.base, pageSize = 1)
        ms.onLaterPage = {
            ms.onLaterPage = {}
            ms.edit("p2", "Second words")
            GraphChanges(client, store, acct).apply(stored("p2").threadId, org.liberationdata.mail.gmail.ThreadChange(mailbox = "trash"), null)
        }
        // Stopped once Drafts is listed, before the Trash is.
        assertFailsWith<org.liberationdata.mail.sync.SyncStoppedException> {
            GraphSync(client, store, email, stop = { "F-ARCHIVE" in ms.requests.last() }).run()
        }
        assertEquals(listOf("Second words"), store.threads(acct, Place.TRASH, 10, null).map { it.subject })
        assertEquals(Ids.message(acct, "p2"), stored("p2").id)
        assertEquals(listOf("First words"), listed())
    }

    @Test
    fun `a draft in the Trash stored anew while its Undo is under way is put back by the sync that Undo asks for (#358)`() {
        outlooks("p1")
        var asked = 0
        val changes = GraphChanges(graph, store, acct, syncSoon = { asked++ })
        val did = mutableListOf<org.liberationdata.mail.gmail.Did>()
        changes.apply(stored("p1").threadId, org.liberationdata.mail.gmail.ThreadChange(flagged = true, mailbox = "trash"), null) { did += it }
        // For the flag, on a draft in Drafts then (#372).
        assertEquals(1, asked)
        // A round between the Undo's two steps, the flag and the move: it finds the draft in the Trash still.
        ms.afterWrite = { method, _ ->
            if (method == "PATCH") {
                ms.afterWrite = { _, _ -> }
                sync()
            }
        }
        changes.undo(did)
        assertEquals("F-DRAFTS", ms.messages.getValue("p1").folder)
        // Neither step could be stored on the version it began with.
        assertEquals(1 + 2, asked)
        sync()
        assertEquals(listOf("First words"), listed())
        assertEquals(emptyList(), store.threads(acct, Place.TRASH, 10, null).map { it.subject })
        assertTrue("STARRED" !in stored("p1").labelIds.orEmpty())
    }

    @Test
    fun `a draft put in the Trash and taken back while a sync asks for it is in Drafts, not in the Trash again (#369)`() {
        outlooks("p1")
        val changes = GraphChanges(graph, store, acct)
        val did = mutableListOf<org.liberationdata.mail.gmail.Did>()
        changes.apply(stored("p1").threadId, org.liberationdata.mail.gmail.ThreadChange(mailbox = "trash"), null) { did += it }
        // The Trash lists it, and it is asked for by itself, as Mail changed it lately: read as in the Trash still, then taken back whole.
        var back = false
        ms.afterRead = {
            if (!back) {
                back = true
                changes.undo(did)
            }
        }
        sync()
        assertTrue(back)
        assertEquals("F-DRAFTS", ms.messages.getValue("p1").folder)
        assertEquals(emptyList(), store.threads(acct, Place.TRASH, 10, null).map { it.subject })
        assertEquals(listOf("First words"), listed())
        sync()
        assertEquals(listOf("First words"), listed())
    }

    @Test
    fun `a draft put in the Trash while another of its page is asked for is not in Drafts again (#369)`() {
        outlooks("p1")
        outlooks("p2")
        val changes = GraphChanges(graph, store, acct)
        fun change(id: String, change: org.liberationdata.mail.gmail.ThreadChange) = changes.apply(stored(id).threadId, change, null)
        // Mail flagged p1, which is another version since, so it is asked for by itself; p2 was edited in Outlook.
        change("p1", org.liberationdata.mail.gmail.ThreadChange(flagged = true))
        ms.edit("p2", "Second words")
        var asked = false
        ms.afterRead = {
            if (it == "p1" && !asked) {
                asked = true
                change("p2", org.liberationdata.mail.gmail.ThreadChange(mailbox = "trash"))
            }
        }
        // Stopped once Drafts is done: the Trash, listed later in the round, would put it right.
        assertFailsWith<org.liberationdata.mail.sync.SyncStoppedException> { GraphSync(graph, store, email, stop = { "F-ARCHIVE" in ms.requests.last() }).run() }
        assertTrue(asked)
        assertEquals(listOf("First words"), listed())
        assertEquals(listOf("Second words"), store.threads(acct, Place.TRASH, 10, null).map { it.subject })
    }

    @Test
    fun `a draft flagged in Outlook, put in the Trash while another of its page is asked for, is not in Drafts again (#369)`() {
        outlooks("p1")
        outlooks("p2")
        val changes = GraphChanges(graph, store, acct)
        fun change(id: String, change: org.liberationdata.mail.gmail.ThreadChange) = changes.apply(stored(id).threadId, change, null)
        // p1 is asked for by itself, as above; p2 is the same version still, so only its labels are to be set.
        change("p1", org.liberationdata.mail.gmail.ThreadChange(flagged = true))
        ms.flag("p2")
        var asked = false
        var meanwhile: Set<String>? = null
        ms.afterRead = {
            // Asked for again: what was read before isn't stored even until then.
            if (it == "p2") meanwhile = stored("p2").labelIds.orEmpty().toSet()
            if (it == "p1" && !asked) {
                asked = true
                change("p2", org.liberationdata.mail.gmail.ThreadChange(mailbox = "trash"))
            }
        }
        // Stopped once Drafts is done: the Trash, listed later in the round, would put it right.
        assertFailsWith<org.liberationdata.mail.sync.SyncStoppedException> { GraphSync(graph, store, email, stop = { "F-ARCHIVE" in ms.requests.last() }).run() }
        assertTrue(asked)
        assertEquals(setOf("TRASH", "STARRED"), meanwhile)
        assertEquals(setOf("TRASH", "STARRED"), stored("p2").labelIds.orEmpty().toSet())
    }

    @Test
    fun `a draft put back from the Trash, by Undo or by Archive, asks for a sync, so one opened from it takes it (#358)`() {
        for ((n, undone) in listOf(true, false).withIndex()) {
            val draft = "p$n"
            outlooks(draft)
            var asked = 0
            val changes = GraphChanges(graph, store, acct, syncSoon = { asked++ })
            val did = mutableListOf<org.liberationdata.mail.gmail.Did>()
            changes.apply(stored(draft).threadId, org.liberationdata.mail.gmail.ThreadChange(mailbox = "trash"), null) { did += it }
            // In the Trash it goes by Outlook's id alone: no version a draft here could be opened from.
            sync()
            assertEquals(0, asked)
            if (undone) changes.undo(did) else changes.apply(stored(draft).threadId, org.liberationdata.mail.gmail.ThreadChange(mailbox = "archive"), null)
            assertEquals(1, asked)
            sync()
            store.readForTest(stored(draft), acct)
            assertTrue(uploader().asOpened(id, stored(draft).id).same)
            save(n + 1L, subject = "Edited here", adopt = stored(draft).id)
            uploader().round()
            assertEquals(draft, copy()!!.serverId)
            assertEquals("Edited here", drafts().single().subjectNow)
            store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftCopy DETACH DELETE n")
            ms.delete(draft)
            sync()
        }
    }

    @Test
    fun `a draft flagged or unflagged from Mail, or that undone, asks for a sync, so one opened from it takes it (#372)`() {
        outlooks("p1")
        var asked = 0
        val changes = GraphChanges(graph, store, acct, syncSoon = { asked++ })
        val did = mutableListOf<org.liberationdata.mail.gmail.Did>()
        fun flag(flagged: Boolean) = changes.apply(stored("p1").threadId, org.liberationdata.mail.gmail.ThreadChange(flagged = flagged), null) { did += it }
        for ((n, change) in listOf<() -> Unit>({ flag(true) }, { flag(false) }, { changes.undo(listOf(did.last())) }).withIndex()) {
            change()
            assertEquals(n + 1, asked)
            sync()
            store.readForTest(stored("p1"), acct)
            assertTrue(uploader().asOpened(id, stored("p1").id).same)
        }
        assertTrue("STARRED" in stored("p1").labelIds.orEmpty())
    }

    private fun flag(flagged: Boolean) =
        GraphChanges(graph, store, acct).apply(stored("p1").threadId, org.liberationdata.mail.gmail.ThreadChange(flagged = flagged), null)

    @Test
    fun `a draft open in Compose and flagged, then unflagged, from Mail is as it was opened, before the sync and after (#379)`() {
        val opened = outlooks("p1")
        val up = uploader()
        fun same() = up.asOpened(id, opened.id, opened.messageId).same
        flag(true)
        assertTrue(same())
        // Twice before any sync has brought the first.
        flag(false)
        assertTrue(same())
        sync()
        assertNotEquals(opened.id, stored("p1").id)
        assertTrue(same())
        flag(true)
        sync()
        assertTrue(same())
        // The Bcc a window asks for by the version it was opened from.
        assertEquals(stored("p1").id, store.draftOpened(opened.id)!!.id)
        // Edited in Outlook then: said, and found.
        ms.edit("p1", "Second words")
        assertFalse(same())
        sync()
        assertEquals(DraftUploader.Opened(false, changed = true, latest = stored("p1").id), up.asOpened(id, opened.id, opened.messageId))
        // Flagged after that: as it was for a window opened from the edited one, not for the first.
        val edited = stored("p1")
        flag(false)
        sync()
        assertTrue(up.asOpened(id, edited.id, edited.messageId).same)
        assertFalse(same())
    }

    @Test
    fun `a draft flagged from Mail, then edited in Outlook before the sync knew, has no newer version here to open (#379)`() {
        val opened = outlooks("p1")
        flag(true)
        sync()
        ms.edit("p1", "Second words")
        // The one stored is the one Mail made: the same words the window has.
        assertEquals(DraftUploader.Opened(false, changed = true, latest = null), uploader().asOpened(id, opened.id, opened.messageId))
    }

    @Test
    fun `a flag undone, and one whose first answer was lost, are no change to a draft open in Compose (#379)`() {
        val opened = outlooks("p1")
        fun same() = uploader().asOpened(id, opened.id, opened.messageId).same
        val changes = GraphChanges(graph, store, acct)
        val did = mutableListOf<org.liberationdata.mail.gmail.Did>()
        changes.apply(stored("p1").threadId, org.liberationdata.mail.gmail.ThreadChange(flagged = true), null) { did += it }
        sync()
        changes.undo(did)
        sync()
        assertFalse(ms.messages.getValue("p1").flagged)
        assertTrue(same())
        ms.fail = FakeMicrosoft.Fail.DROP
        ms.failWrites.set(1)
        flag(true)
        sync()
        assertTrue(same())
    }

    @Test
    fun `a draft flagged from Mail whose new version the sync stores as it is taken over is listed once (#379)`() {
        val opened = outlooks("p1")
        flag(true)
        save(1, subject = "Edited here", adopt = opened.id, open = true)
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, modifiedAt = System.currentTimeMillis()))
        var synced = false
        ms.afterRead = {
            if (!synced) {
                synced = true
                sync()
            }
        }
        // Being written still: taken over at once, copied in a while.
        DraftUploader(acct, store, GraphDrafts(graph, store, acct), nameFor = { null }, log = { logged += it }, quietMillis = 600_000, maxWaitMillis = 600_000).round()
        assertTrue(synced)
        assertEquals("p1", copy()!!.serverId)
        assertEquals(listOf("First words"), drafts().map { it.subjectNow })
        assertEquals(emptyList(), listed())
    }

    @Test
    fun `a draft whose new version the sync stores as the uploader waits to take it over is taken once its text is read (#379)`() {
        val opened = outlooks("p1")
        flag(true)
        save(1, subject = "Edited here", adopt = opened.id)
        val up = uploader()
        val round = Thread { up.round() }
        var synced = false
        ms.afterRead = {
            // Send's question holds the drafts' lock: the round has found the older version, whole, and waits.
            if (!synced) {
                synced = true
                round.start()
                val until = System.nanoTime() + 10_000_000_000
                while (round.stackTrace.none { it.className.endsWith("ReentrantLock") } || round.stackTrace.none { it.methodName == "adopt" }) {
                    check(System.nanoTime() < until) { "the round never waited" }
                    Thread.sleep(5)
                }
                sync()
            }
        }
        up.asOpened(id, opened.id, opened.messageId)
        round.join(10_000)
        assertTrue(synced)
        assertNull(copy())
        assertEquals(listOf("First words"), drafts().map { it.subjectNow })
        store.readForTest(stored("p1"), acct)
        up.round()
        assertEquals("p1", copy()!!.serverId)
        assertEquals(listOf("Edited here"), drafts().map { it.subjectNow })
    }

    @Test
    fun `a draft flagged from Mail before its Bcc was read isn't taken over, nor copied, until it has been (#379)`() {
        val opened = outlooks("p1")
        flag(true)
        sync()
        store.readForTest(stored("p1"), acct)
        val up = uploader()
        store.saveDraftIfNewer(save(1, subject = "Edited here", adopt = opened.id).copy(rev = 2, bccFrom = opened.id))
        up.round()
        assertNull(copy())
        assertEquals(listOf("First words"), drafts().map { it.subjectNow })
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 3, bccFrom = ""))
        up.round()
        assertEquals("p1", copy()!!.serverId)
        assertEquals(listOf("Edited here"), drafts().map { it.subjectNow })
    }

    @Test
    fun `a draft edited in Outlook, then flagged from Mail before the sync knew, isn't as it was opened (#379)`() {
        val opened = outlooks("p1")
        ms.edit("p1", "Second words")
        flag(true)
        val up = uploader()
        assertFalse(up.asOpened(id, opened.id, opened.messageId).same)
        sync()
        assertFalse(up.asOpened(id, opened.id, opened.messageId).same)
        // Nor taken over: both are kept.
        save(1, subject = "Edited here", adopt = opened.id)
        up.round()
        assertEquals(setOf("Second words", "Edited here"), drafts().map { it.subjectNow }.toSet())
    }

    @Test
    fun `a draft flagged from Mail while it is written in here is taken over, not made a second draft (#379)`() {
        for (synced in listOf(false, true)) {
            val opened = outlooks("p1")
            flag(true)
            if (synced) sync()
            save(1, subject = "Edited here", adopt = opened.id)
            val up = uploader()
            up.round()
            if (synced) {
                // Its text not read yet as the version it is now: neither taken nor copied.
                assertNull(copy())
                assertEquals(listOf("First words"), drafts().map { it.subjectNow })
                store.readForTest(stored("p1"), acct)
                up.round()
            }
            assertEquals("p1", copy()!!.serverId, "synced: $synced")
            assertEquals(listOf("Edited here"), drafts().map { it.subjectNow })
            sync()
            assertEquals(emptyList(), listed())
            store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftCopy DETACH DELETE n")
            ms.delete("p1")
            sync()
        }
    }

    @Test
    fun `a draft flagged from Mail, then written in here to go from another account, is copied there without waiting for its text (#379)`() {
        val opened = outlooks("p1")
        flag(true)
        sync()
        val other = Ids.account("other@example.com", "microsoft")
        store.saveAccount(AccountNode(id = other, provider = "microsoft", email = "other@example.com"))
        save(1, subject = "Edited here", adopt = opened.id)
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, account = other))
        DraftUploader(other, store, GraphDrafts(graph, store, other), nameFor = { null }, log = { logged += it }, quietMillis = 0, maxWaitMillis = 0).round()
        assertNotNull(store.draftCopy(id, other)?.serverId)
        assertEquals(setOf("First words", "Edited here"), drafts().map { it.subjectNow }.toSet())
    }

    @Test
    fun `what Mail made of a draft's versions goes with its account (#379)`() {
        val opened = outlooks("p1")
        flag(true)
        assertNotEquals(opened.id, store.draftNow(opened.id))
        store.removeAccount(acct)
        assertEquals(opened.id, store.draftNow(opened.id))
    }

    @Test
    fun `a draft flagged as its account is signed out of leaves nothing noted of it (#379)`() {
        val opened = outlooks("p1")
        var out = false
        // Between Mail's question and the flag's answer.
        ms.afterRead = {
            if (!out) {
                out = true
                store.removeAccount(acct)
            }
        }
        flag(true)
        assertTrue(out)
        assertTrue(ms.messages.getValue("p1").flagged)
        assertEquals(opened.id, store.draftNow(opened.id))
    }

    @Test
    fun `a draft flagged from Mail is as it was opened, asked while the drafts are busy too (#379)`() {
        val opened = outlooks("p1")
        flag(true)
        sync()
        val up = DraftUploader(acct, store, GraphDrafts(graph, store, acct), nameFor = { null }, log = { logged += it }, lookWaitMillis = 50)
        var busy: Result<DraftUploader.Opened>? = null
        var asked = false
        ms.afterRead = {
            // The first question holds the drafts' lock until this is answered.
            if (!asked) {
                asked = true
                busy = runCatching { up.asOpened(id, opened.id, opened.messageId) }
            }
        }
        up.asOpened(id, opened.id, opened.messageId)
        assertEquals(DraftUploader.Opened.SAME, busy!!.getOrThrow())
    }

    @Test
    fun `flagged, mail that is no draft asks for no sync (#372)`() {
        ms.deliver(FakeMicrosoft.Msg("m1", "F-INBOX", "Lunch", Instant.parse("2026-12-01T00:00:00Z")))
        sync()
        var asked = 0
        val before = ms.requests.size
        GraphChanges(graph, store, acct, syncSoon = { asked++ }).apply(stored("m1").threadId, org.liberationdata.mail.gmail.ThreadChange(flagged = true), null)
        assertTrue(ms.messages.getValue("m1").flagged)
        assertEquals(0, asked)
        // Nor for the version it is, first (#379).
        assertEquals(1, ms.requests.size - before)
    }

    @Test
    fun `a copy let go to Outlook during a listing, then deleted there before its page, goes (#340)`() {
        outlooks("p1")
        save(1)
        uploader().round()
        val copy = copy()!!.serverId!!
        sync()
        ms.edit("p1", "Second words")
        ms.edit(copy, "Edited in Outlook")
        // The first page read, the uploader stores the copy as Outlook's; the next page says it is gone.
        GraphSync(GraphClient(token, base = ms.base, pageSize = 1), store, email, arrived = {
            uploader().round()
            assertEquals(setOf("Second words", "Edited in Outlook"), listed().toSet())
            ms.delete(copy)
        }).run()
        assertEquals(listOf("Second words"), listed())
        sync()
        assertEquals(listOf("Second words"), listed())
    }

    @Test
    fun `a draft opened here and edited again in Outlook keeps Outlook's words, whether the sync has brought them or not (#343)`() {
        for (synced in listOf(true, false)) {
            val opened = outlooks("p-$synced")
            ms.edit("p-$synced", "Second words")
            if (synced) {
                sync()
                store.readForTest(stored("p-$synced"), acct)
            }
            save(if (synced) 1 else 3, subject = "Edited here", adopt = opened.id)
            uploader().round()
            assertEquals("Second words", ms.messages.getValue("p-$synced").subjectNow)
            assertEquals(1, drafts().count { it.subjectNow == "Edited here" })
            sync()
            assertEquals(listOf("Second words"), listed())
            store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftCopy DETACH DELETE n")
            drafts().forEach { ms.delete(it.id) }
            sync()
        }
    }

    @Test
    fun `a draft flagged here is still taken by one opened from it (#343)`() {
        outlooks("p1")
        GraphChanges(graph, store, acct).apply(stored("p1").threadId, org.liberationdata.mail.gmail.ThreadChange(flagged = true), null)
        sync()
        assertTrue("STARRED" in stored("p1").labelIds.orEmpty())
        store.readForTest(stored("p1"), acct)
        save(1, subject = "Edited here", adopt = stored("p1").id)
        uploader().round()
        assertEquals("p1", copy()!!.serverId)
    }

    @Test
    fun `drafts stored before each version had its own id are listed again for it, once (#343)`() {
        outlooks("p1")
        store.execForTest("MATCH (m:Message {providerId: 'p1'}) SET m.id = '${Ids.message(acct, "p1")}'")
        val before = ms.requests.size
        sync()
        assertNotEquals(Ids.message(acct, "p1"), stored("p1").id)
        assertEquals(listOf("First words"), listed())
        val again = ms.requests.size - before
        val then = ms.requests.size
        sync()
        assertTrue(ms.requests.size - then <= again)
        assertEquals(listOf("First words"), listed())
    }

    @Test
    fun `a draft that comes by a delta link from before versions were asked for gets its version's id, and follows Outlook's edits (#343)`() {
        // Drafts was empty as Mail was updated, so nothing stored asks for another listing.
        ms.forgetChangeKeys()
        outlooks("p1")
        assertEquals(Ids.message(acct, "p1"), stored("p1").id)
        ms.edit("p1", "Second words")
        sync()
        assertEquals(listOf("Second words"), listed())
        val second = stored("p1").id
        assertNotEquals(Ids.message(acct, "p1"), second)
        ms.edit("p1", "Third words")
        sync()
        assertEquals(listOf("Third words"), listed())
        assertNotEquals(second, stored("p1").id)
    }

    @Test
    fun `drafts Graph gives no version of are listed again once a run, not at every round (#343)`() {
        ms.deliver(FakeMicrosoft.Msg("p1", "F-DRAFTS", "First words", Instant.parse("2026-12-01T00:00:00Z"), isRead = true, from = email, isDraft = true, changeKey = ""))
        sync()
        ms.listedAfresh.clear()
        val run = GraphSync(graph, store, email)
        repeat(3) { run.run() }
        assertEquals(listOf("F-DRAFTS"), ms.listedAfresh.toList())
        assertEquals(listOf("First words"), listed())
    }

    @Test
    fun `a draft moved to the Trash and back, in Outlook or from Mail, is one message all along, and its last version (#343)`() {
        val thread = outlooks("p1").threadId
        val changes = GraphChanges(graph, store, acct)
        fun trashed() = store.threads(acct, Place.TRASH, 10, null).map { it.subject }
        val inOutlook = { to: String -> ms.move("p1", to) }
        val inMail = { to: String -> changes.apply(thread, org.liberationdata.mail.gmail.ThreadChange(mailbox = if (to == "F-TRASH") "trash" else "archive"), null) }
        var n = 0
        for (out in listOf(inOutlook, inMail)) for (back in listOf(inOutlook, inMail)) {
            out("F-TRASH")
            sync()
            assertEquals(emptyList(), listed())
            assertEquals(1, trashed().size)
            stored("p1")
            back("F-DRAFTS")
            assertEquals("F-DRAFTS", ms.messages.getValue("p1").folder)
            ms.edit("p1", "Words ${++n}")
            sync()
            assertEquals(listOf("Words $n"), listed())
            assertEquals(emptyList(), trashed())
            assertEquals(GraphSync.draftId(acct, json.valueToTree(ms.fields(ms.messages.getValue("p1")))), stored("p1").id)
        }
    }

    @Test
    fun `the text of a version replaced while it was fetched isn't kept for the next, which is fetched itself (#343)`() {
        ms.deliver(FakeMicrosoft.Msg("p1", "F-DRAFTS", "First words", Instant.parse("2026-12-01T00:00:00Z"), isRead = true, from = email, isDraft = true))
        sync()
        val first = stored("p1").id
        val source = GraphContent(graph)
        var editing = true
        val slow = object : org.liberationdata.mail.sync.ContentSource by source {
            override fun fetch(m: org.liberationdata.mail.store.MessageNode, urgent: () -> Boolean) = source.fetch(m, urgent).also {
                if (editing) {
                    editing = false
                    ms.edit("p1", "Second words")
                    sync()
                }
            }
        }
        org.liberationdata.mail.sync.ContentFetcher(slow, store, org.liberationdata.mail.store.ContentFiles(dir), null, log = { logged += it }).use { content ->
            content.bodiesNow(listOf(first))
            assertNull(stored("p1").bodyFetched)
            assertEquals(emptyMap(), store.bodies(listOf(first, stored("p1").id)))
            content.bodiesNow(listOf(stored("p1").id))
            assertEquals(true, stored("p1").bodyFetched)
        }
    }

    @Test
    fun `a copy the sync stored as it was being made, Outlook giving it another Message-ID, isn't listed beside the draft here (#343)`() {
        save(1)
        ms.afterWrite = { method, path ->
            if (method == "POST" && path.endsWith("/drafts/messages")) {
                ms.afterWrite = { _, _ -> }
                val made = drafts().single()
                ms.messages[made.id] = made.copy(internetMessageId = "<another@outlook.example>")
                sync()
                assertEquals(listOf("Plans"), listed())
            }
        }
        uploader().round()
        assertNotNull(copy()!!.serverId)
        assertEquals(emptyList(), listed())
    }

    @Test
    fun `an unchanged draft with a recipient half typed stays, with a copy of its own, as its copy is edited in Outlook (#341)`() {
        save(1)
        val up = uploader()
        up.round()
        val first = copy()!!.serverId!!
        ms.edit(first, "Edited in Outlook")
        sync()
        up.round()
        up.round()
        assertEquals("Tess <tess@example.com>, half-typed", store.draft(id)!!.to)
        assertNotEquals(first, copy()!!.serverId)
        assertEquals(setOf("Plans", "Edited in Outlook"), drafts().map { it.subjectNow }.toSet())
        assertEquals(listOf("Edited in Outlook"), listed())
        sync()
        assertEquals(listOf("Edited in Outlook"), listed())
    }

    @Test
    fun `a draft stays until what its copy is now has been read (#340)`() {
        save(1, to = "tess@example.com")
        val up = uploader()
        up.round()
        ms.edit(copy()!!.serverId!!, "Edited in Outlook")
        sync()
        // Known to be changed, but Graph won't say what it is now.
        ms.refuseWhole = true
        up.round()
        assertNotNull(store.draft(id))
        assertNotNull(copy())
        assertEquals(emptyList(), listed())
        // The next time it does.
        ms.refuseWhole = false
        uploader().round()
        assertNull(store.draft(id))
        assertEquals(listOf("Edited in Outlook"), listed())
    }

    @Test
    fun `a copy sent from Outlook (gone, its Message-ID in Sent Items) takes the unchanged draft from here`() {
        save(1)
        val up = uploader()
        up.round()
        val theirs = drafts().single()
        // Sent there: the draft leaves Drafts, and its message (under a new id) is in Sent Items with its Message-ID.
        ms.messages.remove(theirs.id)
        ms.deliver(FakeMicrosoft.Msg("s-out", "F-SENT", "Plans", Instant.now(), isRead = true, from = email, internetMessageId = theirs.internetMessageId))
        up.round()
        assertNull(store.draft(id))
        assertNull(copy())
    }

    @Test
    fun `a reply's copy carries In-Reply-To and References as Outlook keeps them`() {
        ms.deliver(FakeMicrosoft.Msg("m1", "F-INBOX", "Lunch", Instant.parse("2026-12-01T00:00:00Z")))
        sync()
        save(1, inReplyTo = Ids.message(acct, "m1"))
        uploader().round()
        val copy = drafts().single()
        assertEquals("<m1@example.com>", copy.extended["String 0x1042"])
        assertEquals("<m1@example.com>", copy.extended["String 0x1039"])
    }

    @Test
    fun `a draft made in Outlook is listed, and editing it here adopts it in place`() {
        ms.deliver(FakeMicrosoft.Msg("p1", "F-DRAFTS", "From the phone", Instant.parse("2026-12-01T00:00:00Z"), isRead = true, from = email, isDraft = true, to = listOf("tess@example.com" to null)))
        sync()
        val listed = store.threads(acct, Place.DRAFTS, 10, null)
        assertEquals(listOf("From the phone"), listed.map { it.subject })
        val phone = store.messagesOf(listOf(listed.single().id)).single().also { store.readForTest(it, acct) }
        save(1, subject = "From the phone, edited", open = true, adopt = phone.id)
        uploader().round(all = true)
        val adopted = copy()!!
        assertEquals("p1", adopted.serverId)
        assertEquals("<p1@example.com>", adopted.messageId)
        // Listed once, as this computer's draft; on the server, its new version in place of the old.
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
        save(2, subject = "From the phone, edited again", open = true, adopt = phone.id)
        uploader().round()
        assertEquals(listOf("From the phone, edited again"), drafts().map { it.subjectNow })
        assertNotNull(ms.messages["p1"])
    }

    @Test
    fun `a draft made in Outlook with a Bcc is read as the page asks, adopted by one still holding it, not by one that dropped it (#254)`() {
        val made = { id: String, subject: String -> FakeMicrosoft.Msg(id, "F-DRAFTS", subject, Instant.parse("2026-12-01T00:00:00Z"), isRead = true, from = email, isDraft = true, to = listOf("tess@example.com" to null), bcc = listOf("boss@example.com" to "The Boss")) }
        ms.deliver(made("p1", "Kept Bcc"))
        ms.deliver(made("p2", "Dropped Bcc"))
        sync()
        val listed = store.threads(acct, Place.DRAFTS, 10, null)
        val phone = listed.associate { t -> t.subject to store.messagesOf(listOf(t.id)).single().also { store.readForTest(it, acct) } }
        assertEquals(listOf(Address("boss@example.com", "The Boss")), uploader().bccOf(phone.getValue("Kept Bcc")))
        // The save here holds boss@example.com in Bcc.
        save(1, subject = "Kept Bcc, edited", open = true, adopt = phone.getValue("Kept Bcc").id)
        uploader().round(all = true)
        assertEquals("p1", copy()!!.serverId)
        assertEquals(listOf("boss@example.com"), ms.messages.getValue("p1").bcc.map { it.first })
        store.saveDraftIfNewer(
            DraftNode(id = "d0000000-0000-4000-8000-000000000077", rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.com", bcc = "", subject = "Dropped Bcc, edited", html = "<p>x</p>", open = true, modifiedAt = 0, adopt = phone.getValue("Dropped Bcc").id),
        )
        uploader().round(all = true)
        assertNotEquals("p2", copy("d0000000-0000-4000-8000-000000000077")!!.serverId)
        assertEquals(listOf("boss@example.com"), ms.messages.getValue("p2").bcc.map { it.first })
        assertEquals(listOf("Dropped Bcc"), store.threads(acct, Place.DRAFTS, 10, null).map { it.subject })
    }
}
