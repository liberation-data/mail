package org.liberationdata.mail.drafts

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.DraftCopyNode
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.WriteTimes
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** When the uploader uploads (#43), and what a failure or a refused sign-in does: against a server in memory, on a made-up clock. */
class DraftUploaderTest {
    private val dir = Files.createTempDirectory("draft-uploader-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private var now = 1_000_000L
    private val id = "d0000000-0000-4000-8000-000000000001"

    /** Copies by id; what each call did, in order. */
    private val copies = LinkedHashMap<String, String>()
    private val calls = mutableListOf<String>()
    private var failWith: Exception? = null
    private var n = 0

    /** Thrown once a copy has been made: its answer lost. */
    private var lostAnswer: Exception? = null

    /** Run as a copy is being made: what happens here meanwhile. */
    private var meanwhile: () -> Unit = {}

    /** Run as a copy is being looked at, before the answer: what happens here meanwhile. */
    private var whileAsked: () -> Unit = {}

    /** What became of a copy no longer there. */
    private var goneAs = CopyState.MISSING

    /** Gmail's message id of a replacement: the sync stores it under that. */
    private var replacedAs: String? = null

    /** Gmail's message id of a draft found by its Message-ID. */
    private var foundAs: String? = null

    /** What the server finds for a draft made elsewhere. */
    private var adoptAs: CopyHandle? = null

    private val server = object : DraftServer {
        override val service get() = "Gmail"
        override val filesLimit get() = limit
        override fun state(h: CopyHandle): CopyState {
            whileAsked()
            return if (h.id in copies) CopyState.SAME else goneAs
        }
        override fun find(messageId: String): CopyHandle? =
            copies.entries.firstOrNull { "Message-ID: $messageId" in it.value }?.let { CopyHandle(it.key, foundAs, messageId) }
        override fun create(m: CopyMessage, messageId: String): CopyHandle {
            calls += "create"
            failWith?.let { throw it }
            meanwhile()
            val c = "c${++n}"
            copies[c] = String(m.rfc5322)
            lostAnswer?.let { lostAnswer = null; throw it }
            return CopyHandle(c, null, messageId)
        }
        override fun replace(h: CopyHandle, m: CopyMessage): CopyHandle {
            calls += "replace"
            failWith?.let { throw it }
            copies[h.id!!] = String(m.rfc5322)
            meanwhile()
            return h.copy(message = replacedAs)
        }
        override fun remove(h: CopyHandle) {
            calls += "remove"
            meanwhile()
            copies.remove(h.id)
        }
        override fun adopt(message: MessageNode): CopyHandle? {
            calls += "adopt"
            meanwhile()
            return adoptAs
        }
        override fun bcc(message: MessageNode): List<org.liberationdata.mail.gmail.Address>? {
            bccAsked++
            return bccAs()
        }
        override fun storedAs(h: CopyHandle): String? = h.message
    }

    private var bccAsked = 0

    /** The Bcc the server's draft made elsewhere holds (#254). */
    private var bccAs: () -> List<org.liberationdata.mail.gmail.Address>? = { emptyList() }

    private val logged = mutableListOf<String>()

    /** The draft's copy in [account], as the store knows it. */
    private fun copy(account: String = acct) = store.draftCopy(id, account)
    private val uploader = DraftUploader(acct, store, server, forget = org.liberationdata.mail.sync.ForgetsBeside(store), log = { logged += it }, clock = { now })

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @AfterTest
    fun stop() = store.close()

    private fun save(rev: Long, open: Boolean = true, subject: String = "Secret plans", account: String = acct) =
        store.saveDraftIfNewer(DraftNode(id = id, rev = rev, account = account, kind = "new", route = "new", subject = subject, html = "<p>v$rev</p>", open = open, modifiedAt = now))

    @Test
    fun `typing uploads 15 s after the last change, and at least every 60 s, a closed window at once`() {
        save(1)
        uploader.round()
        assertTrue(calls.isEmpty())
        // Typing on: each change puts it off, but not past a minute from the first one not uploaded.
        for (rev in 2L..6L) {
            now += 10_000
            save(rev)
            uploader.round()
        }
        assertTrue(calls.isEmpty())
        now += 10_000
        save(7)
        uploader.round()
        assertEquals(listOf("create"), calls)
        assertEquals(7L, copy()!!.rev)
        // Then quiet for 15 s after the last change.
        now += 1_000
        save(8)
        uploader.round()
        assertEquals(1, calls.size)
        now += 15_000
        uploader.round()
        assertEquals(listOf("create", "replace"), calls)
        // The window closed: at once.
        now += 1_000
        save(9, open = false)
        uploader.round()
        assertEquals(listOf("create", "replace", "replace"), calls)
        // Gmail sends the copy itself: which version it is would reach the people it goes to (#388).
        assertFalse(copies.values.any { "X-Draft-Version" in it })
        assertNull(copy()!!.making)
    }

    @Test
    fun `a failed upload keeps the draft, is tried again later with backoff, and logs no text`() {
        save(1, open = false)
        failWith = IOException("Secret plans in the server's words")
        uploader.round()
        assertEquals(1, calls.size)
        assertEquals("<p>v1</p>", store.draft(id)!!.html)
        // Not before its retry is due.
        now += 10_000
        uploader.round()
        assertEquals(1, calls.size)
        now += 25_000
        failWith = null
        uploader.round()
        assertEquals(2, calls.size)
        assertEquals(1L, copy()!!.rev)
        assertTrue(logged.isNotEmpty() && logged.none { "Secret" in it })
    }

    @Test
    fun `a refused sign-in stops uploading for the run`() {
        save(1, open = false)
        failWith = DraftSignInRefused("no")
        uploader.round()
        assertTrue(uploader.refused)
        assertEquals(DraftCopyNode.NONE, copy()!!.rev)
    }

    @Test
    fun `before signing out, a copy no longer there is let go of, its window open or not, and nothing is removed here (#66)`() {
        var rev = 0L
        for (open in listOf(true, false)) for (gone in listOf(CopyState.SENT, CopyState.CHANGED, CopyState.MISSING)) {
            save(++rev, open)
            goneAs = CopyState.MISSING
            uploader.round(all = true, look = true)
            assertEquals(0, store.draftsCopied(acct).second.size)
            copies.clear()
            goneAs = gone
            // Quitting asks nothing.
            uploader.round(all = true)
            assertEquals(0, store.draftsCopied(acct).second.size)
            uploader.round(all = true, look = true)
            assertEquals(if (gone == CopyState.MISSING) 1 else 0, store.draftsCopied(acct).second.size, "$gone, open: $open")
            assertNotNull(store.draft(id))
        }
    }

    @Test
    fun `before signing out, a copy that can't be looked at stays Mail's, and writing meanwhile or after replaces what is there, never a second (#66)`() {
        save(1)
        uploader.round(all = true)
        whileAsked = { throw IOException("HTTP 503") }
        uploader.round(all = true, look = true)
        assertNotNull(copy()!!.serverId)
        // Written on while it is looked at.
        whileAsked = { save(2) }
        uploader.round(all = true, look = true)
        assertEquals(1, store.draftsCopied(acct).second.size)
        whileAsked = {}
        uploader.round(all = true, look = true)
        assertEquals(0, store.draftsCopied(acct).second.size)
        assertEquals(listOf("create", "replace"), calls)
        assertEquals(1, copies.size)
        // Gone there: one new copy once it changes, not each time it is asked.
        copies.clear()
        repeat(2) { uploader.round(all = true, look = true) }
        assertEquals(1, store.draftsCopied(acct).second.size)
        save(3)
        uploader.round(all = true, look = true)
        assertEquals(0, store.draftsCopied(acct).second.size)
        assertEquals(listOf("create", "replace", "create"), calls)
        assertEquals(1, copies.size)
    }

    @Test
    fun `before signing out, one with a recipient half typed is counted, as its copy leaves that out (#66)`() {
        save(1)
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, to = "ann@example.org, tess"))
        uploader.round(all = true, look = true)
        assertEquals(1, copies.size)
        assertEquals(listOf(id), store.draftsCopied(acct).second)
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 3, to = "ann@example.org, tess@example.org"))
        uploader.round(all = true, look = true)
        assertEquals(listOf(id), store.draftsCopied(acct).first)
    }

    @Test
    fun `before signing out, a sign-in refused halfway through the look says only what was seen until then, and nothing after (#66)`() {
        save(1)
        val other = "d0000000-0000-4000-8000-000000000002"
        store.saveDraftIfNewer(store.draft(id)!!.copy(id = other))
        uploader.round(all = true)
        assertEquals(2, store.draftsCopied(acct).first.size)
        var asked = 0
        whileAsked = { if (++asked == 2) throw DraftSignInRefused("no") }
        uploader.start()
        try {
            val seen = uploader.flush(10_000, look = true)
            assertEquals(2, asked)
            assertEquals(listOf(CopyState.SAME), seen.values.toList())
            assertTrue(uploader.flush(10_000, look = true).isEmpty())
            assertEquals(2, asked)
        } finally {
            uploader.close()
        }
    }

    @Test
    fun `before signing out, asked as Mail quits too, the look is still had (#66)`() {
        save(1)
        val asked = java.util.concurrent.CountDownLatch(1)
        val answer = java.util.concurrent.CountDownLatch(1)
        meanwhile = { asked.countDown(); answer.await() }
        uploader.start()
        try {
            val quitting = java.util.concurrent.CompletableFuture.supplyAsync { uploader.flush(10_000) }
            assertTrue(asked.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val looking = java.util.concurrent.CompletableFuture.supplyAsync { uploader.flush(10_000, look = true) }
            answer.countDown()
            assertEquals(mapOf(id to CopyState.SAME), looking.get())
            quitting.get()
        } finally {
            answer.countDown()
            uploader.close()
        }
    }

    @Test
    fun `before signing out, a copy in a Drafts folder the account no longer has is counted as gone (#66)`() {
        save(1)
        uploader.round(all = true)
        whileAsked = { throw NoDraftsFolder() }
        uploader.round(all = true, look = true)
        assertEquals(1, store.draftsCopied(acct).second.size)
        assertNotNull(store.draft(id))
    }

    @Test
    fun `before signing out, one opened and closed again since its Drafts folder went is counted as gone too (#66)`() {
        save(1)
        uploader.round(all = true)
        whileAsked = { throw NoDraftsFolder() }
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, open = false))
        uploader.round(all = true, look = true)
        assertEquals(1, store.draftsCopied(acct).second.size)
        assertNotNull(store.draft(id))
    }

    @Test
    fun `not signed out of after all, an open draft sent from another device is still asked about at Send, and one only deleted there isn't (#66)`() {
        save(1)
        uploader.round(all = true)
        now += 5 * 60_000
        copies.clear()
        uploader.round(all = true, look = true)
        assertNull(copy()!!.serverId)
        assertNull(uploader.sentElsewhere(id))
        sentThere("phone")
        assertEquals(Ids.message(acct, "phone"), uploader.sentElsewhere(id)?.message)
    }

    @Test
    fun `not signed out of after all, an open draft whose copy is in Sent is still asked about at Send (#66)`() {
        save(1)
        uploader.round(all = true)
        now += 5 * 60_000
        copies.clear()
        goneAs = CopyState.SENT
        uploader.round(all = true, look = true)
        assertNotNull(uploader.sentElsewhere(id))
        assertNotNull(store.draft(id))
    }

    @Test
    fun `quitting uploads at once what isn't due yet, and a closed uploader does nothing more`() {
        save(1)
        val running = DraftUploader(acct, store, server, log = { logged += it }, clock = { now }).start()
        try {
            running.flush(10_000)
            assertEquals(listOf("create"), calls)
            assertEquals(1L, copy()!!.rev)
        } finally {
            running.close()
        }
        save(2, open = false)
        running.wake()
        running.flush(1_000)
        assertEquals(listOf("create"), calls)
    }

    @Test
    fun `signed out while a copy is being made, it isn't Mail's to remove, so signing in again leaves it in the account's Drafts`() {
        save(1, open = false)
        // Signing out deletes the account's drafts here; their copies stay in the account's Drafts, the only text left.
        meanwhile = { store.removeAccount(acct) }
        uploader.round()
        assertEquals(listOf("create"), calls)
        assertTrue(store.draftCopiesIn(acct).isEmpty())
        // Signed in again: its uploader removes nothing.
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        DraftUploader(acct, store, server, log = { logged += it }, clock = { now }).round()
        assertEquals(listOf("create"), calls)
        assertEquals(1, copies.size)
    }

    @Test
    fun `a copy whose making's answer was lost is found by its Message-ID and replaced, not made twice`() {
        save(1, open = false)
        lostAnswer = IOException("connection reset")
        uploader.round()
        assertEquals(1, copies.size)
        assertEquals(DraftCopyNode.NONE, copy()!!.rev)
        now += 30_000
        uploader.round()
        assertEquals(listOf("create", "replace"), calls)
        assertEquals(1, copies.size)
        assertEquals(1L, copy()!!.rev)
    }

    @Test
    fun `a draft from an alias has a copy that says so, and one whose From changes to an alias is copied again (#275)`() {
        save(1, open = false)
        uploader.round()
        assertTrue("From: me@example.com\r\n" in copies.values.single(), copies.values.single())
        val d = store.draft(id)!!
        assertTrue(d.says() != d.copy(fromAddress = "alias@example.com").says())
        assertTrue(d.sendDigest("s", acct) != d.copy(fromAddress = "alias@example.com").sendDigest("s", acct))
        store.saveDraftIfNewer(d.copy(rev = 2, fromAddress = "alias@example.com"))
        uploader.round()
        assertEquals(listOf("create", "replace"), calls)
        assertTrue("From: alias@example.com\r\n" in copies.values.single(), copies.values.single())
    }

    @Test
    fun `a draft made elsewhere from an alias is adopted by one still from it, and not by one from the account's own (#275)`() {
        val made = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "Me <Alias@example.com>", "to" to "tess@example.org", "subject" to "From the web", "message-id" to "<web-1@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        val message = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
        adoptAs = CopyHandle("r-web", "m-web", "<web-1@mail.gmail.com>")
        copies["r-web"] = "From the web"
        val own = DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.org", subject = "From the web", html = "<p>v1</p>", modifiedAt = now, adopt = message.id)
        store.saveDraftIfNewer(own)
        now += 20_000
        uploader.round()
        assertEquals(listOf("create"), calls)
        calls.clear()
        store.saveDraftIfNewer(own.copy(id = "d0000000-0000-4000-8000-000000000099", fromAddress = "alias@example.com"))
        now += 20_000
        uploader.round()
        assertEquals(listOf("adopt", "replace"), calls)
        assertTrue("From: alias@example.com\r\n" in copies.getValue("r-web"), copies.toString())
    }

    @Test
    fun `a draft whose From changes to another account has its copy removed from the old one's Drafts and made in the new one's`() {
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        val second = DraftUploader(other, store, server, log = { logged += it }, clock = { now })
        save(1, open = false)
        uploader.round()
        assertEquals(setOf("c1"), copies.keys)
        save(2, open = false, account = other)
        // Neither account waits for the other.
        second.round()
        assertEquals(listOf("create", "create"), calls)
        uploader.round()
        assertEquals(listOf("create", "create", "remove"), calls)
        assertEquals(setOf("c2"), copies.keys)
        assertEquals(null, copy())
        assertEquals(2L, copy(other)!!.rev)
    }

    @Test
    fun `signed out and in again while a copy is being made, it isn't Mail's to remove, so the new run leaves it in the account's Drafts`() {
        save(1, open = false)
        // The run stops, the account's drafts here go with it, and it is signed in to again, all before the copy's answer.
        meanwhile = {
            uploader.close()
            store.removeAccount(acct)
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        }
        uploader.round()
        assertEquals(listOf("create"), calls)
        assertTrue(store.draftCopiesIn(acct).isEmpty())
        meanwhile = {}
        DraftUploader(acct, store, server, log = { logged += it }, clock = { now }).round()
        assertEquals(listOf("create"), calls)
        assertEquals(1, copies.size)
    }

    @Test
    fun `a draft discarded while the one made elsewhere it was opened from is being adopted leaves that one listed`() {
        val made = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "From the web", "message-id" to "<web-1@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        val message = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", subject = "From the web", html = "<p>v1</p>", modifiedAt = now, adopt = message.id))
        adoptAs = CopyHandle("r-web", "m-web", "<web-1@mail.gmail.com>")
        meanwhile = { store.removeDraft(id, DraftTombstoneNode.DISCARDED, 1) }
        uploader.round()
        assertEquals(listOf("adopt"), calls)
        // Not adopted: the server's draft is still its own, and listed.
        assertEquals(1, store.threads(acct, Place.DRAFTS, 10, null).size)
    }

    @Test
    fun `signed out of the account a draft's copy moves from while it is removed there, the copy made in the new one stays linked`() {
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        val second = DraftUploader(other, store, server, log = { logged += it }, clock = { now })
        save(1, open = false)
        uploader.round()
        save(2, open = false, account = other)
        // While the old account removes its copy: it is signed out, and the new one makes its copy.
        meanwhile = {
            meanwhile = {}
            uploader.close()
            store.removeAccount(acct)
            second.round()
        }
        uploader.round()
        assertEquals(listOf("create", "remove", "create"), calls)
        assertEquals("c2", copy(other)!!.serverId)
        // Still linked: no second copy.
        second.round()
        assertEquals(listOf("create", "remove", "create"), calls)
    }

    private val other = Ids.account("other@example.com")

    /** A second account signed in, with its own uploader. */
    private fun second(): DraftUploader {
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        return DraftUploader(other, store, server, log = { logged += it }, clock = { now })
    }

    /** While a call for the account is out: the draft's From is changed, the account signed out, the new one's copy made. */
    private fun movesAndSignsOut(second: DraftUploader): () -> Unit = {
        meanwhile = {}
        whileAsked = {}
        save(store.draft(id)!!.rev + 1, open = false, account = other)
        uploader.close()
        store.removeAccount(acct)
        second.round()
    }

    @Test
    fun `signed out while a copy is being made of a draft moved to another account, the copy made there stays linked`() {
        val second = second()
        save(1, open = false)
        meanwhile = movesAndSignsOut(second)
        uploader.round()
        assertEquals(2L, copy(other)!!.rev)
        // Its next revision still goes to the account it is in, in place.
        save(3, open = false, account = other)
        second.round()
        assertEquals(listOf("create", "create", "replace"), calls)
        assertEquals(3L, copy(other)!!.rev)
    }

    @Test
    fun `signed out while a copy is being looked at, of a draft moved to another account, makes no copy and keeps the one made there`() {
        val second = second()
        save(1, open = false)
        uploader.round()
        copies.clear()
        save(2, open = false)
        whileAsked = movesAndSignsOut(second)
        uploader.round()
        assertEquals(listOf("create", "create"), calls)
        assertEquals("c2", copy(other)!!.serverId)
        assertEquals(setOf("c2"), copies.keys)
    }

    @Test
    fun `signed out while an unchanged draft's copy is checked, of one moved to another account, the copy made there stays linked`() {
        val second = second()
        save(1, open = false)
        uploader.round()
        copies.clear()
        now += 5 * 60_000
        whileAsked = movesAndSignsOut(second)
        uploader.round()
        assertEquals("c2", copy(other)!!.serverId)
    }

    @Test
    fun `a draft discarded while its missing copy is looked for isn't copied again`() {
        save(1, open = false)
        uploader.round()
        copies.clear()
        save(2, open = false)
        whileAsked = { store.removeDraft(id, DraftTombstoneNode.DISCARDED, 2) }
        uploader.round()
        assertEquals(listOf("create"), calls)
        assertTrue(copies.isEmpty())
    }

    @Test
    fun `a draft moved to another account and back while this one was busy ends with one copy, here`() {
        val second = second()
        val busy = "d0000000-0000-4000-8000-000000000002"
        save(1, open = false)
        store.saveDraftIfNewer(DraftNode(id = busy, rev = 1, account = acct, kind = "new", route = "new", html = "<p>first</p>", open = false, modifiedAt = now + 1))
        meanwhile = {
            meanwhile = {}
            save(2, open = false, account = other)
            second.round()
            save(3, open = false)
        }
        uploader.round()
        second.round()
        uploader.round()
        assertEquals(null, copy(other))
        assertEquals(3L, copy()!!.rev)
        // One copy of each draft.
        assertEquals(2, copies.size)
    }

    @Test
    fun `a draft made elsewhere with a Bcc is adopted only by one that still goes to each of them, in any field (#254)`() {
        val made = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "tess@example.org", "subject" to "From the web", "message-id" to "<web-1@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        val message = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
        adoptAs = CopyHandle("r-web", "m-web", "<web-1@mail.gmail.com>")
        copies["r-web"] = "From the web"
        bccAs = { listOf(org.liberationdata.mail.gmail.Address("Boss@Example.com", "The Boss"), org.liberationdata.mail.gmail.Address("ana@example.com", null)) }
        // Bcc to one of them only: not adopted, a copy of its own.
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.org", bcc = "boss@example.com", subject = "From the web", html = "<p>v1</p>", modifiedAt = now, adopt = message.id))
        now += 20_000
        uploader.round()
        assertEquals(listOf("create"), calls)
        assertEquals(1, bccAsked)
        assertEquals(1, store.threads(acct, Place.DRAFTS, 10, null).size)
        // Another opened from it, still going to both (one moved to Cc, in another case): adopted.
        val other = "d0000000-0000-4000-8000-000000000099"
        calls.clear()
        store.saveDraftIfNewer(DraftNode(id = other, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.org", cc = "ANA@example.com", bcc = "boss@example.com", subject = "From the web", html = "<p>v1</p>", modifiedAt = now, adopt = message.id))
        now += 20_000
        uploader.round()
        assertEquals(listOf("adopt", "replace"), calls)
        assertEquals("r-web", store.draftCopy(other, acct)!!.serverId)
    }

    @Test
    fun `a draft made elsewhere whose Bcc can't be read now is neither adopted nor copied, and is tried again (#254)`() {
        val made = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "tess@example.org", "subject" to "From the web", "message-id" to "<web-1@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        val message = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
        adoptAs = CopyHandle("r-web", "m-web", "<web-1@mail.gmail.com>")
        copies["r-web"] = "From the web"
        bccAs = { throw java.io.IOException("no answer") }
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.org", subject = "From the web", html = "<p>v1</p>", modifiedAt = now, adopt = message.id))
        now += 20_000
        runCatching { uploader.round() }
        assertEquals(emptyList(), calls)
        assertNull(copy())
        bccAs = { emptyList() }
        now += 60_000
        uploader.round(all = true)
        assertEquals(listOf("adopt", "replace"), calls)
        assertEquals("r-web", copy()!!.serverId)
    }

    @Test
    fun `a draft whose Compose hasn't read the Bcc of the one it was opened from is neither adopted nor copied until it has (#254)`() {
        val made = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "tess@example.org", "subject" to "From the web", "message-id" to "<web-1@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        val message = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
        adoptAs = CopyHandle("r-web", "m-web", "<web-1@mail.gmail.com>")
        copies["r-web"] = "From the web"
        bccAs = { listOf(org.liberationdata.mail.gmail.Address("boss@example.com", null)) }
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.org", subject = "From the web", html = "<p>v1</p>", modifiedAt = now, adopt = message.id, bccFrom = message.id))
        now += 60_000
        uploader.round()
        uploader.round(all = true)
        assertEquals(emptyList(), calls)
        assertEquals(0, bccAsked)
        assertNull(copy())
        // Read, the Bcc kept: adopted.
        store.saveDraftIfNewer(DraftNode(id = id, rev = 2, account = acct, kind = "new", route = "new", to = "tess@example.org", bcc = "boss@example.com", subject = "From the web", html = "<p>v1</p>", modifiedAt = now, adopt = message.id, bccFrom = ""))
        now += 20_000
        uploader.round()
        assertEquals(listOf("adopt", "replace"), calls)
        assertEquals("r-web", copy()!!.serverId)
    }

    @Test
    fun `a draft whose one made elsewhere has gone is copied though Compose never read its Bcc (#254)`() {
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.org", subject = "From the web", html = "<p>v1</p>", modifiedAt = now, adopt = Ids.message(acct, "gone"), bccFrom = Ids.message(acct, "gone")))
        now += 20_000
        uploader.round()
        assertEquals(listOf("create"), calls)
    }

    @Test
    fun `a draft made elsewhere isn't adopted by one that drops its recipient while it is being adopted`() {
        val made = GmailMessage("m-web", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "tess@example.org", "subject" to "From the web", "message-id" to "<web-1@mail.gmail.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        val message = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
        fun edit(rev: Long, to: String) = store.saveDraftIfNewer(DraftNode(id = id, rev = rev, account = acct, kind = "new", route = "new", to = to, subject = "From the web", html = "<p>v$rev</p>", modifiedAt = now, adopt = message.id))
        edit(1, "tess@example.org")
        adoptAs = CopyHandle("r-web", "m-web", "<web-1@mail.gmail.com>")
        meanwhile = { edit(2, "") }
        uploader.round()
        assertEquals(listOf("adopt"), calls)
        assertEquals(null, copy()!!.messageId)
        assertEquals(1, store.threads(acct, Place.DRAFTS, 10, null).size)
    }

    @Test
    fun `a reply begun elsewhere, changed here offline or with the sign-in refused, is still the one draft after quitting and starting again`() {
        fun mail(id: String, label: String, vararg headers: Pair<String, String>) = GmailMessage(id, "gt-tess", listOf(label), "s", 1000, 100, "text/plain", mapOf("subject" to "Re: Lunch") + headers)
        store.saveFetched(acct, listOf(
            mail("m-in", "INBOX", "from" to "tess@example.org", "message-id" to "<in@example.org>"),
            mail("m-phone", "DRAFT", "from" to "me@example.com", "message-id" to "<phone@mail.gmail.com>", "in-reply-to" to "<in@example.org>"),
        ).map { Mapping.parse(acct, it) })
        val phone = store.messages(listOf(Ids.message(acct, "m-phone"))).single().also { store.readForTest(it, acct) }
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "reply", route = "reply:t", inReplyTo = Ids.message(acct, "m-in"), subject = "Re: Lunch", html = "<p>v1</p>", open = false, modifiedAt = now, adopt = phone.id))
        copies["r-phone"] = "From the phone"
        adoptAs = CopyHandle("r-phone", "m-phone", "<phone@mail.gmail.com>")
        for (e in listOf(java.io.IOException("offline"), DraftSignInRefused("no"))) {
            failWith = e
            meanwhile = { throw e }
            // Quitting: everything is uploaded, due or not.
            DraftUploader(acct, store, server, log = { logged += it }, clock = { now }).round(all = true)
            assertEquals(null, copy())
        }
        failWith = null
        meanwhile = {}
        uploader.round()
        assertEquals(listOf("adopt", "adopt", "adopt", "replace"), calls)
        assertEquals(setOf("r-phone"), copies.keys)
    }

    @Test
    fun `a removal made as its account signs out doesn't forget the copy to remove in another account since`() {
        val second = second()
        save(1, open = false)
        uploader.round()
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, 1)
        meanwhile = {
            meanwhile = {}
            uploader.close()
            store.removeAccount(acct)
            // Undone from the other account, copied there, and discarded again.
            save(2, open = false, account = other)
            second.round()
            store.removeDraft(id, DraftTombstoneNode.DISCARDED, 2)
        }
        uploader.round()
        assertEquals(listOf(id), store.draftCopiesIn(other).map { it.draftId })
        second.round()
        assertTrue(copies.isEmpty())
    }

    @Test
    fun `a draft discarded while its copy is being made has it removed, and one undone while it is removed has a new one made`() {
        save(1, open = false)
        meanwhile = { store.removeDraft(id, DraftTombstoneNode.DISCARDED, 1) }
        uploader.round()
        assertEquals(setOf("c1"), copies.keys)
        meanwhile = { meanwhile = {}; save(2, open = false) }
        uploader.round()
        assertEquals(null, copy())
        uploader.round()
        assertEquals(listOf("create", "remove", "create"), calls)
        assertEquals(setOf("c2"), copies.keys)
        assertEquals(2L, copy()!!.rev)
    }

    @Test
    fun `a draft changed here as its copy is found sent elsewhere is kept, and copied anew`() {
        save(1, open = false)
        uploader.round()
        copies.clear()
        goneAs = CopyState.SENT
        now += 5 * 60_000
        whileAsked = { whileAsked = {}; save(2, open = false) }
        uploader.round()
        assertEquals("<p>v2</p>", store.draft(id)!!.html)
        uploader.round()
        assertEquals(listOf("create", "create"), calls)
        assertEquals(2L, copy()!!.rev)
    }

    @Test
    fun `a draft with a recipient half typed stays when its copy is changed elsewhere, with a new copy, and goes when that was sent (#341)`() {
        val fields = listOf<(DraftNode) -> DraftNode>({ it.copy(to = "tess@example.com, Be") }, { it.copy(cc = "Be") }, { it.copy(bcc = "be@") })
        for ((i, typed) in fields.withIndex()) {
            save(10L * i + 1, open = false)
            store.saveDraftIfNewer(typed(store.draft(id)!!.copy(rev = 10L * i + 2)))
            uploader.round()
            val before = copy()!!
            copies.remove(before.serverId)
            goneAs = CopyState.CHANGED
            now += 10 * 60_000
            uploader.round()
            assertEquals(10L * i + 2, store.draft(id)?.rev)
            // A copy of its own, not only once it changes again.
            uploader.round()
            assertTrue(copy()!!.serverId in copies)
            assertTrue(copy()!!.messageId != before.messageId)
            val made = calls.size
            now += 10 * 60_000
            uploader.round()
            assertEquals(made, calls.size)
        }
        copies.clear()
        goneAs = CopyState.SENT
        now += 10 * 60_000
        uploader.round()
        assertNull(store.draft(id))
    }

    @Test
    fun `a draft kept for a recipient half typed is copied again at once, not at the next check (#341)`() {
        save(1, open = false)
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, to = "Be"))
        uploader.round()
        copies.clear()
        goneAs = CopyState.CHANGED
        now += 10 * 60_000
        assertEquals(now, uploader.round())
        assertTrue(uploader.round() > now)
        assertEquals(listOf("create", "create"), calls)
    }

    @Test
    fun `running, a draft kept for a recipient half typed whose new copy can't be made waits for its retry (#341)`() {
        save(1, open = false)
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, to = "Be"))
        uploader.round()
        copies.clear()
        goneAs = CopyState.CHANGED
        failWith = IOException("offline")
        val running = DraftUploader(acct, store, server, log = { logged += it }, clock = { now }).start()
        try {
            // Its first round checks; the one after, at once and not woken, copies.
            val until = System.nanoTime() + 10_000_000_000
            while (logged.isEmpty() && System.nanoTime() < until) Thread.sleep(10)
            Thread.sleep(200)
            assertEquals(listOf("create", "create"), calls)
            assertEquals(2L, store.draft(id)?.rev)
        } finally {
            running.close()
        }
    }

    @Test
    fun `a draft whose recipients are all whole goes when its copy is changed elsewhere`() {
        save(1, open = false)
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, to = "Tess <tess@example.com>; ben@example.com, "))
        uploader.round()
        copies.clear()
        goneAs = CopyState.CHANGED
        now += 10 * 60_000
        uploader.round()
        assertNull(store.draft(id))
    }

    @Test
    fun `the log says what a draft finished elsewhere kept the store for, not the helper it went through (#815)`() {
        val lines = mutableListOf<String>()
        MailStore(dir.resolve("timed.db"), writeTimes = WriteTimes({ lines += it }, slowNanos = 0)).use { timed ->
            timed.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
            timed.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", subject = "Plans", html = "<p>v1</p>", open = false, modifiedAt = now))
            val up = DraftUploader(acct, timed, server, log = { logged += it }, clock = { now })
            up.round()
            copies.clear()
            goneAs = CopyState.SENT
            now += 10 * 60_000
            up.round()
            assertNull(timed.draft(id))
        }
        assertTrue(lines.any { Regex("""> DraftUploader\.finishedElsewhere:\d+ held the store""").containsMatchIn(it) }, "$lines")
    }

    @Test
    fun `a discarded draft found sent elsewhere as its copy is removed is noted, with what went, for an Undo`() {
        for ((gone, noted) in listOf(CopyState.SENT to true, CopyState.MISSING to false)) {
            val rev = (store.draftTombstone(id)?.rev ?: 0) + 1
            val says = save(rev, open = false).says()
            uploader.round()
            copies.clear()
            goneAs = gone
            store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev)
            uploader.round()
            assertEquals(null, copy())
            assertEquals(says.takeIf { noted }, store.draftTombstone(id)!!.sentElsewhere)
        }
    }

    @Test
    fun `a draft that goes from here, its copy found sent elsewhere, is noted with what went, for a Delete and Undo in a list not yet told`() {
        for ((gone, noted) in listOf(CopyState.SENT to true, CopyState.CHANGED to false)) {
            val rev = (store.draftTombstone(id)?.rev ?: 0) + 1
            val says = save(rev, open = false).says()
            uploader.round()
            copies.clear()
            goneAs = gone
            now += 5 * 60_000
            uploader.round()
            assertEquals(null, store.draft(id))
            store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev)
            assertEquals(says.takeIf { noted }, store.draftTombstone(id)!!.sentElsewhere)
        }
    }

    @Test
    fun `a Discard undone before its copy could be looked at, the copy sent elsewhere, goes again unless its words changed`() {
        fun undo(rev: Long, words: String) = store.saveDraftIfNewer(DraftNode(id = id, rev = rev, account = acct, kind = "new", route = "new", subject = "Secret plans", html = words, open = false, modifiedAt = now))
        goneAs = CopyState.SENT
        undo(1, "<p>Friday</p>")
        uploader.round()
        copies.clear()
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, 1)
        undo(2, "<p>Friday</p>")
        uploader.round()
        assertEquals(null, store.draft(id))
        assertEquals(listOf("create"), calls)
        undo(3, "<p>Friday</p>")
        uploader.round()
        copies.clear()
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, 3)
        undo(4, "<p>Saturday</p>")
        uploader.round()
        assertEquals("<p>Saturday</p>", store.draft(id)!!.html)
        assertEquals(1, copies.size)
    }

    @Test
    fun `a draft with files isn't copied, the copy it had is removed, and it is copied again once they are gone`() {
        fun save(rev: Long, vararg files: String) = store.saveDraftIfNewer(
            DraftNode(id = id, rev = rev, account = acct, kind = "new", route = "new", html = "<p>v$rev</p>", attachments = files.toList(), open = false, modifiedAt = now),
        )
        save(1)
        uploader.round()
        assertEquals(listOf("create"), calls)
        save(2, "f1")
        uploader.round()
        assertTrue(copies.isEmpty())
        assertEquals(null, copy()!!.messageId)
        uploader.round(all = true)
        assertEquals(listOf("create", "remove"), calls)
        assertEquals(listOf("f1"), store.draft(id)!!.attachments)
        save(3)
        uploader.round()
        assertTrue("PHA+djM8L3A+" in copies.values.single())
        assertEquals(listOf("create", "remove", "create"), calls)
    }

    @Test
    fun `a draft made elsewhere, given files here, is taken and its copy removed, and not looked for again`() {
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("web1", "gt-web", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "Plans")))))
        val web = store.messages(listOf(Ids.message(acct, "web1"))).single()
        store.readForTest(web, acct)
        copies["web"] = "theirs"
        adoptAs = CopyHandle("web", "web1", "<web@example.com>")
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", attachments = listOf("f1"), adopt = web.id, open = false, modifiedAt = now))
        assertEquals(now, uploader.round(), "the copy it took goes at once")
        repeat(2) { uploader.round() }
        assertEquals(listOf("adopt", "remove"), calls)
        assertTrue(copies.isEmpty())
    }

    // ---- with files (#157) ------------------------------------------------------------------------------------------

    private var limit: Long? = 0

    /** File [name] as attached: recorded, and on the disk. */
    private fun file(name: String, bytes: Int) {
        val content = ByteArray(bytes) { (it % 251).toByte() }
        val path = dir.resolve(name)
        Files.write(path, content)
        store.saveOutgoing(org.liberationdata.mail.store.OutgoingFileNode(id = name, name = name, type = "application/pdf", size = bytes.toLong(), sha256 = java.security.MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }, at = now))
    }

    /** Run as the files are read to be sent: what happens here meanwhile. */
    private var asRead: () -> Unit = {}

    private val filing = DraftUploader(acct, store, server, log = { logged += it }, clock = { now }, lookWaitMillis = 50, filesOf = { ids ->
        asRead()
        store.outgoing(ids).map { org.liberationdata.mail.gmail.OutgoingFile(it.name, it.type, null, it.size, it.sha256, dir.resolve(it.id)) }
    })

    private fun saveWith(rev: Long, vararg files: String, open: Boolean = false, words: String = "v$rev", to: String = "") = store.saveDraftIfNewer(
        DraftNode(id = id, rev = rev, account = acct, kind = "new", route = "new", to = to, html = "<p>$words</p>", attachments = files.toList(), open = open, modifiedAt = now),
    )

    @Test
    fun `a copy carries its draft's files, sent again only once the words or the files change`() {
        limit = 10_000
        file("plan.pdf", 100)
        file("map.pdf", 200)
        saveWith(1, "plan.pdf")
        filing.round()
        assertEquals(listOf("create"), calls)
        assertTrue("filename=\"plan.pdf\"" in copies.values.single())
        // Opened and closed again: a newer revision that says the same.
        saveWith(2, "plan.pdf", words = "v1")
        filing.round()
        assertEquals(listOf("create"), calls)
        assertEquals(2, copy()!!.rev)
        saveWith(3, "plan.pdf", "map.pdf", words = "v1")
        filing.round()
        saveWith(4, "plan.pdf", "map.pdf", words = "v4")
        filing.round()
        assertEquals(listOf("create", "replace", "replace"), calls)
        assertTrue("filename=\"map.pdf\"" in copies.values.single())
        assertEquals(null, filing.keptHere(store.draft(id)!!))
    }

    @Test
    fun `large files aren't sent at each pause in typing, but after two minutes of quiet, ten at most, or once the window closes`() {
        limit = null
        file("film.mp4", 1024 * 1024)
        saveWith(1, "film.mp4", open = true)
        filing.round()
        now += 60_000
        filing.round()
        assertEquals(emptyList(), calls)
        now += 60_000
        filing.round()
        assertEquals(listOf("create"), calls)
        // Typing on: ten minutes at most.
        val from = now
        var rev = 2L
        while (calls.size == 1) {
            saveWith(rev++, "film.mp4", open = true)
            filing.round()
            now += 30_000
        }
        assertEquals(10 * 60_000L, now - 30_000 - from)
        saveWith(rev, "film.mp4", open = false)
        filing.round()
        assertEquals(listOf("create", "replace", "replace"), calls)
    }

    @Test
    fun `files over what the account's Drafts take aren't sent, its copy goes, and that is said until they fit`() {
        limit = 1000
        file("plan.pdf", 100)
        file("large.pdf", 950)
        saveWith(1, "plan.pdf")
        filing.round()
        saveWith(2, "plan.pdf", "large.pdf")
        repeat(3) { filing.round(all = it == 2) }
        assertEquals(listOf("create", "remove"), calls)
        assertTrue(copies.isEmpty())
        assertEquals("Kept on this computer only: too large for Gmail’s Drafts", filing.keptHere(store.draft(id)!!))
        saveWith(3, "large.pdf")
        filing.round()
        assertEquals(listOf("create", "remove", "create"), calls)
        assertEquals(null, filing.keptHere(store.draft(id)!!))
    }

    @Test
    fun `a server that turns one down for its size isn't asked again with the same files, and is with others`() {
        limit = null
        file("large.pdf", 100)
        file("small.pdf", 10)
        failWith = CopyTooLarge()
        saveWith(1, "large.pdf")
        filing.round()
        repeat(3) {
            now += 24 * 60 * 60_000L
            saveWith(2L + it, "large.pdf")
            filing.round(all = true)
        }
        assertEquals(1, calls.count { it == "create" })
        assertEquals("Kept on this computer only: too large for Gmail’s Drafts", filing.keptHere(store.draft(id)!!))
        failWith = null
        saveWith(9, "small.pdf")
        filing.round()
        assertEquals(1, copies.size)
        assertEquals(null, filing.keptHere(store.draft(id)!!))
    }

    @Test
    fun `large files that couldn't be sent are tried again after ten minutes, then twice as long each time`() {
        limit = null
        file("film.mp4", 1024 * 1024)
        failWith = java.io.IOException("away")
        saveWith(1, "film.mp4")
        filing.round()
        now += 9 * 60_000
        filing.round()
        assertEquals(1, calls.size)
        now += 60_000
        filing.round()
        assertEquals(2, calls.size)
        now += 19 * 60_000
        filing.round()
        assertEquals(2, calls.size)
        now += 60_000
        filing.round()
        assertEquals(3, calls.size)
    }

    @Test
    fun `a file taken off while the server turns the copy down isn't what was turned down`() {
        limit = null
        file("large.pdf", 100)
        file("small.pdf", 10)
        failWith = CopyTooLarge()
        saveWith(1, "small.pdf", "large.pdf")
        asRead = { asRead = {}; saveWith(2, "small.pdf") }
        filing.round()
        failWith = null
        assertNull(filing.keptHere(store.draft(id)!!))
        repeat(2) { filing.round() }
        assertTrue("small.pdf" in copies.values.single())
    }

    @Test
    fun `large files that couldn't be sent in a copy's place wait as long, whatever is checked meanwhile`() {
        limit = null
        file("film.mp4", 1024 * 1024)
        saveWith(1, "film.mp4")
        filing.round()
        failWith = java.io.IOException("away")
        saveWith(2, "film.mp4")
        val from = now
        val at = mutableListOf<Long>()
        while (now - from <= 80 * 60_000) {
            val before = calls.size
            filing.round()
            if (calls.size > before) at += (now - from) / 60_000
            now += 60_000
        }
        assertEquals(listOf(0L, 10L, 30L, 70L), at)
    }

    @Test
    fun `once the large files are taken off, the draft doesn't wait as long as they would`() {
        limit = null
        file("film.mp4", 1024 * 1024)
        failWith = java.io.IOException("away")
        saveWith(1, "film.mp4")
        repeat(4) {
            filing.round()
            now += 24 * 60 * 60_000L
        }
        filing.round()
        failWith = null
        saveWith(2)
        filing.round()
        assertEquals(1, copies.size)
    }

    @Test
    fun `a draft discarded or sent while its large files wait for another try, its copy goes at once`() {
        limit = null
        file("film.mp4", 1024 * 1024)
        saveWith(1)
        filing.round()
        failWith = java.io.IOException("away")
        saveWith(2, "film.mp4")
        repeat(4) {
            filing.round()
            now += 24 * 60 * 60_000L
        }
        filing.round()
        store.removeDraft(id, DraftTombstoneNode.SENT)
        now += 1_000
        filing.round()
        assertTrue(copies.isEmpty())
        assertNull(copy())
    }

    @Test
    fun `failures before a large file is sent, offline say, are tried again as any draft's`() {
        limit = null
        file("film.mp4", 1024 * 1024)
        saveWith(1, "film.mp4")
        filing.round()
        // Not reached at each check, an hour long.
        whileAsked = { throw java.io.IOException("away") }
        repeat(12) {
            now += 5 * 60_000
            filing.round()
        }
        saveWith(2, "film.mp4")
        now += 10 * 60_000
        filing.round()
        whileAsked = {}
        now += 10 * 60_000
        filing.round()
        assertEquals(listOf("create", "replace"), calls)
    }

    @Test
    fun `large files written offline go soon after the connection is back, however long it was away`() {
        limit = null
        file("film.mp4", 1024 * 1024)
        failWith = java.net.ConnectException("offline")
        saveWith(1, "film.mp4")
        repeat(5 * 60) {
            filing.round()
            now += 60_000
        }
        failWith = null
        repeat(10) {
            filing.round()
            now += 60_000
        }
        assertEquals(1, copies.size)
    }

    @Test
    fun `a draft with large files goes after the others, so quitting has time for those`() {
        limit = null
        file("film.mp4", 1024 * 1024)
        saveWith(1, "film.mp4", words = "film")
        store.saveDraftIfNewer(DraftNode(id = "f0000000-0000-4000-8000-000000000002", rev = 1, account = acct, kind = "new", route = "new", html = "<p>words</p>", open = false, modifiedAt = now - 1))
        store.saveDraftIfNewer(DraftNode(id = "a0000000-0000-4000-8000-000000000003", rev = 1, account = acct, kind = "new", route = "new", html = "<p>words</p>", open = false, modifiedAt = now + 1))
        filing.round(all = true)
        assertEquals(listOf(false, false, true), copies.values.map { "film.mp4" in it })
    }

    @Test
    fun `while an upload holds the drafts for minutes, one made elsewhere still gives its Bcc, and is said to be as opened if it is`() {
        val m = elsewheres()
        val lock = ServerDraftLocks.of(acct)
        val held = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val upload = Thread { lock.lock(); held.countDown(); done.await(); lock.unlock() }.apply { isDaemon = true; start() }
        held.await()
        try {
            assertEquals(emptyList(), java.util.concurrent.CompletableFuture.supplyAsync { filing.bccOf(m) }.get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(filing.asOpened(id, m.id).same)
            // Anything else may be the upload's own doing.
            adoptAs = null
            assertFailsWith<IOException> { filing.asOpened(id, m.id) }
            // Taken over: its copy says it.
            store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", html = "<p>v1</p>", modifiedAt = now, adopt = m.id, adopted = DraftNode.TAKEN))
            store.saveDraftCopy(DraftCopyNode(DraftCopyNode.idOf(id, acct), id, acct, "<w1@example.com>", serverId = "w1"))
            assertTrue(filing.asOpened(id, m.id).same)
            copies.clear()
            assertFailsWith<IOException> { filing.asOpened(id, m.id) }
        } finally {
            done.countDown()
            upload.join()
        }
    }

    @Test
    fun `a file no longer as it was attached, the copy isn't made without it`() {
        limit = null
        val broken = DraftUploader(acct, store, server, log = { logged += it }, clock = { now }, filesOf = { throw org.liberationdata.mail.gmail.SendRefusedException("gone") })
        saveWith(1, "gone.pdf")
        broken.round()
        assertTrue(copies.isEmpty())
        assertNotNull(store.draft(id))
    }

    @Test
    fun `a copy with files changed on another device is left there, and the draft here goes, as the other's opens with its files`() {
        limit = null
        file("plan.pdf", 100)
        saveWith(1, "plan.pdf")
        filing.round()
        copies.clear()
        goneAs = CopyState.CHANGED
        now += 5 * 60_000
        filing.round()
        filing.round()
        assertNull(store.draft(id))
        assertEquals(listOf("create"), calls)
    }

    /** A draft made elsewhere with files [names], on the server as `w1`; [inline]: a picture its text shows, too. */
    private fun withFiles(vararg names: String, inline: Boolean = false, type: String = "multipart/mixed", html: Boolean = false, textApart: Boolean? = false): MessageNode {
        val made = GmailMessage("w1", "gt-w1", listOf("DRAFT"), "s", 1000, 100, type, mapOf("from" to "me@example.com", "to" to "tess@example.com", "subject" to "From the web", "message-id" to "<w1@example.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        copies["w1"] = "Message-ID: <w1@example.com>"
        adoptAs = CopyHandle("w1", null, "<w1@example.com>")
        val m = store.messages(listOf(Ids.message(acct, "w1"))).single()
        val files = names.map { org.liberationdata.mail.store.AttachmentNode(id = "${m.id}:$it", messageId = m.id, threadId = m.threadId, account = acct, name = it, mimeType = "application/pdf", size = 100, inline = false, listed = true) } +
            listOfNotNull(if (inline) org.liberationdata.mail.store.AttachmentNode(id = "${m.id}:logo", messageId = m.id, threadId = m.threadId, account = acct, name = "logo.png", mimeType = "image/png", size = 100, inline = true, listed = false) else null)
        store.saveContent(listOf(MailStore.Content(m.id, m.threadId, BodyNode(m.id, m.threadId, acct, 1000, m.subject, "me", "Hi", true, htmlFile = if (html) "w1.html" else null, textApart = textApart), files)))
        return store.messages(listOf(m.id)).single()
    }

    private fun openedWith(m: MessageNode, rev: Long, vararg files: String, took: Boolean? = true) = store.saveDraftIfNewer(
        DraftNode(id = id, rev = rev, account = acct, kind = "new", route = "new", to = "tess@example.com", html = "<p>v$rev</p>", attachments = files.toList(), open = false, modifiedAt = now, adopt = m.id, bccFrom = "", tookFiles = took),
    )

    @Test
    fun `a draft made elsewhere with files is taken over once they are all on the one here, and its copy has them (#157)`() {
        limit = 10_000
        file("plan.pdf", 100)
        val m = withFiles("plan.pdf", "map.pdf")
        openedWith(m, 1, "plan.pdf", "received:${m.id}:map.pdf")
        repeat(2) { filing.round(all = true) }
        assertEquals(emptyList(), calls, "taken over, its message would go from here, and the file still to come with it")
        assertEquals(1, store.messages(listOf(m.id)).size)
        file("map.pdf", 200)
        openedWith(m, 2, "plan.pdf", "map.pdf")
        filing.round()
        assertEquals(listOf("adopt", "replace"), calls)
        assertTrue(listOf("plan.pdf", "map.pdf").all { "filename=\"$it\"" in copies.values.single() })
        assertTrue(store.messages(listOf(m.id)).isEmpty())
        assertEquals(DraftNode.TAKEN, store.draft(id)!!.adopted)
    }

    @Test
    fun `a draft made elsewhere that goes while a file of it is still to come leaves the one here a draft of its own, copied once that file is off it (#157)`() {
        limit = 10_000
        val m = withFiles("plan.pdf")
        openedWith(m, 1, "received:${m.id}:plan.pdf")
        filing.round(all = true)
        store.deleteMessages(listOf(m.id))
        copies.clear()
        repeat(2) { filing.round(all = true) }
        assertEquals(emptyList(), calls)
        assertEquals(DraftNode.LEFT, store.draft(id)!!.adopted)
        openedWith(m, 2)
        filing.round()
        assertEquals(listOf("create"), calls)
    }

    @Test
    fun `a draft made elsewhere with files is left there when it has words its HTML doesn't show, or may have (#157)`() {
        limit = 10_000
        file("plan.pdf", 100)
        // Null first: saved over what was noted, it leaves that as it is.
        for ((n, apart) in listOf(null, true, false).withIndex()) {
            val m = withFiles("plan.pdf", html = true, textApart = apart)
            openedWith(m, n + 1L, "plan.pdf")
            filing.round()
            assertEquals(if (apart == false) DraftNode.TAKEN else DraftNode.LEFT, store.draft(id)!!.adopted, "$apart")
            assertEquals(apart != false, store.messages(listOf(m.id)).isNotEmpty(), "$apart")
            store.draftCopy(id, acct)?.let { store.updateDraftCopy(it) { null } }
            calls.clear()
        }
    }

    @Test
    fun `one without files is left there too when it has words its HTML doesn't show (#157)`() {
        // Null first: saved over what was noted, it leaves that as it is.
        for ((n, apart) in listOf(null, true, false).withIndex()) {
            val m = withFiles(type = "multipart/alternative", html = true, textApart = apart)
            openedWith(m, n + 1L, took = null)
            filing.round()
            assertEquals(apart != true, "adopt" in calls, "$apart")
            assertEquals(apart == true, store.messages(listOf(m.id)).isNotEmpty(), "$apart")
            calls.clear()
            store.draftCopy(id, acct)?.let { store.updateDraftCopy(it) { null } }
        }
    }

    @Test
    fun `a draft with a file among its words, as Apple Mail writes it, is taken over with it (#157)`() {
        limit = 10_000
        file("plan.pdf", 100)
        openedWith(withFiles("plan.pdf", type = "multipart/alternative", html = true), 1, "plan.pdf")
        filing.round()
        assertEquals(listOf("adopt", "replace"), calls)
        assertTrue("filename=\"plan.pdf\"" in copies.values.single())
    }

    @Test
    fun `a file the person took off a draft made elsewhere doesn't keep it from being taken over (#157)`() {
        limit = 10_000
        val m = withFiles("plan.pdf")
        openedWith(m, 1)
        filing.round()
        assertEquals(listOf("adopt", "replace"), calls)
        assertFalse("filename" in copies.values.single())
    }

    @Test
    fun `a draft made elsewhere is left there when the one here never had its files, can't be copied with them, or it shows a picture (#157)`() {
        limit = 10_000
        file("plan.pdf", 100)
        openedWith(withFiles("plan.pdf"), 1, took = null)
        filing.round()
        assertEquals(DraftNode.LEFT, store.draft(id)!!.adopted)
        assertTrue("w1" in copies)
        for ((case, m) in listOf("picture" to { withFiles("plan.pdf", inline = true) }, "related" to { withFiles("plan.pdf", type = "multipart/related") }, "no room" to { limit = 50; withFiles("plan.pdf") })) {
            store.removeDraft(id, DraftTombstoneNode.DISCARDED)
            store.draftCopy(id, acct)?.let { store.updateDraftCopy(it) { null } }
            openedWith(m(), 10, "plan.pdf")
            store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 11, adopted = null))
            filing.round()
            assertFalse("adopt" in calls, case)
            assertTrue("w1" in copies, case)
        }
    }

    @Test
    fun `a draft made elsewhere isn't taken over while a file taken from it is here no more, as it is fetched from there again (#157)`() {
        limit = 10_000
        val m = withFiles("plan.pdf")
        openedWith(m, 1, "plan.pdf")
        filing.round(all = true)
        assertEquals(emptyList(), calls)
        assertEquals(1, store.messages(listOf(m.id)).size)
        file("plan.pdf", 100)
        filing.round()
        assertEquals(listOf("adopt", "replace"), calls)
    }

    @Test
    fun `a file of a draft made elsewhere let go of, and fetched again, while the server is asked keeps it from being taken over until it has come (#157)`() {
        limit = 10_000
        file("plan.pdf", 100)
        val m = withFiles("plan.pdf")
        openedWith(m, 1, "plan.pdf")
        meanwhile = { openedWith(m, 2, "received:${m.id}:plan.pdf") }
        filing.round()
        meanwhile = {}
        filing.round(all = true)
        assertEquals(listOf("adopt"), calls)
        assertNull(copy(), "not settled: it is still to be taken over")
        assertEquals(1, store.messages(listOf(m.id)).size)
        openedWith(m, 3, "plan.pdf")
        filing.round()
        assertEquals(listOf("adopt", "adopt", "replace"), calls)
        assertEquals(DraftNode.TAKEN, store.draft(id)!!.adopted)
    }

    @Test
    fun `a draft made elsewhere, discarded before it was taken over and undone after a restart, is still taken over with its files (#157)`() {
        limit = 10_000
        file("plan.pdf", 100)
        val m = withFiles("plan.pdf")
        openedWith(m, 1, "received:${m.id}:plan.pdf")
        filing.round()
        store.removeDraft(id, DraftTombstoneNode.DISCARDED)
        filing.round()
        assertTrue("w1" in copies)
        // The page no longer says so: the service doesn't give it back.
        openedWith(m, 2, "plan.pdf", took = null)
        filing.round()
        assertEquals(listOf("adopt", "replace"), calls)
        assertEquals(DraftNode.TAKEN, store.draft(id)!!.adopted)
    }

    @Test
    fun `a draft made elsewhere goes on another account with its files, and is left where it was (#157)`() {
        limit = 10_000
        file("plan.pdf", 100)
        val other = "gmail:other@example.com"
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        val m = withFiles("plan.pdf")
        openedWith(m, 1, "received:${m.id}:plan.pdf")
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, account = other, attachments = listOf("plan.pdf")))
        val there = DraftUploader(other, store, server, log = { logged += it }, clock = { now }, filesOf = { ids -> store.outgoing(ids).map { org.liberationdata.mail.gmail.OutgoingFile(it.name, it.type, null, it.size, it.sha256, dir.resolve(it.id)) } })
        filing.round()
        there.round()
        assertEquals(listOf("create"), calls)
        assertTrue("w1" in copies)
        assertEquals(1, store.messages(listOf(m.id)).size)
        assertTrue("filename=\"plan.pdf\"" in copies.getValue(copy(other)!!.serverId!!))
    }

    @Test
    fun `where copies hold no files (Microsoft), a draft made elsewhere with files is left there, though they were all taken off here (#157)`() {
        limit = 0
        openedWith(withFiles("plan.pdf"), 1)
        filing.round()
        assertFalse("adopt" in calls, "replaced in place, it would keep the file the person took off")
        assertEquals(DraftNode.LEFT, store.draft(id)!!.adopted)
        assertTrue("w1" in copies)
    }

    @Test
    fun `a draft with a file that never came isn't copied without it, and is once it is taken off (#157)`() {
        limit = 10_000
        saveWith(1, "unfinished:plan.pdf")
        repeat(2) { filing.round(all = true) }
        assertEquals(emptyList(), calls)
        saveWith(2)
        filing.round()
        assertEquals(listOf("create"), calls)
    }

    @Test
    fun `a copy the sync brings before its new message id is known is listed once, as the draft here`() {
        save(1, open = false)
        uploader.round()
        save(2, open = false)
        replacedAs = "m-new"
        meanwhile = {
            store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m-new", "gt-new", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to "Secret plans")))))
            assertEquals(1, store.threads(acct, Place.DRAFTS, 10, null).size)
        }
        uploader.round()
        assertEquals("m-new", copy()!!.serverMessage)
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
    }

    // ---- before a send: is the draft made elsewhere still as it was opened (#347)? ----------------------------------

    /** A draft made elsewhere, as the sync stored it, on the server as `w1`. */
    private fun elsewheres(): MessageNode {
        val made = GmailMessage("w1", "gt-w1", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "tess@example.com", "subject" to "From the web", "message-id" to "<w1@example.com>"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, made)))
        copies["w1"] = "Message-ID: <w1@example.com>"
        adoptAs = CopyHandle("w1", null, "<w1@example.com>")
        return store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
    }

    private fun opened(m: MessageNode, rev: Long = 1) = store.saveDraftIfNewer(DraftNode(id = id, rev = rev, account = acct, kind = "new", route = "new", to = "tess@example.com", html = "<p>v$rev</p>", open = true, modifiedAt = now, adopt = m.id, bccFrom = ""))

    @Test
    fun `asked before a send, a draft made elsewhere not taken over yet is as opened only while its server has it so (#347)`() {
        val m = elsewheres()
        assertTrue(uploader.asOpened(id, m.id).same)
        adoptAs = null
        copies.clear()
        assertEquals(DraftUploader.Opened(false), uploader.asOpened(id, m.id))
        // Not kept, and its message gone from here (the sync put its newer version in its place): not the one opened.
        store.deleteMessages(listOf(m.id))
        assertEquals(DraftUploader.Opened(false), uploader.asOpened(id, m.id))
        // One not opened from another is nothing to ask about.
        assertTrue(uploader.asOpened(id, null).same)
    }

    @Test
    fun `asked before a send, one taken over is as opened though Mail changed it, and not once another device did (#347)`() = changedThere(byUploader = false)

    @Test
    fun `one taken over and changed on another device, found by the uploader, is said though it has a copy of its own since (#347)`() = changedThere(byUploader = true)

    private fun changedThere(byUploader: Boolean) {
        val m = elsewheres()
        fun kept(rev: Long) {
            opened(m, rev)
            now += 60_000
            uploader.round()
        }
        kept(1)
        assertEquals(DraftNode.TAKEN, store.draft(id)!!.adopted)
        assertTrue(uploader.asOpened(id, m.id).same)
        // Mail's own change to it is none.
        kept(2)
        assertTrue(uploader.asOpened(id, m.id).same)
        copies.clear()
        goneAs = CopyState.CHANGED
        if (byUploader) {
            kept(3)
            assertTrue(copy()!!.serverId in copies)
        }
        repeat(2) { assertEquals(false to true, uploader.asOpened(id, m.id).let { it.same to it.changed }) }
        // A save says nothing of it, and a Discard undone keeps it.
        opened(m, 4)
        store.removeDraft(id, DraftTombstoneNode.DISCARDED)
        opened(m, 5)
        assertFalse(uploader.asOpened(id, m.id).same)
    }

    @Test
    fun `given files, a draft taken over whose copy Mail removed is as opened still (#347)`() {
        val m = elsewheres()
        opened(m)
        now += 60_000
        uploader.round()
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, attachments = listOf("f1")))
        uploader.round()
        assertFalse("w1" in copies)
        assertTrue(uploader.asOpened(id, m.id).same)
    }

    /** What another device sent, as the sync brings it: under a Message-ID of its own (#179). */
    private fun sentThere(pid: String, at: Long = now) = store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage(pid, "t-$pid", listOf("SENT"), "s", at, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "tess@example.org", "subject" to "Secret plans", "message-id" to "<$pid@example.org>")))))

    @Test
    fun `sent from another device, then given files here its copy can't have, it is still asked about (#179)`() {
        save(1)
        uploader.round(all = true)
        now += 5 * 60_000
        copies.clear()
        sentThere("phone")
        // Its copy is no longer wanted, so it is let go of before Send could look at it.
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, attachments = listOf("f1")))
        uploader.round()
        assertNull(copy()!!.messageId)
        assertEquals(Ids.message(acct, "phone"), uploader.sentElsewhere(id)?.message)
    }

    /** The draft sent from another device after 5 minutes, then its From changed here to another account's, which is given (#434). */
    private fun sentThereThenMoved(brought: Boolean): DraftUploader {
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        save(1)
        uploader.round(all = true)
        now += 5 * 60_000
        copies.clear()
        if (brought) sentThere("phone")
        save(2, account = other)
        return DraftUploader(other, store, server, log = { logged += it }, clock = { now })
    }

    @Test
    fun `sent from another device, then its From changed here, it is asked about, its copy looked at at Send (#434)`() {
        val second = sentThereThenMoved(brought = true)
        // The account it goes from now knows nothing of it.
        assertNull(second.sentElsewhere(id))
        assertEquals(Ids.message(acct, "phone"), uploader.sentElsewhere(id)?.message)
        // Known now, whichever is asked.
        assertEquals(Ids.message(acct, "phone"), second.sentElsewhere(id)?.message)
    }

    @Test
    fun `sent from another device, then its From changed here, its copy let go of before Send, it is asked about (#434)`() {
        val second = sentThereThenMoved(brought = true)
        uploader.round()
        assertNull(copy())
        assertEquals(Ids.message(acct, "phone"), second.sentElsewhere(id)?.message)
    }

    @Test
    fun `sent from another device, then its From changed here, the message is found once the sync brings it, in the account it went from (#434)`() {
        val second = sentThereThenMoved(brought = false)
        uploader.round()
        second.round(all = true)
        assertEquals(listOf(acct), store.draft(id)!!.goneIn)
        assertNull(store.draft(id)!!.sentAs)
        sentThere("phone")
        // Looked for at the next check.
        now += 5 * 60_000
        second.round()
        assertNull(store.draft(id)!!.sentAs)
        uploader.round()
        assertEquals(Ids.message(acct, "phone"), store.draft(id)!!.sentAs)
        // Kept through a Discard and its Undo.
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev = 2)
        save(3, account = Ids.account("other@example.com"))
        assertEquals(listOf(acct) to Ids.message(acct, "phone"), store.draft(id)!!.let { it.goneIn to it.sentAs })
    }

    @Test
    fun `sent from another device, then its From changed here, its next copy found gone too, the first account is still looked in (#434)`() {
        val second = sentThereThenMoved(brought = false)
        uploader.round()
        second.round(all = true)
        now += 5 * 60_000
        // Deleted there as well.
        copies.clear()
        assertNull(second.sentElsewhere(id))
        assertEquals(listOf(acct, Ids.account("other@example.com")), store.draft(id)!!.goneIn)
        sentThere("phone")
        assertEquals(Ids.message(acct, "phone"), uploader.sentElsewhere(id)?.message)
    }

    @Test
    fun `its From changed and back, the other account's copy found gone since its own was made, that one sent later is still found (#434)`() {
        val other = Ids.account("other@example.com")
        val second = sentThereThenMoved(brought = false)
        uploader.round()
        second.round(all = true)
        now += 5 * 60_000
        save(3)
        uploader.round(all = true)
        now += 60_000
        copies.remove(store.draftCopy(id, other)!!.serverId)
        second.round()
        assertEquals(now, store.draft(id)!!.goneAt)
        // Then its own copy is sent from there, hours later.
        now += 3 * 60 * 60_000
        copies.clear()
        sentThere("phone")
        assertEquals(Ids.message(acct, "phone"), uploader.sentElsewhere(id)?.message)
        // Looked at again, it went no later than that.
        val gone = store.draft(id)!!.goneAt
        store.transaction { store.count("MATCH (d:Draft {id: ${'$'}id}) REMOVE d.sentAs RETURN count(d)", mapOf("id" to id)) }
        now += 5 * 60_000
        uploader.sentElsewhere(id)
        assertEquals(gone, store.draft(id)!!.goneAt)
    }

    @Test
    fun `its copy found gone before Mail noted whose it was, then its From changed or it is discarded, that account is noted (#434)`() {
        val other = Ids.account("other@example.com")
        save(1)
        store.noteGone(id, acct, now, now)
        fun unnoted() = store.transaction { store.count("MATCH (d:Draft {id: ${'$'}id}) REMOVE d.goneIn RETURN count(d)", mapOf("id" to id)) }
        unnoted()
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev = 1)
        assertEquals(listOf(acct), store.draftTombstone(id)!!.goneIn)
        store.noteGone(id, other, now, now)
        assertEquals(listOf(acct, other), store.draftTombstone(id)!!.goneIn)
        save(2)
        unnoted()
        save(3, account = other)
        assertEquals(listOf(acct), store.draft(id)!!.goneIn)
        sentThere("phone")
        assertEquals(Ids.message(acct, "phone"), uploader.sentElsewhere(id)?.message)
    }

    @Test
    fun `its From changed here, the copy Mail removes itself from the account it went from is no sign it was sent (#434)`() {
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        save(1)
        uploader.round(all = true)
        now += 5 * 60_000
        sentThere("other")
        save(2, account = other)
        uploader.round()
        assertTrue(copies.isEmpty())
        assertNull(store.draft(id)!!.goneAt)
        assertNull(uploader.sentElsewhere(id))
    }

    @Test
    fun `its From changed here, then signed out of or changed back as its old copy is looked at, that copy isn't removed (#434)`() {
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        save(1)
        uploader.round(all = true)
        save(2, account = other)
        whileAsked = { whileAsked = {}; save(3) }
        uploader.round()
        assertEquals(1, copies.size)
        assertEquals("c1", copy()?.serverId)
        save(4, account = other)
        whileAsked = { whileAsked = {}; store.removeAccount(acct) }
        uploader.round()
        assertEquals(setOf("c1"), copies.keys)
        assertFalse("remove" in calls)
    }

    @Test
    fun `given files here its copy can't have, a copy Mail removes itself is no sign it was sent (#179)`() {
        save(1)
        uploader.round(all = true)
        now += 5 * 60_000
        sentThere("other")
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, attachments = listOf("f1")))
        uploader.round()
        assertTrue(copies.isEmpty())
        assertNull(uploader.sentElsewhere(id))
    }

    @Test
    fun `discarded, its copy found gone as that is removed, then undone, it is still asked about (#179)`() {
        save(1, open = false)
        uploader.round()
        now += 5 * 60_000
        copies.clear()
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev = 1)
        uploader.round()
        save(2, open = false)
        sentThere("phone")
        assertEquals(Ids.message(acct, "phone"), uploader.sentElsewhere(id)?.message)
    }

    @Test
    fun `its first copy only deleted there, a later one sent there days after is still found (#179)`() {
        save(1, open = false)
        uploader.round()
        now += 5 * 60_000
        copies.clear()
        assertNull(uploader.sentElsewhere(id))
        now += 5 * 60_000
        save(2, open = false)
        uploader.round()
        assertEquals(1, copies.size)
        now += 3 * 24 * 60 * 60_000L
        copies.clear()
        sentThere("phone")
        assertEquals(Ids.message(acct, "phone"), uploader.sentElsewhere(id)?.message)
    }

    @Test
    fun `sent from another device while it is written on here, its new copy made since is no reason not to ask (#179)`() {
        save(1)
        filing.round(all = true)
        now += 5 * 60_000
        copies.clear()
        save(2)
        filing.round(all = true)
        assertEquals(1, copies.size)
        sentThere("phone")
        // Asked while an upload holds the drafts, too: what is known is said without its copy looked at.
        var busy: DraftUploader.SentElsewhere? = null
        meanwhile = { kotlin.concurrent.thread { busy = filing.sentElsewhere(id) }.join(10_000) }
        save(3)
        filing.round(all = true)
        assertEquals("replace", calls.last())
        assertEquals(Ids.message(acct, "phone"), busy?.message)
    }

    @Test
    fun `a day after its copy was found gone, Sent is no longer looked through by itself, but still at Send (#179)`() {
        save(1, open = false)
        uploader.round()
        now += 5 * 60_000
        copies.clear()
        uploader.round()
        val gone = now
        assertEquals(gone, store.draft(id)!!.goneAt)
        now += 24 * 60 * 60_000L
        sentThere("phone", at = gone)
        uploader.round()
        assertNull(store.draft(id)!!.sentAs)
        assertEquals(Ids.message(acct, "phone"), uploader.sentElsewhere(id)?.message)
    }

    @Test
    fun `asked before a send with its server not reached, it throws (#347)`() {
        val m = elsewheres()
        whileAsked = { throw IOException("offline") }
        opened(m)
        now += 60_000
        uploader.round()
        assertFailsWith<IOException> { uploader.asOpened(id, m.id) }
    }

    @Test
    fun `changed there before it was changed here, so Mail had nothing to take, it isn't as opened though it has a copy of its own (#347)`() {
        val m = elsewheres()
        // The sync put the newer version in its place while the window was open; the first change here was kept after.
        store.deleteMessages(listOf(m.id))
        adoptAs = null
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.com", html = "<p>v1</p>", open = true, modifiedAt = now, bccFrom = ""))
        now += 60_000
        uploader.round()
        assertTrue(copy()!!.serverId in copies)
        assertFalse(uploader.asOpened(id, m.id).same)
    }

    @Test
    fun `one Compose couldn't hold all of is never taken over, and is asked about still once Mail has made its copy (#347)`() {
        val m = elsewheres()
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.com", html = "<p>v1</p>", open = true, modifiedAt = now, adopt = m.id, adopted = DraftNode.APART, bccFrom = ""))
        now += 60_000
        uploader.round()
        assertTrue("w1" in copies)
        assertTrue(copy()!!.serverId.let { it != null && it != "w1" })
        assertEquals(listOf(m.id), store.messages(listOf(m.id)).map { it.id })
        assertTrue(uploader.asOpened(id, null).same)
        // Kept so through a save and a Discard undone.
        opened(m, 2)
        store.removeDraft(id, DraftTombstoneNode.DISCARDED)
        opened(m, 3)
        assertEquals(DraftNode.APART, store.draft(id)!!.adopted)
        adoptAs = null
        assertFalse(uploader.asOpened(id, null).same)
    }

    @Test
    fun `gone from its message here, its newer version is found by the Message-ID Compose read (#347)`() {
        val m = elsewheres()
        store.deleteMessages(listOf(m.id))
        adoptAs = null
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("w2", "gt-w1", listOf("DRAFT"), "s", 1000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "kai@example.com", "message-id" to "<w1@example.com>")))))
        copies["w1"] = "Message-ID: <w1@example.com>"
        foundAs = "w2"
        assertEquals(DraftUploader.Opened(false, true, Ids.message(acct, "w2")), uploader.asOpened(id, m.id, m.messageId))
    }

    @Test
    fun `taken over, then sent from another account, and back, it is as opened, and not once changed there (#347)`() {
        val m = elsewheres()
        val b = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = b, provider = "gmail", email = "other@example.com"))
        val theirs = DraftUploader(b, store, server, log = {}, clock = { now })
        opened(m)
        now += 60_000
        uploader.round()
        fun from(account: String, rev: Long) = store.saveDraftIfNewer(store.draft(id)!!.copy(rev = rev, account = account, modifiedAt = now)).also { now += 60_000 }
        from(b, 2)
        theirs.round()
        assertTrue(uploader.asOpened(id, m.id).same)
        uploader.round()
        assertTrue(uploader.asOpened(id, m.id).same)
        from(acct, 3)
        uploader.round()
        assertTrue(uploader.asOpened(id, m.id).same)
        copies.clear()
        goneAs = CopyState.CHANGED
        assertFalse(uploader.asOpened(id, m.id).same)
    }

    @Test
    fun `sent from another account before Mail took it, then from its own, which takes it, it is as opened (#347)`() {
        val m = elsewheres()
        val b = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = b, provider = "gmail", email = "other@example.com"))
        store.saveDraftIfNewer(opened(m).copy(rev = 2, account = b))
        now += 60_000
        DraftUploader(b, store, server, log = {}, clock = { now }).round()
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 3, account = acct))
        now += 60_000
        uploader.round()
        assertEquals(DraftNode.TAKEN, store.draft(id)!!.adopted)
        assertTrue(uploader.asOpened(id, m.id).same)
    }

    @Test
    fun `taken over and closed, then deleted on another device, the uploader's check notes it (#347)`() {
        val m = elsewheres()
        opened(m)
        now += 60_000
        uploader.round()
        store.saveDraftIfNewer(store.draft(id)!!.copy(rev = 2, open = false))
        uploader.round()
        copies.clear()
        now += 10 * 60_000
        uploader.round()
        assertNull(copy()!!.serverId)
        assertFalse(uploader.asOpened(id, m.id).same)
    }

    @Test
    fun `taken over, changed on another device, discarded and undone, it isn't as opened (#347)`() {
        val m = elsewheres()
        opened(m)
        now += 60_000
        uploader.round()
        copies.clear()
        goneAs = CopyState.CHANGED
        store.removeDraft(id, DraftTombstoneNode.DISCARDED)
        uploader.round()
        opened(m, 5)
        assertFalse(uploader.asOpened(id, m.id).same)
    }

    @Test
    fun `taken over before that was noted, it is as opened until another device changes it (#347)`() {
        val m = elsewheres()
        opened(m)
        now += 60_000
        uploader.round()
        store.transaction { store.count("MATCH (d:Draft {id: ${'$'}id}) REMOVE d.adopted RETURN count(d)", mapOf("id" to id)) }
        assertNull(store.draft(id)!!.adopted)
        assertTrue(uploader.asOpened(id, m.id).same)
        store.transaction { store.count("MATCH (d:Draft {id: ${'$'}id}) REMOVE d.adopted RETURN count(d)", mapOf("id" to id)) }
        copies.clear()
        goneAs = CopyState.CHANGED
        assertFalse(uploader.asOpened(id, m.id).same)
    }

    @Test
    fun `not taken over, before that was noted, and changed on another device since, it isn't as opened though it has a copy (#347)`() {
        val m = elsewheres()
        adoptAs = null
        opened(m)
        now += 60_000
        uploader.round()
        store.transaction { store.count("MATCH (d:Draft {id: ${'$'}id}) REMOVE d.adopted RETURN count(d)", mapOf("id" to id)) }
        store.deleteMessages(listOf(m.id))
        assertTrue(copy()!!.serverId in copies)
        assertFalse(uploader.asOpened(id, m.id).same)
    }
}

/** [m]'s body read and stored, as opening it in Compose does. */
internal fun MailStore.readForTest(m: MessageNode, account: String, text: String = "Hi") =
    saveContent(listOf(MailStore.Content(m.id, m.threadId, BodyNode(m.id, m.threadId, account, 1000, m.subject, "me", text, true), emptyList())))
