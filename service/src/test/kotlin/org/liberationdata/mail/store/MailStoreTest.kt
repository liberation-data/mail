package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A store on a temp SQLite file: listed stubs, fetched messages, threads by place, relabelling and deleting. */
class MailStoreTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private val acct = Ids.account("me@example.com")

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("mail-store-test")
        store = MailStore(dir.resolve("mail.db"))
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        store.close()
        dir.deleteRecursively()
    }

    private fun gm(id: String, thread: String, at: Long, labels: List<String>, from: String = "Ada <ada@example.org>", to: String = "me@example.com", subject: String = "Hello") =
        GmailMessage(id, thread, labels, "snippet of $id &amp; more", at, 1234, "text/plain", mapOf("from" to from, "to" to to, "subject" to subject, "date" to "Tue, 15 Dec 2026 09:30:00 +0000"))

    private fun stub(id: String, thread: String, order: Long) =
        MessageNode(id = Ids.message(acct, id), account = acct, providerId = id, threadId = Ids.thread(acct, thread), listOrder = order)

    @Test
    fun `when Send was first pressed on a draft is known only of one seen before that`() {
        fun save(id: String, rev: Long, sendId: String?) = store.saveDraftIfNewer(DraftNode(id = id, rev = rev, account = acct, kind = "new", route = "new", sendId = sendId, modifiedAt = 1)).pressedAt
        val started = System.currentTimeMillis()
        assertNull(save("d1", 4, null))
        val pressed = assertNotNull(save("d1", 5, "s1"))
        assertTrue(pressed >= started)
        Thread.sleep(5)
        // Edited and sent again: the first time stays, whatever the page gives.
        assertEquals(pressed, save("d1", 6, "s1"))
        assertEquals(pressed, store.draft("d1")!!.pressedAt)
        assertNotNull(save("d2", 1, "s2"))
        // Pressed before this store had it: in an account signed out of since, say.
        assertNull(save("d3", 5, "s3"))
        assertNull(save("d3", 6, "s3"))
        // Sent from an account signed out of since, what was kept of it gone, though its draft, of no account, is still here.
        store.saveDraftIfNewer(DraftNode(id = "d4", rev = 1, kind = "new", route = "new", sendId = "s4", modifiedAt = 1))
        store.saveDraftIfNewer(DraftNode(id = "d5", rev = 1, kind = "new", route = "new", sendId = "s5", modifiedAt = 1))
        store.saveSend(SendNode(SendNode.idOf(acct, "s4"), acct, "s4", SendNode.LEFT, "d4", at = 1))
        store.removeAccount(acct)
        assertNull(store.draft("d4")!!.pressedAt)
        assertNotNull(store.draft("d5")!!.pressedAt)
    }

    @Test
    fun `how a send went is forgotten once it is old and its draft is gone, and with its account`() {
        fun sent(id: String, at: Long, state: String, draft: String?) = store.saveSend(SendNode(SendNode.idOf(acct, id), acct, id, state, draft, at = at))
        store.saveDraftIfNewer(DraftNode(id = "d1", rev = 1, account = acct, kind = "new", route = "new", sendId = "s1", modifiedAt = 1))
        sent("s1", 1, SendNode.LEFT, "d1")
        sent("s2", 1, SendNode.FILED, "d2")
        sent("s3", 1, SendNode.LEFT, null)
        sent("s4", 9, SendNode.FILED, "d4")
        store.pruneSends(before = 5)
        // A draft kept may still be sent: what is known of it stays as long.
        assertEquals(listOf(true, false, false, true), listOf("s1", "s2", "s3", "s4").map { store.sends(it).isNotEmpty() })
        store.removeAccount(acct)
        assertTrue(store.sends("s1").isEmpty())
        // A send still going as its account was signed out of leaves nothing behind.
        sent("s5", 9, SendNode.LEFT, null)
        assertTrue(store.sends("s5").isEmpty())
    }

    @Test
    fun `words changed in a message that went are told from what went, though that it went couldn't be written`() {
        fun draft(rev: Long, html: String) = DraftNode(id = "d1", rev = rev, account = acct, kind = "new", route = "new", html = html, sendId = "s1", modifiedAt = 1)
        val handed = SendNode.digestOf("s1", acct, "", "", "", "<p>Friday</p>")
        for (state in listOf(SendNode.LEFT, SendNode.FILED)) {
            store.saveSend(SendNode(SendNode.idOf(acct, "s1"), acct, "s1", state, "d1", at = 1, digest = handed))
            store.removeDraft("d1", DraftTombstoneNode.SENT, rev = 1)
            assertEquals(listOf(false, true), listOf("<p>Friday</p>", "<p>Saturday</p>").map { store.changedSinceSent(draft(2, it)) }, state)
        }
    }

    @Test
    fun `stubs, then fetched messages, give threads by place`() {
        store.saveStubs(acct, listOf(stub("m3", "t2", 0), stub("m2", "t1", 1), stub("m1", "t1", 2)))
        assertEquals(listOf("m3", "m2", "m1"), store.unfetched(acct, 10).map { it.providerId })

        store.saveFetched(acct, listOf(
            Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX"))),
            Mapping.parse(acct, gm("m2", "t1", 2000, listOf("INBOX", "UNREAD", "STARRED"), from = "\"Lindqvist, Ada\" <ADA@example.org>", to = "me@example.com, Bo <bo@example.net>")),
        ))
        assertEquals(listOf("m3"), store.unfetched(acct, 10).map { it.providerId })

        val inbox = store.threads(acct, Place.INBOX, 10, null)
        assertEquals(listOf(Ids.thread(acct, "t1")), inbox.map { it.id })
        val t = inbox.single()
        assertEquals("inbox", t.mailbox)
        assertEquals(true, t.unread)
        assertEquals(true, t.flagged)
        assertEquals(2L, t.messageCount)
        assertEquals(2000L, t.lastAt)
        assertEquals("ada@example.org", t.latestFromEmail)
        assertEquals("Lindqvist, Ada", t.latestFromName)
        assertEquals(listOf("me@example.com", "bo@example.net"), t.latestToEmails)
        assertEquals("snippet of m2 & more", t.latestSnippet)
        assertEquals(listOf(t.id), store.threads(acct, Place.FLAGGED, 10, null).map { it.id })
        assertTrue(store.threads(acct, Place.ARCHIVE, 10, null).isEmpty())

        // A thread of stubs alone is not listed anywhere.
        assertNull(store.thread(Ids.thread(acct, "t2"))?.mailbox)

        val people = store.people(listOf("ada@example.org", "bo@example.net"))
        assertEquals("Lindqvist, Ada", people["ada@example.org"]?.name)
        assertEquals("Bo", people["bo@example.net"]?.name)

        val c = store.counts(acct)
        assertEquals(3, c.messages)
        assertEquals(2, c.fetched)
        assertEquals(1, c.threads)

        // Listing again (an interrupted sync run again) leaves what was fetched.
        store.saveStubs(acct, listOf(stub("m2", "t1", 1)))
        assertEquals(listOf("m3"), store.unfetched(acct, 10).map { it.providerId })
        assertEquals(2000L, store.messagesOf(listOf(Ids.thread(acct, "t1"))).last().at)
    }

    @Test
    fun `junk in a conversation that isn't in Junk is listed there on its own, and back in it once it is no junk (#856)`() {
        val good = Ids.thread(acct, "t1")
        val junk = Splits.junk(good)
        fun inIt(thread: String) = store.messagesOf(listOf(thread)).map { it.providerId }
        store.saveFetched(acct, listOf(
            Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX"))),
            Mapping.parse(acct, gm("m2", "t1", 2000, listOf("SPAM", "UNREAD"), from = "Win <win@example.net>")),
        ))
        assertEquals(listOf("m1"), inIt(good))
        assertEquals(listOf("m2"), inIt(junk))
        assertEquals(listOf(junk), store.threads(acct, Place.JUNK, 10, null).map { it.id })
        assertEquals(listOf(good), store.threads(acct, Place.INBOX, 10, null).map { it.id })
        assertEquals(1L, store.placeCounts(acct)["spam"])
        assertEquals(1000L, store.thread(good)!!.lastAt)
        assertFalse(store.thread(good)!!.unread == true)
        // Not one conversation, though headers or the subject would join them.
        assertTrue(store.thread(junk)!!.conversationOf != store.thread(good)!!.conversationOf)
        assertTrue(store.sharesProviderThread(store.thread(junk)!!))

        // Listed and fetched again, it stays there.
        store.saveStubs(acct, listOf(stub("m2", "t1", 1)))
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m2", "t1", 2000, listOf("SPAM", "UNREAD")))))
        assertEquals(listOf("m2"), inIt(junk))

        // No junk: in its conversation again, the other thread gone.
        store.setLabels(acct, mapOf(Ids.message(acct, "m2") to setOf("INBOX")))
        assertEquals(listOf("m1", "m2"), inIt(good))
        assertNull(store.thread(junk))
        assertTrue(store.threads(acct, Place.JUNK, 10, null).isEmpty())

        // All of it junk: one conversation in Junk. One of it back out: the rest apart.
        store.setLabels(acct, mapOf(Ids.message(acct, "m1") to setOf("SPAM"), Ids.message(acct, "m2") to setOf("SPAM")))
        assertEquals(listOf(good), store.threads(acct, Place.JUNK, 10, null).map { it.id })
        store.setLabels(acct, mapOf(Ids.message(acct, "m1") to setOf("INBOX")))
        assertEquals(listOf("m1") to listOf("m2"), inIt(good) to inIt(junk))
        // The good mail in the Trash: the junk isn't there with it.
        store.setLabels(acct, mapOf(Ids.message(acct, "m1") to setOf("TRASH")))
        assertEquals("trash" to "spam", store.thread(good)!!.mailbox to store.thread(junk)!!.mailbox)
        // The good mail deleted from the account: what is left is the whole of it.
        store.deleteMessages(listOf(Ids.message(acct, "m1")))
        assertEquals(listOf("m2"), inIt(good))
        assertNull(store.thread(junk))
    }

    @Test
    fun `junk fetched before the rest of its thread, listed again, and moved in and out of Spam stays out of the conversation (#856)`() {
        val good = Ids.thread(acct, "t1")
        val junk = Splits.junk(good)
        val m2 = Ids.message(acct, "m2")
        fun inIt(thread: String) = store.messagesOf(listOf(thread)).map { it.providerId }
        store.saveStubs(acct, listOf(stub("m1", "t1", 1), stub("m2", "t1", 0)))
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m2", "t1", 2000, listOf("SPAM")))))
        // All that is known of the thread: one in Junk.
        assertEquals("spam", store.thread(good)!!.mailbox)
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX")))))
        assertEquals(listOf("m1") to listOf("m2"), inIt(good) to inIt(junk))
        // Everything listed again, as a full resync does: each stays, and is known to be still there.
        store.saveStubs(acct, listOf(stub("m1", "t1", 1), stub("m2", "t1", 0)))
        assertEquals(listOf("m1") to listOf("m2"), inIt(good) to inIt(junk))
        // One more of the thread listed and not fetched: the junk apart still, and back from Spam still goes home.
        store.saveStubs(acct, listOf(stub("m3", "t1", 2)))
        store.setLabels(acct, mapOf(m2 to setOf("INBOX")))
        assertEquals(listOf("m1", "m2"), inIt(good))
        assertNull(store.thread(junk))
        store.setLabels(acct, mapOf(m2 to setOf("SPAM", "UNREAD", "STARRED")))
        assertEquals(listOf("m1") to listOf("m2"), inIt(good) to inIt(junk))
        // In the Trash too, as the junk of a conversation moved there is: it lends the conversation nothing.
        for (labels in listOf(setOf("SPAM", "TRASH", "UNREAD", "STARRED"), setOf("TRASH", "UNREAD", "STARRED"))) {
            store.setLabels(acct, mapOf(m2 to labels))
            assertNull(store.thread(junk))
            val t = store.thread(good)!!
            assertEquals(listOf<Any?>("inbox", 1L, 1000L, Ids.message(acct, "m1"), false, false), listOf(t.mailbox, t.messageCount, t.lastAt, t.latestMessageId, t.unread == true, t.flagged == true))
        }
    }

    @Test
    fun `junk of a conversation in the Trash stays out of it, whatever comes and goes, until it leaves the Trash (#856)`() {
        val good = Ids.thread(acct, "t1")
        val (junk, binned) = Splits.junk(good) to Splits.binned(good)
        val m2 = Ids.message(acct, "m2")
        fun inIt(thread: String) = store.messagesOf(listOf(thread)).map { it.providerId }
        fun listed(place: Place) = store.threads(acct, place, 10, null).map { it.id }
        fun label(vararg labels: String) = store.setLabels(acct, mapOf(m2 to labels.toSet()))
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX"))), Mapping.parse(acct, gm("m2", "t1", 2000, listOf("SPAM")))))
        label("TRASH")
        assertEquals(listOf(binned), listed(Place.TRASH))
        // Listed and fetched again.
        store.saveStubs(acct, listOf(stub("m2", "t1", 1)))
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m2", "t1", 2000, listOf("TRASH")))))
        assertEquals(listOf("m1") to listOf("m2"), inIt(good) to inIt(binned))
        // The good mail junk too, then deleted for good; and more of the thread after that.
        store.setLabels(acct, mapOf(Ids.message(acct, "m1") to setOf("SPAM")))
        assertEquals(listOf(good) to listOf(binned), listed(Place.JUNK) to listed(Place.TRASH))
        store.deleteMessages(listOf(Ids.message(acct, "m1")))
        assertEquals(emptyList<String>() to listOf(binned), listed(Place.JUNK) to listed(Place.TRASH))
        assertNull(store.thread(good))
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m3", "t1", 3000, listOf("INBOX")))))
        assertEquals(listOf("m3") to listOf("m2"), inIt(good) to inIt(binned))
        // Out of the Trash, as another app may put it: archived, it is no junk; in Spam, it is again.
        label()
        assertEquals(listOf("m2", "m3"), inIt(good))
        assertNull(store.thread(binned))
        label("SPAM")
        label("TRASH")
        label("SPAM")
        assertEquals(listOf("m3") to listOf("m2"), inIt(good) to inIt(junk))
        assertNull(store.thread(binned))
        // Deleted for good.
        label("TRASH")
        store.deleteMessages(listOf(m2))
        assertEquals(listOf("m3"), inIt(good))
        assertEquals(setOf(good), store.withParts(setOf(good)).getValue(good))
    }

    @Test
    fun `a message first seen in both Spam and the Trash is apart from its conversation, but not from other junk (#856)`() {
        val both = listOf("SPAM", "TRASH", "UNREAD")
        store.saveFetched(acct, listOf(
            Mapping.parse(acct, gm("m1", "t1", 1000, listOf("TRASH"))), Mapping.parse(acct, gm("m2", "t1", 2000, both)),
            Mapping.parse(acct, gm("m3", "t2", 3000, both)),
        ))
        val (t1, t2) = Ids.thread(acct, "t1") to Ids.thread(acct, "t2")
        assertEquals(setOf(t1, Splits.binned(t1), t2), store.threads(acct, Place.TRASH, 10, null).map { it.id }.toSet())
        assertEquals("m1", store.messagesOf(listOf(t1)).single().providerId)
        // Good mail for one that was on its own.
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m4", "t2", 4000, listOf("INBOX")))))
        assertEquals(listOf("m4") to listOf("m3"), store.messagesOf(listOf(t2)).map { it.providerId } to store.messagesOf(listOf(Splits.binned(t2))).map { it.providerId })
    }

    @Test
    fun `junk an older Mail put in the Trash, or worked out again there, is known as junk at a start (#856)`() {
        store.saveFetched(acct, listOf("t1", "t2").flatMap { t -> listOf(Mapping.parse(acct, gm("$t-good", t, 1000, listOf("INBOX"))), Mapping.parse(acct, gm("$t-junk", t, 2000, listOf("SPAM")))) })
        val (t1, t2) = Ids.thread(acct, "t1") to Ids.thread(acct, "t2")
        store.setLabels(acct, mapOf(Ids.message(acct, "t2-junk") to setOf("TRASH")))
        // As it would: each part summarised as a split's, and the first one's message binned in the junk part.
        store.execForTest("MATCH (m:Message {id: \$id}) SET m.labelIds = ['TRASH']", mapOf("id" to Ids.message(acct, "t1-junk")))
        store.execForTest("MATCH (m:Message {id: \$id})-[e:LABELLED]->() DELETE e", mapOf("id" to Ids.message(acct, "t1-junk")))
        for ((part, split) in listOf(Splits.junk(t1) to "junk", Splits.binned(t2) to "junk-binned")) {
            store.execForTest("MATCH (t:Thread {id: \$id}) SET t.mailbox = 'trash', t.split = \$s", mapOf("id" to part, "s" to "$acct:m:$split"))
        }
        assertEquals(2, store.keepJunkApart())
        assertEquals(setOf(Splits.binned(t1), Splits.binned(t2)), store.threads(acct, Place.TRASH, 10, null).map { it.id }.toSet())
        assertNull(store.thread(Splits.junk(t1)))
        assertNull(store.thread(Splits.binned(t2))!!.split)
        assertEquals(0, store.keepJunkApart())
    }

    @Test
    fun `junk an older Mail left in a conversation is put apart at a start (#856)`() {
        store.saveFetched(acct, listOf(
            Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX"))), Mapping.parse(acct, gm("m2", "t1", 2000, listOf("SPAM"))),
            Mapping.parse(acct, gm("m3", "t2", 3000, listOf("SPAM"))), Mapping.parse(acct, gm("m4", "t3", 4000, listOf("INBOX"))),
        ))
        val good = Ids.thread(acct, "t1")
        store.asBeforeJunkApart(Ids.message(acct, "m2"), good)
        assertEquals(listOf(Ids.thread(acct, "t2")), store.threads(acct, Place.JUNK, 10, null).map { it.id })
        assertEquals(1, store.keepJunkApart())
        assertEquals(setOf(Splits.junk(good), Ids.thread(acct, "t2")), store.threads(acct, Place.JUNK, 10, null).map { it.id }.toSet())
        assertEquals(0, store.keepJunkApart())
    }

    @Test
    fun `what an older Mail took out of Spam in a junk part goes back to its conversation at a start (#856)`() {
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX"))), Mapping.parse(acct, gm("m2", "t1", 2000, listOf("SPAM")))))
        val good = Ids.thread(acct, "t1")
        val junk = Splits.junk(good)
        // As it would: the message's labels, and the part summarised as a split's.
        store.execForTest("MATCH (m:Message {id: \$id}) SET m.labelIds = ['INBOX']", mapOf("id" to Ids.message(acct, "m2")))
        store.execForTest("MATCH (m:Message {id: \$id})-[e:LABELLED]->() DELETE e", mapOf("id" to Ids.message(acct, "m2")))
        store.execForTest("MATCH (t:Thread {id: \$id}) SET t.mailbox = 'inbox', t.split = \$s", mapOf("id" to junk, "s" to "$acct:m:junk"))
        assertEquals(1, store.keepJunkApart())
        assertEquals(listOf("m1", "m2"), store.messagesOf(listOf(good)).map { it.providerId })
        assertNull(store.thread(junk))
        assertEquals(0, store.keepJunkApart())
    }

    @Test
    fun `junk put apart as a body is stored is told of, though the caller tells only of its thread (#856)`() {
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX"))), Mapping.parse(acct, gm("m2", "t1", 2000, listOf("SPAM")))))
        val good = Ids.thread(acct, "t1")
        val m1 = Ids.message(acct, "m1")
        store.asBeforeJunkApart(Ids.message(acct, "m2"), good)
        val told = mutableListOf<Pair<Changes.Kind, Set<String>>>()
        store.changes.listen { k, ids -> told += k to ids }.use {
            store.saveContent(listOf(MailStore.Content(m1, good, BodyNode(m1, good, acct, 1000, "Hello", "Ada", "Hi", true), emptyList())), tell = false)
        }
        assertEquals(listOf(Changes.Kind.MAIL to setOf(Splits.junk(good))), told.toList())
    }

    @Test
    fun `relabelling moves a thread, and paging goes back in time`() {
        store.saveFetched(acct, (1..5).map { Mapping.parse(acct, gm("m$it", "t$it", it * 1000L, listOf("INBOX", "CATEGORY_PERSONAL"))) })
        assertEquals(listOf("t5", "t4", "t3"), store.threads(acct, Place.INBOX, 3, null).map { it.providerId })
        assertEquals(listOf("t2", "t1"), store.threads(acct, Place.INBOX, 3, PageCursor.before(3000)).map { it.providerId })

        // Archive t5, make t4 a newsletter (Quiet), trash t3.
        store.setLabels(acct, mapOf(
            Ids.message(acct, "m5") to setOf("CATEGORY_PERSONAL"),
            Ids.message(acct, "m4") to setOf("INBOX", "CATEGORY_PROMOTIONS"),
            Ids.message(acct, "m3") to setOf("TRASH"),
        ))
        assertEquals(listOf("t2", "t1"), store.threads(acct, Place.INBOX, 10, null).map { it.providerId })
        assertEquals(listOf("t5"), store.threads(acct, Place.ARCHIVE, 10, null).map { it.providerId })
        assertEquals(listOf("t3"), store.threads(acct, Place.TRASH, 10, null).map { it.providerId })
        // Junk (Gmail's Spam) is a place of its own, and in no other; out of it, it isn't there any more (#850).
        store.setLabels(acct, mapOf(Ids.message(acct, "m3") to setOf("SPAM", "UNREAD", "STARRED")))
        assertEquals(listOf("t3"), store.threads(acct, Place.JUNK, 10, null).map { it.providerId })
        for (p in Place.entries - Place.JUNK) assertFalse(store.threads(acct, p, 10, null).any { it.providerId == "t3" }, p.id)
        assertEquals(1L, store.placeCounts(acct)["spam"])
        store.setLabels(acct, mapOf(Ids.message(acct, "m3") to setOf("TRASH")))
        assertEquals(emptyList<String>(), store.threads(acct, Place.JUNK, 10, null).map { it.providerId })
        val quiet = store.threads(acct, Place.QUIET, 10, null).single()
        assertEquals("newsletter", quiet.quiet)
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), store.labelsOf(listOf(Ids.message(acct, "m4")))[Ids.message(acct, "m4")])

        // Back to the inbox from Quiet: quiet is cleared, not left behind.
        store.setLabels(acct, mapOf(Ids.message(acct, "m4") to setOf("INBOX")))
        assertNull(store.thread(Ids.thread(acct, "t4"))!!.quiet)

        // Deleting a thread's last message deletes the thread.
        store.deleteMessages(listOf(Ids.message(acct, "m3")))
        assertNull(store.thread(Ids.thread(acct, "t3")))
        assertEquals(4, store.counts(acct).threads)
    }

    @Test
    fun `askThenWrite gives the write the messages relabelled while it asked, inside alone, and writes nothing when the ask throws (#300)`() {
        store.saveFetched(acct, (1..3).map { Mapping.parse(acct, gm("m$it", "t$it", it * 1000L, listOf("INBOX"))) })
        val (m1, m2, m3) = (1..3).map { Ids.message(acct, "m$it") }
        var other: Thread? = null
        var otherWrote = false
        // Before the ask: not counted.
        store.setLabels(acct, mapOf(m1 to setOf("INBOX", "UNREAD")))
        val answer = store.askThenWrite({ store.setLabels(acct, mapOf(m2 to setOf("STARRED"))); "answer" }) { said, meanwhile ->
            assertEquals("answer", said)
            assertEquals(setOf(m2), meanwhile)
            // Inside alone: no one else's write can come between this look and the write.
            other = Thread { store.alone { otherWrote = true } }.apply { start() }
            other!!.join(200)
            assertTrue(!otherWrote)
            store.setLabels(acct, mapOf(m3 to setOf("TRASH")).filterKeys { it !in meanwhile })
        }
        assertEquals("answer", answer)
        other!!.join()
        assertTrue(otherWrote)
        assertEquals(setOf("TRASH"), store.labelsOf(listOf(m3))[m3])

        var wrote = false
        val thrown = runCatching { store.askThenWrite<String>({ throw java.io.IOException("offline") }) { _, _ -> wrote = true } }.exceptionOrNull()
        assertTrue(thrown is java.io.IOException)
        assertTrue(!wrote)
    }

    @Test
    fun `relationships are the graph ARCHITECTURE draws`() {
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX", "UNREAD"), to = "me@example.com, Bo <bo@example.net>"))))
        // Fetched again with other labels: its relationships are replaced, not added to.
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX"), to = "me@example.com, Bo <bo@example.net>"))))
        // OWNS, IN_THREAD, SENT, 2 TO, 1 LABELLED.
        assertEquals(6, store.count("MATCH ()-[e]->() RETURN count(e)", emptyMap()))
        assertEquals(false, store.thread(Ids.thread(acct, "t1"))!!.unread)
    }

    @Test
    fun `the status's counts agree with the lists and leave other accounts out`() {
        store.saveFetched(acct, listOf(
            Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX", "STARRED"))),
            Mapping.parse(acct, gm("m2", "t2", 2000, listOf("INBOX", "CATEGORY_PROMOTIONS"))),
            Mapping.parse(acct, gm("m3", "t3", 3000, listOf("SENT"), from = "me@example.com")),
            Mapping.parse(acct, gm("m4", "t4", 4000, listOf("TRASH", "STARRED"))),
            Mapping.parse(acct, gm("m5", "t5", 5000, listOf("CATEGORY_PERSONAL"))),
        ))
        store.saveStubs(acct, listOf(stub("m6", "t6", 1)))
        val (m1, t1) = Ids.message(acct, "m1") to Ids.thread(acct, "t1")
        store.saveContent(listOf(MailStore.Content(m1, t1, BodyNode(m1, t1, acct, 1000, "Hello", "Ada", "Hi", true), listOf(
            AttachmentNode("$m1:a:1", m1, acct, t1, 1000, "1", null, "a.pdf", "application/pdf", 3, inline = false, listed = true, localPath = "files/a"),
            AttachmentNode("$m1:a:2", m1, acct, t1, 1000, "2", null, "b.png", "image/png", 3, inline = true, listed = false),
        ))))
        store.markBodyless(listOf(Ids.message(acct, "m2")))
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        store.saveFetched(other, listOf(Mapping.parse(other, gm("o1", "u1", 1000, listOf("INBOX")))))

        val shared = store.sharedCounts()
        val s = store.stored(acct, shared)
        assertEquals(Place.entries.associate { it.id to store.threads(acct, it, 100, null).size.toLong() }, s.places)
        assertEquals(Place.entries.associate { it.id to store.placeCount(acct, it) }, s.places)
        assertEquals(mapOf("inbox" to 1L, "quiet" to 1L, "flagged" to 1L, "sent" to 1L, "drafts" to 0L, "archive" to 1L, "trash" to 1L, "spam" to 0L, "media" to 1L), s.places)
        assertEquals(MailStore.Counts(messages = 6, fetched = 5, unfetchable = 0, threads = 5, people = shared.people, labels = 6), s.counts)
        assertEquals(MailStore.ContentCounts(bodies = 1, bodyless = 1, waiting = 3, attachments = 2, listed = 1, files = 1), s.content)
        assertEquals(s.counts, store.counts(acct))
        assertEquals(s.content, store.contentCounts(acct))
        assertEquals(s.places, store.placeCounts(acct))
        assertEquals(1, store.stored(other, shared).counts.messages)
        // An account with nothing stored: none of each, not a missing row.
        assertEquals(0, store.stored(Ids.account("nobody@example.com"), shared).places.values.sum())
    }

    @Test
    fun `the status's counts find an account's nodes by index, never by a scan of every node of the label`() {
        // Each was a scan of every message, thread or file once: 21 of them an account took seconds every 30 on a
        // mailbox of 20,000 threads. SQLite says SEARCH for a lookup by an index; SCAN (other than of the result) is a scan.
        for (q in listOf(MailStore.MESSAGE_GROUPS, MailStore.ATTACHMENT_GROUPS, MailStore.THREAD_COUNT) + Place.entries.map(MailStore::placeCountCypher)) {
            val plan = store.planOf(q, mapOf("a" to acct))
            assertTrue(plan.any { it.trim().startsWith("SEARCH") && "USING INDEX" in it }, "$q\n${plan.joinToString("\n")}")
            assertTrue(plan.none { it.trim().startsWith("SCAN n") }, "$q\n${plan.joinToString("\n")}")
        }
    }

    @Test
    fun `the status's grouped counts equal a count a query, as before, on every mix of fetched, body and file states`() {
        val other = Ids.account("other@example.com")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "other@example.com"))
        for (a in listOf(acct, other)) {
            fun id(p: String) = Ids.message(a, p)
            fun tid(p: String) = Ids.thread(a, p)
            store.saveFetched(a, (1..6).map { Mapping.parse(a, gm("f$it", "t$it", it * 1000L, listOf("INBOX"))) })
            store.saveStubs(a, (1..4).map { MessageNode(id = id("s$it"), account = a, providerId = "s$it", threadId = tid("s$it"), listOrder = it.toLong()) })
            store.markUnfetchable(listOf(MessageNode(id = id("s1"), account = a, providerId = "s1", threadId = tid("s1"))))
            store.markUnfetchable(listOf(MessageNode(id = id("s2"), account = a, providerId = "s2", threadId = tid("s2"))))
            store.markBodyless(listOf(id("f1"), id("s2"), id("s3")))
            var k = 0
            fun file(m: String, account: String?, listed: Boolean?, path: String?) =
                AttachmentNode("$m:a:${++k}", m, account, null, 1000, "$k", null, "x", "image/png", 3, inline = false, listed = listed, localPath = path)
            store.saveContent(listOf(
                MailStore.Content(id("f2"), tid("t2"), null, listOf(file(id("f2"), a, true, "p"), file(id("f2"), a, true, null), file(id("f2"), a, false, "p"), file(id("f2"), a, null, null))),
                MailStore.Content(id("f3"), tid("t3"), null, listOf(file(id("f3"), a, null, "p"), file(id("f3"), null, true, "p"), file(id("f3"), a, false, null))),
                MailStore.Content(id("s4"), tid("s4"), null, emptyList()),
            ))
        }
        for (a in listOf(acct, other, Ids.account("nobody@example.com"))) {
            fun c(where: String, label: String = "Message", v: String = "m") = store.count("MATCH ($v:$label) WHERE $v.account = ${'$'}a$where RETURN count($v)", mapOf("a" to a))
            val s = store.stored(a)
            assertEquals(MailStore.Counts(
                messages = c(""), fetched = c(" AND m.fetched = true"), unfetchable = c(" AND m.fetched = false"),
                threads = c(" AND t.mailbox IS NOT NULL", "Thread", "t"), people = store.count("MATCH (p:Person) RETURN count(p)", emptyMap()),
                labels = c("", "Label", "l"),
            ), s.counts)
            assertEquals(MailStore.ContentCounts(
                bodies = c(" AND m.bodyFetched = true"), bodyless = c(" AND m.bodyFetched = false"), waiting = c(" AND m.fetched = true AND m.bodyFetched IS NULL"),
                attachments = c("", "Attachment", "x"), listed = c(" AND x.listed = true", "Attachment", "x"), files = c(" AND x.localPath IS NOT NULL", "Attachment", "x"),
            ), s.content)
            assertEquals(Place.entries.associate { p -> p.id to store.count("MATCH (t:Thread) WHERE t.account = ${'$'}a AND ${placeWhere(p)} RETURN count(t)", mapOf("a" to a)) }, s.places)
        }
        // Not all zero: the mixes are there.
        val s = store.stored(acct).content
        assertEquals(listOf(3L, 3L, 3L, 6L, 2L, 3L), listOf(s.bodies, s.bodyless, s.waiting, s.attachments, s.listed, s.files))
    }

    @Test
    fun `what is held under a provider id is the account's own, not another's with the same`() {
        // Two IMAP accounts' folders number their messages alike.
        val other = Ids.account("other@example.net", "imap")
        for (a in listOf(acct, other)) store.saveStubs(a, listOf(MessageNode(id = Ids.message(a, "drafts.1.5"), account = a, providerId = "drafts.1.5", threadId = Ids.thread(a, "drafts.1.5"), listOrder = 1)))
        assertEquals(listOf(Ids.message(other, "drafts.1.5")), store.heldAs(other, listOf("drafts.1.5", "drafts.1.6")))
        assertEquals(listOf(MailStore.Held(Ids.message(other, "drafts.1.5"), "drafts.1.5", emptySet(), fetched = false)), store.held(other, listOf("drafts.1.5", "drafts.1.6")))
        // By the provider id's index: by the account's, each id asked for reads every message of the account.
        val plan = store.planOf(MailStore.HELD_AS, mapOf("ids" to listOf("a", "b")))
        assertTrue(plan.any { it.trim().startsWith("SEARCH") && "USING INDEX" in it && "providerId" in it }, plan.joinToString("\n"))
        assertTrue(plan.none { it.trim().startsWith("SCAN") && "VIRTUAL TABLE" !in it }, plan.joinToString("\n"))
    }
}
