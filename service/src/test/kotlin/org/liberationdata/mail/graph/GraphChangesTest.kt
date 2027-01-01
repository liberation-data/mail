package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.Did
import org.liberationdata.mail.gmail.Steps
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.TokenStore
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import java.time.Instant
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Actions on a Microsoft account (#217) and their Undo, against a made-up Graph: nothing here reaches Microsoft. */
class GraphChangesTest {
    private val ms = FakeMicrosoft()
    private val dir = Files.createTempDirectory("graph-changes-test")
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
    private var syncs = 0
    private val changes = GraphChanges(graph, store, acct, log = { logged += it }, syncSoon = { syncs++ })

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        ms.close()
        store.close()
        dir.deleteRecursively()
    }

    private fun sync() = GraphSync(graph, store, email, log = { logged += it }, forget = org.liberationdata.mail.sync.ForgetsBeside(store)).run()

    private fun msg(id: String, folder: String = "F-INBOX", minute: Long = id.filter(Char::isDigit).toLong(), read: Boolean = false, conversation: String = "c-1", from: String = "tess@example.com") =
        FakeMicrosoft.Msg(id, folder, "Subject $id", Instant.parse("2026-12-01T00:00:00Z").plusSeconds(minute * 60), isRead = read, conversation = conversation, from = from)

    private fun labels(id: String): Set<String> = store.held(acct).first { it.providerId == id }.labelIds
    private fun thread(id: String = "m1") = store.messages(store.heldAs(acct, listOf(id))).single().threadId
    private fun apply(change: ThreadChange, t: String = thread(), within: Long = 20_000) = changes.apply(t, change, System.nanoTime() + within * 1_000_000)
    private fun listings() = ms.requests.count { it == "GET /me/messages" }
    private fun patched() = ms.requests.filter { it.startsWith("PATCH ") }.map { it.substringAfterLast('/') }
    private fun moves() = ms.requests.count { it.endsWith("/move") }

    /** A conversation of two unread messages in the Inbox, synced. */
    private fun two() {
        ms.deliver(msg("m1"))
        ms.deliver(msg("m2"))
        sync()
    }

    @Test
    fun `read marks every message read, and its Undo marks the latest unread, as Gmail does`() {
        two()
        apply(ThreadChange(unread = false))
        assertTrue(ms.messages.values.all { it.isRead })
        assertEquals(setOf(Gmail.INBOX), labels("m1"))
        assertEquals(setOf(Gmail.INBOX), labels("m2"))
        apply(ThreadChange(unread = true))
        assertTrue(ms.messages.getValue("m1").isRead)
        assertFalse(ms.messages.getValue("m2").isRead)
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m2"))
        // PATCHes, each with immutable ids asked for (the fake turns away any that doesn't).
        assertEquals(3, ms.requests.count { it.startsWith("PATCH /me/messages/") })
        // The next sync agrees.
        sync()
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m2"))
        assertEquals(setOf(Gmail.INBOX), labels("m1"))
    }

    @Test
    fun `flag flags the latest, and its Undo unflags every one`() {
        two()
        apply(ThreadChange(flagged = true))
        assertTrue(ms.messages.getValue("m2").flagged)
        assertFalse(ms.messages.getValue("m1").flagged)
        assertTrue(Gmail.STARRED in labels("m2"))
        apply(ThreadChange(flagged = false))
        assertTrue(ms.messages.values.none { it.flagged })
        assertFalse(Gmail.STARRED in labels("m2"))
    }

    @Test
    fun `archive moves to Archive under the same id, the conversation stays, and its Undo moves it back`() {
        two()
        val before = store.messages(listOf(Ids.message(acct, "m1"))).single()
        apply(ThreadChange(mailbox = "archive"))
        assertEquals(setOf("F-ARCHIVE"), ms.messages.values.map { it.folder }.toSet())
        // To Graph's well-known name, as the move asked.
        assertEquals(2, moves())
        val after = store.messages(listOf(Ids.message(acct, "m1"))).single()
        assertEquals(before.id, after.id)
        assertEquals(before.threadId, after.threadId)
        assertEquals("m1", after.providerId)
        assertEquals(setOf(Gmail.UNREAD), labels("m1"))
        assertEquals("archive", store.thread(before.threadId)!!.mailbox)
        // The sync sees nothing new: the same ids, where the store has them already.
        sync()
        assertEquals(setOf("m1", "m2"), store.held(acct).map { it.providerId }.toSet())
        assertEquals(setOf(Gmail.UNREAD), labels("m1"))

        apply(ThreadChange(mailbox = "inbox"))
        assertEquals(setOf("F-INBOX"), ms.messages.values.map { it.folder }.toSet())
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m2"))
        assertEquals(before.threadId, store.messages(listOf(Ids.message(acct, "m2"))).single().threadId)
    }

    @Test
    fun `trash moves to Deleted Items, and its Undo brings it back where it was`() {
        two()
        apply(ThreadChange(mailbox = "trash"))
        assertEquals(setOf("F-TRASH"), ms.messages.values.map { it.folder }.toSet())
        assertEquals(setOf(Gmail.TRASH, Gmail.UNREAD), labels("m1"))
        apply(ThreadChange(mailbox = "inbox"))
        assertEquals(setOf("F-INBOX"), ms.messages.values.map { it.folder }.toSet())

        // Archived, then trashed: Undo of Trash archives it again.
        apply(ThreadChange(mailbox = "archive"))
        apply(ThreadChange(mailbox = "trash"))
        apply(ThreadChange(mailbox = "archive"))
        assertEquals(setOf("F-ARCHIVE"), ms.messages.values.map { it.folder }.toSet())
    }

    @Test
    fun `out of Deleted Items, mail the account sent goes back to Sent Items and a draft to Drafts`() {
        ms.deliver(msg("m1"))
        ms.deliver(msg("m2", from = email))
        ms.deliver(msg("m3", from = email).apply { isDraft = true })
        sync()
        apply(ThreadChange(mailbox = "trash"))
        apply(ThreadChange(mailbox = "archive"))
        assertEquals("F-ARCHIVE", ms.messages.getValue("m1").folder)
        assertEquals("F-SENT", ms.messages.getValue("m2").folder)
        assertEquals("F-DRAFTS", ms.messages.getValue("m3").folder)
    }

    @Test
    fun `junk moves to Junk Email, and not junk (its Undo) back to the Inbox`() {
        two()
        apply(ThreadChange(mailbox = "spam"))
        assertEquals(setOf("F-JUNK"), ms.messages.values.map { it.folder }.toSet())
        assertEquals(setOf(Gmail.SPAM, Gmail.UNREAD), labels("m1"))
        assertEquals("spam", store.thread(thread())!!.mailbox)
        apply(ThreadChange(mailbox = "inbox"))
        assertEquals(setOf("F-INBOX"), ms.messages.values.map { it.folder }.toSet())
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m1"))
    }

    @Test
    fun `what the account sent or is writing, or is in Deleted Items, stays where it is when its conversation goes to Junk, and not junk leaves it there (#857)`() {
        ms.deliver(msg("m1"))
        ms.deliver(msg("m2", folder = "F-SENT", from = email))
        ms.deliver(msg("m3", folder = "F-DRAFTS", from = email).apply { isDraft = true })
        ms.deliver(msg("m4", folder = "F-TRASH"))
        sync()
        fun folders() = listOf("m1", "m2", "m3", "m4").map { ms.messages.getValue(it).folder }
        apply(ThreadChange(mailbox = "spam"))
        assertEquals(listOf("F-JUNK", "F-SENT", "F-DRAFTS", "F-TRASH"), folders())
        // In Junk on its own (#856), and put back from there.
        val junk = org.liberationdata.mail.store.Splits.junk(thread())
        assertEquals("spam", store.thread(junk)!!.mailbox)
        apply(ThreadChange(mailbox = "inbox"), junk)
        assertEquals(listOf("F-INBOX", "F-SENT", "F-DRAFTS", "F-TRASH"), folders())
        assertEquals("inbox", store.thread(thread())!!.mailbox)
        assertEquals(null, store.thread(junk))
        // From Junk to Deleted Items: on its own there too, also once the sync has told of the move, and put back.
        apply(ThreadChange(mailbox = "spam"))
        apply(ThreadChange(mailbox = "trash"), junk)
        sync()
        val binned = org.liberationdata.mail.store.Splits.binned(junk)
        assertEquals(listOf("m1"), store.messagesOf(listOf(binned)).map { it.providerId })
        assertEquals("trash", store.thread(binned)!!.mailbox)
        apply(ThreadChange(mailbox = "inbox"), binned)
        assertEquals(listOf("F-INBOX", "F-SENT", "F-DRAFTS", "F-TRASH"), folders())
        assertEquals(null, store.thread(binned))
    }

    @Test
    fun `a move answered with another id moves the stored message to it in place, its conversation kept`() {
        ms.deliver(msg("m1"))
        sync()
        val before = store.messages(listOf(Ids.message(acct, "m1"))).single()
        ms.moveGivesNewId = true
        apply(ThreadChange(mailbox = "archive"))
        val after = store.messages(listOf(before.id)).single()
        assertEquals("m1-moved", after.providerId)
        assertEquals(before.threadId, after.threadId)
        assertEquals(setOf(Gmail.UNREAD), labels("m1-moved"))
    }

    @Test
    fun `offline, a change fails in words and changes nothing here, and online again it is made`() {
        two()
        ms.offline()
        val e = assertFailsWith<ChangeFailedException> { apply(ThreadChange(mailbox = "archive"), within = 10_000) }
        assertEquals(GraphChanges.OFFLINE, e.message)
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m1"))
        val read = assertFailsWith<ChangeFailedException> { apply(ThreadChange(unread = false), within = 10_000) }
        assertEquals(GraphChanges.OFFLINE, read.message)
        assertTrue(Gmail.UNREAD in labels("m2"))
        assertTrue(syncs > 0)
        ms.online()
        graph.retryNow()
        apply(ThreadChange(mailbox = "archive"))
        apply(ThreadChange(unread = false))
        assertEquals(setOf("F-ARCHIVE"), ms.messages.values.map { it.folder }.toSet())
        assertTrue(ms.messages.values.all { it.isRead })
        assertEquals(emptySet(), labels("m1"))
    }

    @Test
    fun `a 429 during a move is waited out as Graph asks, and the message is moved once`() {
        ms.deliver(msg("m1"))
        sync()
        ms.fail = FakeMicrosoft.Fail.THROTTLE
        ms.failOnly = "/move"
        ms.retryAfter = "1"
        ms.failWrites.set(1)
        val started = System.nanoTime()
        apply(ThreadChange(mailbox = "archive"))
        assertTrue(System.nanoTime() - started >= 900_000_000L, "waited for Retry-After")
        assertEquals(2, moves())
        assertEquals("F-ARCHIVE", ms.messages.getValue("m1").folder)
        assertEquals(emptySet<String>() + Gmail.UNREAD, labels("m1"))
    }

    @Test
    fun `a 429 longer than the window waits is too slow, and nothing is moved`() {
        ms.deliver(msg("m1"))
        sync()
        ms.fail = FakeMicrosoft.Fail.THROTTLE
        ms.failOnly = "/move"
        ms.retryAfter = "30"
        ms.failWrites.set(1)
        val e = assertFailsWith<ChangeFailedException> { apply(ThreadChange(mailbox = "archive"), within = 3_000) }
        assertEquals(GraphChanges.TOO_SLOW, e.message)
        assertEquals("F-INBOX", ms.messages.getValue("m1").folder)
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m1"))
    }

    @Test
    fun `a move whose answer was lost is looked for, not made twice, and one lost on its way is made again`() {
        ms.deliver(msg("m1"))
        ms.deliver(msg("m2", conversation = "c-2"))
        sync()
        // Made, its answer lost: found in Archive, so it isn't asked again.
        ms.fail = FakeMicrosoft.Fail.DROP
        ms.failOnly = "/move"
        ms.failWrites.set(1)
        apply(ThreadChange(mailbox = "archive"))
        assertEquals(1, moves())
        assertEquals("F-ARCHIVE", ms.messages.getValue("m1").folder)
        assertEquals(setOf(Gmail.UNREAD), labels("m1"))

        // Answered 500 after it was made: the same.
        ms.fail = FakeMicrosoft.Fail.ERROR
        ms.failWrites.set(1)
        apply(ThreadChange(mailbox = "inbox"))
        assertEquals(2, moves())
        assertEquals("F-INBOX", ms.messages.getValue("m1").folder)

        // Lost before Graph had it: still in the Inbox, so it is asked again, once.
        ms.fail = FakeMicrosoft.Fail.LOST
        ms.failWrites.set(1)
        apply(ThreadChange(mailbox = "trash"), thread("m2"))
        assertEquals(4, moves())
        assertEquals("F-TRASH", ms.messages.getValue("m2").folder)
        assertEquals(setOf(Gmail.TRASH, Gmail.UNREAD), labels("m2"))
    }

    @Test
    fun `a move whose answer was lost and whose look fails too is told as maybe made, never as not made`() {
        ms.deliver(msg("m1"))
        sync()
        ms.fail = FakeMicrosoft.Fail.DROP
        ms.failOnly = "/move"
        ms.failWrites.set(1)
        ms.throttleLookups = true
        val e = assertFailsWith<ChangeFailedException> { apply(ThreadChange(mailbox = "archive")) }
        assertTrue("can't tell whether the change was made" in e.message.orEmpty(), e.message)
        assertEquals(1, moves())
        assertEquals("F-ARCHIVE", ms.messages.getValue("m1").folder)
        assertTrue(syncs > 0)
    }

    @Test
    fun `a message new to a folder's page, changed by Mail after the page was asked for, keeps the change`() {
        ms.deliver(msg("m1", folder = "F-ARCHIVE"))
        sync()
        val paged = GraphClient(token, base = ms.base, pageSize = 1)
        val pagedChanges = GraphChanges(paged, store, acct)
        // Moved to the Inbox in Outlook: the Inbox's next page lists it, new to that folder here.
        ms.move("m1", "F-INBOX")
        var pages = 0
        var afterInbox: Set<String>? = null
        // The Inbox's page is read (m1 there), then Mail moves it to the Trash before that page is stored.
        ms.beforeAnswer = {
            pages++
            if (pages == 1) pagedChanges.apply(thread(), ThreadChange(mailbox = "trash"), null)
            if (pages == 2) afterInbox = labels("m1")
        }
        GraphSync(paged, store, email).run()
        assertEquals("F-TRASH", ms.messages.getValue("m1").folder)
        assertEquals(setOf(Gmail.TRASH, Gmail.UNREAD), afterInbox)
        assertEquals(setOf(Gmail.TRASH, Gmail.UNREAD), labels("m1"))
    }

    @Test
    fun `a message gone at Graph is said so, and the sync is asked to look, and Quiet is refused in words`() {
        two()
        ms.quietly { ms.delete("m2") }
        val e = assertFailsWith<ChangeFailedException> { apply(ThreadChange(mailbox = "archive")) }
        assertTrue("isn't where Mail last saw it in Outlook" in e.message.orEmpty())
        assertTrue(e.gone)
        assertTrue(syncs > 0)
        assertEquals("F-ARCHIVE", ms.messages.getValue("m1").folder)
        val quiet = assertFailsWith<ChangeFailedException> { apply(ThreadChange(quiet = "newsletter")) }
        assertEquals(GraphChanges.NO_QUIET, quiet.message)
        // Out of Quiet is nothing to do.
        apply(ThreadChange(quiet = "none"))
    }

    @Test
    fun `an account without an Archive says so before anything is changed`() {
        two()
        ms.folders.remove("archive")
        store.folders(acct).firstOrNull { it.role == "archive" }?.let { store.deleteFolder(it.id) }
        val e = assertFailsWith<ChangeFailedException> { apply(ThreadChange(mailbox = "archive", unread = false)) }
        assertTrue("no Archive folder" in e.message.orEmpty())
        assertEquals(0, moves())
        assertTrue(ms.messages.values.none { it.isRead })
    }

    @Test
    fun `mail archived while a first sync is still reading the Inbox goes to Archive, its folder known from the start (#258)`() {
        // Two conversations in the Inbox, read a page at a time: the newest is stored before the Inbox's listing ends,
        // and long before Archive's turn comes.
        ms.deliver(msg("m1", conversation = "c-1"))
        ms.deliver(msg("m2", conversation = "c-2"))
        val paged = GraphClient(token, base = ms.base, pageSize = 1)
        var made: Result<Unit>? = null
        var foldersThen = emptySet<String>()
        ms.onLaterPage = {
            if (made == null) {
                foldersThen = store.folders(acct).map { it.role }.toSet()
                made = runCatching { apply(ThreadChange(mailbox = "archive"), thread("m2")) }
            }
        }
        GraphSync(paged, store, email, log = { logged += it }).run()
        made!!.getOrThrow()
        assertEquals(setOf("inbox", "sent", "drafts", "archive", "trash", "junk"), foldersThen)
        assertEquals("F-ARCHIVE", ms.messages.getValue("m2").folder)
        assertEquals(setOf(Gmail.UNREAD), labels("m2"))
        // The rest of the round, Archive's listing among it, leaves it there.
        GraphSync(paged, store, email).run()
        assertEquals(setOf(Gmail.UNREAD), labels("m2"))
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m1"))
    }

    @Test
    fun `a change made while a sync page is on its way, the page read before it doesn't put the old state back`() {
        two()
        val paged = GraphClient(token, base = ms.base, pageSize = 1)
        val pagedChanges = GraphChanges(paged, store, acct)
        ms.read("m1", read = false)
        ms.read("m2", read = false)
        var made = false
        // The first page is read (m1 unread), then the change is made before it is stored.
        ms.beforeAnswer = { offset -> if (offset == 0 && !made) { made = true; pagedChanges.apply(thread(), ThreadChange(unread = false), null) } }
        GraphSync(paged, store, email).run()
        assertTrue(made)
        assertEquals(setOf(Gmail.INBOX), labels("m1"))
        assertEquals(setOf(Gmail.INBOX), labels("m2"))
        // The next round's page says it as it is.
        ms.beforeAnswer = {}
        GraphSync(paged, store, email).run()
        assertEquals(setOf(Gmail.INBOX), labels("m1"))
    }

    /**
     * A first listing of five conversations in the Inbox, two a page, Graph's delta lagging behind m4 (#266): once the
     * first page is stored, Mail archives m4, then [after] runs; the later pages, asked for after both, still list m4
     * in the Inbox as it was when the listing began. Gives m4's labels once the second page is stored (null, none stored).
     */
    private fun archivedDuringALaggingListing(change: ThreadChange = ThreadChange(mailbox = "archive"), after: () -> Unit): Set<String>? {
        for (i in 1..5) ms.deliver(msg("m$i", conversation = "c-$i"))
        ms.lagging += "m4"
        val paged = GraphClient(token, base = ms.base, pageSize = 2)
        val pagedChanges = GraphChanges(paged, store, acct)
        var archived = false
        var afterInbox: Set<String>? = null
        ms.onLaterPage = { if (it == 4) afterInbox = store.held(acct).firstOrNull { h -> h.providerId == "m4" }?.labelIds }
        GraphSync(paged, store, email, arrived = {
            if (!archived) {
                archived = true
                pagedChanges.apply(thread("m4"), change, null)
                after()
            }
        }).run()
        assertTrue(archived)
        return afterInbox
    }

    @Test
    fun `a later page lagging behind a move Mail made doesn't put the message back where it was (#266)`() {
        val afterInbox = archivedDuringALaggingListing {}
        assertEquals("F-ARCHIVE", ms.messages.getValue("m4").folder)
        assertEquals(setOf(Gmail.UNREAD), afterInbox)
        assertEquals(setOf(Gmail.UNREAD), labels("m4"))
        // Looked up by itself, not taken from the page: once for each later page that lagged.
        assertTrue(ms.requests.count { it == "GET /me/messages/m4" } >= 1)
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m3"))
    }

    @Test
    fun `moved back in Outlook during the round, after Mail's move, the later page's Inbox is taken (#266)`() {
        // The person moves it back elsewhere: a page can't tell that from one lagging, and asking for it by itself can.
        val afterInbox = archivedDuringALaggingListing { ms.move("m4", "F-INBOX") }
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), afterInbox)
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m4"))
        // The next round leaves it there too.
        ms.lagging.clear()
        sync()
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m4"))
    }

    @Test
    fun `a later page lagging behind marking it read doesn't mark it unread again (#266)`() {
        archivedDuringALaggingListing(ThreadChange(unread = false)) {}
        assertTrue(ms.messages.getValue("m4").isRead)
        assertEquals(setOf(Gmail.INBOX), labels("m4"))
        assertTrue(ms.requests.count { it == "GET /me/messages/m4" } >= 1)
    }

    @Test
    fun `deleted in Outlook after Mail's move, the lagging page's message is asked for and taken off (#266)`() {
        assertEquals(null, archivedDuringALaggingListing { ms.delete("m4") })
        assertTrue(store.held(acct).none { it.providerId == "m4" })
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m3"))
    }

    /**
     * A first listing of five drafts, two a page, Graph's delta lagging behind d4: once the first page is stored, Mail
     * flags d4, then [after] runs; the later pages still list it as it was when the listing began.
     */
    private fun flaggedDuringALaggingListing(after: () -> Unit) {
        for (i in 1..5) ms.deliver(FakeMicrosoft.Msg("d$i", "F-DRAFTS", "Draft $i", Instant.parse("2026-12-01T00:00:00Z").plusSeconds(i * 60L), isRead = true, isDraft = true, from = email))
        ms.lagging += "d4"
        val paged = GraphClient(token, base = ms.base, pageSize = 2)
        var flagged = false
        GraphSync(paged, store, email, arrived = {
            if (!flagged) {
                flagged = true
                GraphChanges(paged, store, acct).apply(thread("d4"), ThreadChange(flagged = true), null)
                after()
            }
        }).run()
        assertTrue(flagged)
    }

    @Test
    fun `a later page lagging behind a draft Mail flagged leaves it flagged, and brings no older words back (#343)`() {
        flaggedDuringALaggingListing {}
        assertEquals(setOf(Gmail.DRAFT, Gmail.STARRED), labels("d4"))
        ms.lagging.clear()
        ms.edit("d4", "Edited in Outlook")
        sync()
        assertEquals("Edited in Outlook", store.messages(store.heldAs(acct, listOf("d4"))).single().subject)
        assertEquals(setOf(Gmail.DRAFT, Gmail.STARRED), labels("d4"))
    }

    @Test
    fun `a draft Mail flagged, changed again in Outlook as the page that lists it is on its way, is stored as it is by now, or goes (#343)`() {
        ms.deliver(FakeMicrosoft.Msg("d1", "F-DRAFTS", "Draft 1", Instant.parse("2026-12-01T00:00:00Z"), isRead = true, isDraft = true, from = email))
        sync()
        /** Flags it here, or not, then syncs, [meanwhile] once Drafts' page has been read. */
        fun flagThenSync(flagged: Boolean, meanwhile: () -> Unit) {
            apply(ThreadChange(flagged = flagged), thread("d1"))
            ms.beforeAnswer = { if (ms.requests.last().contains("F-DRAFTS")) meanwhile().also { ms.beforeAnswer = {} } }
            sync()
            ms.beforeAnswer = {}
        }
        flagThenSync(true) { ms.edit("d1", "Edited again") }
        assertEquals("Edited again", store.messages(store.heldAs(acct, listOf("d1"))).single().subject)
        flagThenSync(false) { ms.delete("d1") }
        assertEquals(emptyList(), store.heldAs(acct, listOf("d1")))
    }

    @Test
    fun `a draft Mail flagged and then deleted in Outlook goes, though a later page lags (#343)`() {
        flaggedDuringALaggingListing { ms.delete("d4") }
        assertEquals(emptyList(), store.heldAs(acct, listOf("d4")))
    }

    /** Once, as message [id], asked for by itself, has been read at Graph and before it is answered: [then]. */
    private fun onceRead(id: String, then: () -> Unit) {
        ms.afterRead = {
            if (it == id) {
                ms.afterRead = {}
                then()
            }
        }
    }

    @Test
    fun `a change made while a sync asks for the message itself is not written over with what it was before (#369)`() {
        two()
        // Archived in Outlook, so gone from the Inbox's page: asked for, and archived still as it is read; then put in the Trash here.
        ms.move("m2", "F-ARCHIVE")
        onceRead("m2") { changes.apply(thread("m2"), ThreadChange(mailbox = "trash"), null) }
        // Stopped once the Inbox is done: the Trash, listed later in the round, would put it right.
        assertFailsWith<org.liberationdata.mail.sync.SyncStoppedException> { GraphSync(graph, store, email, stop = { "F-SENT" in ms.requests.last() }).run() }
        assertEquals("F-TRASH", ms.messages.getValue("m2").folder)
        assertEquals(setOf(Gmail.TRASH, Gmail.UNREAD), labels("m2"))
        sync()
        assertEquals(setOf(Gmail.TRASH, Gmail.UNREAD), labels("m2"))
    }

    @Test
    fun `mail read as out of the folders Mail syncs, then back and changed here, is asked for again before it goes (#369)`() {
        two()
        // In a folder Mail doesn't sync as it is read, which takes it off this computer; back, and flagged here, before the answer.
        ms.move("m2", "F-ELSEWHERE")
        onceRead("m2") {
            ms.move("m2", "F-INBOX")
            changes.apply(thread("m2"), ThreadChange(flagged = true), null)
        }
        sync()
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD, Gmail.STARRED), labels("m2"))
    }

    @Test
    fun `a message changed here each time a sync asks for it is asked for until it isn't, so a move made in Outlook is kept (#369)`() {
        two()
        // Archived in Outlook; flagged here while it is asked for, and unflagged while it is asked for again.
        ms.move("m2", "F-ARCHIVE")
        onceRead("m2") {
            changes.apply(thread("m2"), ThreadChange(flagged = true), null)
            onceRead("m2") { changes.apply(thread("m2"), ThreadChange(flagged = false), null) }
        }
        // Stopped once the Inbox is done: Archive, listed later in the round, would put it right.
        assertFailsWith<org.liberationdata.mail.sync.SyncStoppedException> { GraphSync(graph, store, email, stop = { "F-SENT" in ms.requests.last() }).run() }
        assertEquals(3, ms.requests.count { it == "GET /me/messages/m2" })
        assertEquals(setOf(Gmail.UNREAD), labels("m2"))
    }

    @Test
    fun `a sync stopped while it asks for a message writes nothing of it (#369)`() {
        two()
        ms.move("m2", "F-ELSEWHERE")
        var stopped = false
        onceRead("m2") { stopped = true }
        assertFailsWith<org.liberationdata.mail.sync.SyncStoppedException> { GraphSync(graph, store, email, stop = { stopped }).run() }
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m2"))
        // The next round is given it again.
        sync()
        assertEquals(emptyList(), store.heldAs(acct, listOf("m2")))
    }

    /** Once, as the write to [path] has been made in Graph and before it is answered: [then]. */
    private fun once(method: String, path: String, then: () -> Unit) {
        ms.afterWrite = { m, p ->
            if (m == method && p == path) {
                ms.afterWrite = { _, _ -> }
                then()
            }
        }
    }

    @Test
    fun `flags a sync stores while a message is marked read are not written over with what was stored before (#300)`() {
        two()
        // Marked read in Graph, then before Graph answers: flagged in Outlook, and a sync stores it so.
        once("PATCH", "/me/messages/m2") {
            ms.flag("m2")
            sync()
        }
        apply(ThreadChange(unread = false))
        assertTrue(ms.messages.getValue("m2").isRead)
        assertEquals(setOf(Gmail.INBOX, Gmail.STARRED), labels("m2"))
        // The message the sync didn't write meanwhile has Graph's answer.
        assertEquals(setOf(Gmail.INBOX), labels("m1"))
        // And the sync is asked to run again, in case it listed the message before the change.
        assertEquals(1, syncs)
    }

    @Test
    fun `flags a sync stores while a message is archived are not written over with what was stored before (#300)`() {
        two()
        once("POST", "/me/messages/m2/move") {
            ms.flag("m2")
            sync()
        }
        apply(ThreadChange(mailbox = "archive"))
        assertEquals("F-ARCHIVE", ms.messages.getValue("m2").folder)
        assertEquals(setOf(Gmail.UNREAD, Gmail.STARRED), labels("m2"))
        assertEquals(setOf(Gmail.UNREAD), labels("m1"))
        assertEquals(1, syncs)
    }

    @Test
    fun `what another app did to a message since the last sync doesn't keep Mail from changing it (#332)`() {
        ms.deliver(msg("m1"))
        sync()
        val m = ms.messages.getValue("m1")
        // The store has it unread and not flagged; the other app has read it.
        m.isRead = true
        apply(ThreadChange(unread = true))
        assertFalse(m.isRead)
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m1"))
        m.flagged = true
        apply(ThreadChange(flagged = false))
        assertFalse(m.flagged)

        // And the other way about: read and flagged by Mail, then neither by the other app.
        apply(ThreadChange(unread = false, flagged = true))
        m.isRead = false
        apply(ThreadChange(unread = false))
        assertTrue(m.isRead)
        assertEquals(setOf(Gmail.INBOX, Gmail.STARRED), labels("m1"))
        // Only now: the change above would have told the store.
        m.flagged = false
        apply(ThreadChange(flagged = true))
        assertTrue(m.flagged)
        assertEquals(setOf(Gmail.INBOX, Gmail.STARRED), labels("m1"))
        // One message, so nothing to list.
        assertEquals(0, listings())
    }

    @Test
    fun `of a conversation, only what the store or Graph has otherwise is changed, found with one listing (#332)`() {
        for (i in 1..5) ms.deliver(msg("m$i", read = i != 5))
        sync()
        ms.conversationPage = 2
        // Marked unread, and flagged, elsewhere since.
        ms.messages.getValue("m2").isRead = false
        ms.messages.getValue("m3").flagged = true
        apply(ThreadChange(unread = false))
        assertTrue(ms.messages.values.all { it.isRead })
        assertEquals(listOf("m2", "m5"), patched())
        assertEquals(3, listings()) // its three pages
        apply(ThreadChange(flagged = false))
        assertTrue(ms.messages.values.none { it.flagged })
        assertEquals(listOf("m2", "m5", "m3"), patched())
        assertEquals(setOf(Gmail.INBOX), labels("m2"))
    }

    @Test
    fun `a draft Graph has unread is left alone by Mark read and unread, so it isn't taken for one edited elsewhere (#332)`() {
        ms.deliver(msg("m1"))
        for ((id, c) in listOf("d2" to "c-1", "d3" to "c-3")) ms.deliver(msg(id, folder = "F-DRAFTS", conversation = c, from = email).copy(isDraft = true))
        sync()
        apply(ThreadChange(unread = false))
        // And one alone in its conversation.
        apply(ThreadChange(unread = true), thread("d3"))
        apply(ThreadChange(unread = false), thread("d3"))
        assertEquals(listOf("m1"), patched())
        // What GraphDrafts knows its copy by.
        assertEquals("ck-0", ms.messages.getValue("d2").changeKey)
        assertEquals("ck-0", ms.messages.getValue("d3").changeKey)
    }

    @Test
    fun `a conversation Graph won't list is changed as the store has it (#332)`() {
        two()
        ms.refuseConversations = 400
        apply(ThreadChange(unread = false))
        assertTrue(ms.messages.values.all { it.isRead })
    }

    @Test
    fun `a conversation's listing that fails otherwise fails the action, with nothing changed (#332)`() {
        two()
        ms.refuseConversations = 409
        assertFailsWith<ChangeFailedException> { apply(ThreadChange(unread = false)) }
        assertEquals(emptyList(), patched())
        assertEquals(1, syncs)
    }

    @Test
    fun `a conversation split here is listed by its id at Graph, and only the part marked is changed (#332)`() {
        // An id as Graph's are, and with a quote, which the filter doubles.
        val c = "AAQk+a/b'c=="
        ms.deliver(msg("m1", read = true, conversation = c))
        ms.deliver(msg("m2", read = true, conversation = c))
        // A copy of m2, so the part split off holds two messages.
        ms.deliver(msg("m3", read = true, conversation = c).copy(internetMessageId = "<m2@example.com>"))
        sync()
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(acct, "m2")))
        val part = thread("m2")
        assertEquals(part, thread("m3"))
        assertNotEquals(part, thread("m1"))
        ms.messages.values.forEach { it.isRead = false }
        apply(ThreadChange(unread = false), part)
        assertEquals(1, listings())
        assertEquals(listOf("m2", "m3"), patched())
        assertFalse(ms.messages.getValue("m1").isRead)
    }

    @Test
    fun `a conversation's listing told to wait longer than the window does is too slow, and nothing is changed (#332)`() {
        two()
        ms.retryAfter = "30"
        ms.throttle.set(1)
        val e = assertFailsWith<ChangeFailedException> { apply(ThreadChange(unread = false), within = 3_000) }
        assertEquals(GraphChanges.TOO_SLOW, e.message)
        assertEquals(1, listings())
        assertEquals(emptyList(), patched())
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m1"))
        assertEquals(1, syncs)
    }

    @Test
    fun `a message gone from the mailbox that needed no change isn't said to be missing (#332)`() {
        ms.deliver(msg("m1", read = true))
        sync()
        val t = thread()
        ms.messages.remove("m1")
        apply(ThreadChange(unread = false), t)
        assertEquals(0, syncs)
        assertFailsWith<ChangeFailedException> { apply(ThreadChange(unread = true), t) }
    }

    @Test
    fun `a flag set in Outlook since the last sync is kept when Mail marks the message read, as Graph answers (#300)`() {
        two()
        ms.flag("m2")
        apply(ThreadChange(unread = false))
        assertEquals(setOf(Gmail.INBOX, Gmail.STARRED), labels("m2"))
        // And when it is archived after.
        ms.flag("m1")
        apply(ThreadChange(mailbox = "archive"))
        assertEquals(setOf(Gmail.STARRED), labels("m1"))
        assertEquals(setOf(Gmail.STARRED), labels("m2"))
        // No sync came between, so none is asked for.
        assertEquals(0, syncs)
    }

    @Test
    fun `a flag set in Outlook since the last sync is kept when a move's answer was lost and it is looked for (#300)`() {
        ms.deliver(msg("m1"))
        sync()
        ms.flag("m1")
        // Made, its answer lost: what the look finds is what the store gets.
        ms.fail = FakeMicrosoft.Fail.DROP
        ms.failOnly = "/move"
        ms.failWrites.set(1)
        apply(ThreadChange(mailbox = "archive"))
        assertEquals(1, moves())
        assertEquals("F-ARCHIVE", ms.messages.getValue("m1").folder)
        assertEquals(setOf(Gmail.UNREAD, Gmail.STARRED), labels("m1"))
    }

    private fun done(change: ThreadChange): List<Did> = mutableListOf<Did>().also { did -> changes.apply(thread(), change, null) { did += it } }

    /** Each message's folder, whether it is read and flagged. */
    private fun now() = ms.messages.values.associate { it.id to Triple(it.folder, it.isRead, it.flagged) }

    @Test
    fun `Undo puts back each message as it was, and leaves alone a reply that came since (#337)`() {
        ms.deliver(msg("m1", read = true, folder = "F-SENT", from = email))
        ms.deliver(msg("m2"))
        ms.deliver(msg("m3", read = true, folder = "F-ARCHIVE").apply { flagged = true })
        sync()
        val was = now()
        for (change in listOf(ThreadChange(mailbox = "archive"), ThreadChange(mailbox = "trash"), ThreadChange(mailbox = "spam"), ThreadChange(mailbox = "inbox"), ThreadChange(unread = false), ThreadChange(unread = true), ThreadChange(flagged = false), ThreadChange(flagged = true))) {
            val did = done(change)
            ms.deliver(msg("m9").apply { flagged = true })
            sync()
            val reply = now().getValue("m9")
            changes.undo(did)
            assertEquals(was + ("m9" to reply), now(), "$change")
            sync()
            assertEquals(was.keys + "m9", store.held(acct).map { it.providerId }.toSet())
            ms.delete("m9")
            sync()
        }
    }

    @Test
    fun `Undo leaves a message already read, or unflagged, in Outlook before the change, though Mail didn't have it so yet`() {
        two()
        ms.messages.getValue("m1").isRead = true
        var was = now()
        changes.undo(done(ThreadChange(unread = false)))
        assertEquals(was, now())
        ms.messages.values.forEach { ms.deliver(it.copy(flagged = true)) }
        sync()
        ms.messages.getValue("m1").flagged = false
        was = now()
        changes.undo(done(ThreadChange(flagged = false)))
        assertEquals(was, now())
    }

    @Test
    fun `Undo takes back a move whose answer was lost, once a sync has found it made`() {
        ms.deliver(msg("m1"))
        sync()
        val was = now()
        ms.fail = FakeMicrosoft.Fail.DROP
        ms.failOnly = "/move"
        ms.failWrites.set(1)
        ms.throttleLookups = true
        val did = mutableListOf<Did>()
        assertFailsWith<ChangeFailedException> { changes.apply(thread(), ThreadChange(mailbox = "archive"), null) { did += it } }
        ms.throttleLookups = false
        assertEquals("F-ARCHIVE", ms.messages.getValue("m1").folder)
        sync()
        changes.undo(did)
        assertEquals(was, now())
    }

    @Test
    fun `Undo takes back a move whose answer was lost, before a sync has found it made`() {
        ms.deliver(msg("m1"))
        sync()
        val was = now()
        ms.fail = FakeMicrosoft.Fail.DROP
        ms.failOnly = "/move"
        ms.failWrites.set(1)
        ms.throttleLookups = true
        val did = mutableListOf<Did>()
        assertFailsWith<ChangeFailedException> { changes.apply(thread(), ThreadChange(mailbox = "archive"), null) { did += it } }
        ms.throttleLookups = false
        assertEquals("F-ARCHIVE", ms.messages.getValue("m1").folder)
        // Mail still has it in the Inbox.
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m1"))
        changes.undo(did)
        assertEquals(was, now())
        // Asked again, it is where it was: nothing is moved.
        val moved = moves()
        changes.undo(did)
        assertEquals(was to moved, now() to moves())
    }

    @Test
    fun `Undo puts a draft back in Drafts, and unflags one stored since as another version`() {
        ms.deliver(msg("m1", read = true))
        ms.deliver(msg("m2", folder = "F-DRAFTS", read = true, from = email).copy(isDraft = true))
        sync()
        val was = now()
        for (change in listOf(ThreadChange(mailbox = "trash"), ThreadChange(flagged = true))) {
            // A draft alone is the latest of its conversation once the other is gone.
            if (change.flagged == true) { ms.delete("m1"); sync() }
            val did = mutableListOf<Did>()
            changes.apply(thread("m2"), change, null) { did += it }
            sync()
            changes.undo(did)
            assertEquals(if (change.flagged == true) was - "m1" else was, now(), "$change")
            sync()
        }
    }

    @Test
    fun `Undo leaves a message where it was moved since, and says so (#353)`() {
        two()
        val did = done(ThreadChange(mailbox = "archive"))
        ms.move("m2", "F-TRASH")
        sync()
        assertEquals(Steps.MOVED_SINCE, assertFailsWith<ChangeFailedException> { changes.undo(did) }.message)
        assertEquals(mapOf("m1" to "F-INBOX", "m2" to "F-TRASH"), ms.messages.mapValues { it.value.folder })
    }

    @Test
    fun `Undo leaves a message where another device moved it and says so, though Mail hasn't heard of it yet (#353)`() {
        two()
        val did = done(ThreadChange(mailbox = "archive"))
        ms.move("m2", "F-TRASH")
        assertEquals(Steps.MOVED_SINCE, assertFailsWith<ChangeFailedException> { changes.undo(did) }.message)
        assertEquals(mapOf("m1" to "F-INBOX", "m2" to "F-TRASH"), ms.messages.mapValues { it.value.folder })
        // Mail still has it in the Archive: the sync is asked to put that right.
        assertEquals(1, syncs)
    }

    @Test
    fun `nothing is said of a message another device put back already, heard of or not, nor of one moved since a step that only marked it (#353)`() {
        for (heard in listOf(true, false)) {
            ms.messages.clear()
            two()
            val archived = done(ThreadChange(mailbox = "archive"))
            ms.move("m2", "F-INBOX")
            if (heard) sync()
            changes.undo(archived)
            assertEquals(setOf("F-INBOX"), ms.messages.values.map { it.folder }.toSet())
            sync()
        }
        val read = done(ThreadChange(unread = false))
        ms.move("m2", "F-TRASH")
        sync()
        changes.undo(read)
        assertEquals("F-TRASH", ms.messages.getValue("m2").folder)
    }

    @Test
    fun `Undo of a move whose answer was lost leaves the message where another device moved it since, and says so when it is gone`() {
        ms.deliver(msg("m1"))
        sync()
        ms.fail = FakeMicrosoft.Fail.DROP
        ms.failOnly = "/move"
        ms.failWrites.set(1)
        ms.throttleLookups = true
        val did = mutableListOf<Did>()
        assertFailsWith<ChangeFailedException> { changes.apply(thread(), ThreadChange(mailbox = "archive"), null) { did += it } }
        ms.throttleLookups = false
        ms.move("m1", "F-TRASH")
        assertEquals(Steps.MOVED_SINCE, assertFailsWith<ChangeFailedException> { changes.undo(did) }.message)
        assertEquals("F-TRASH", ms.messages.getValue("m1").folder)
        ms.delete("m1")
        assertFailsWith<ChangeFailedException> { changes.undo(did) }
    }
}
