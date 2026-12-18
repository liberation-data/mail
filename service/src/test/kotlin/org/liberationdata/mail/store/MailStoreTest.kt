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
    fun `relabelling moves a thread, and paging goes back in time`() {
        store.saveFetched(acct, (1..5).map { Mapping.parse(acct, gm("m$it", "t$it", it * 1000L, listOf("INBOX", "CATEGORY_PERSONAL"))) })
        assertEquals(listOf("t5", "t4", "t3"), store.threads(acct, Place.INBOX, 3, null).map { it.providerId })
        assertEquals(listOf("t2", "t1"), store.threads(acct, Place.INBOX, 3, 3000).map { it.providerId })

        // Archive t5, make t4 a newsletter (Quiet), trash t3.
        store.setLabels(acct, mapOf(
            Ids.message(acct, "m5") to setOf("CATEGORY_PERSONAL"),
            Ids.message(acct, "m4") to setOf("INBOX", "CATEGORY_PROMOTIONS"),
            Ids.message(acct, "m3") to setOf("TRASH"),
        ))
        assertEquals(listOf("t2", "t1"), store.threads(acct, Place.INBOX, 10, null).map { it.providerId })
        assertEquals(listOf("t5"), store.threads(acct, Place.ARCHIVE, 10, null).map { it.providerId })
        assertEquals(listOf("t3"), store.threads(acct, Place.TRASH, 10, null).map { it.providerId })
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
    fun `relationships are the graph ARCHITECTURE draws`() {
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX", "UNREAD"), to = "me@example.com, Bo <bo@example.net>"))))
        // Fetched again with other labels: its relationships are replaced, not added to.
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX"), to = "me@example.com, Bo <bo@example.net>"))))
        val c = store.counts(acct)
        // OWNS, IN_THREAD, SENT, 2 TO, 1 LABELLED.
        assertEquals(6, c.edges)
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
        assertEquals(mapOf("inbox" to 1L, "quiet" to 1L, "flagged" to 1L, "sent" to 1L, "drafts" to 0L, "archive" to 1L, "trash" to 1L, "media" to 1L), s.places)
        assertEquals(MailStore.Counts(messages = 6, fetched = 5, unfetchable = 0, threads = 5, people = shared.people, labels = 6, edges = shared.edges), s.counts)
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
        for (q in listOf(MailStore.MESSAGE_GROUPS, MailStore.ATTACHMENT_GROUPS) + Place.entries.map(MailStore::placeCountCypher)) {
            val plan = store.planOf(q, mapOf("a" to acct))
            assertTrue(plan.any { it.trim().startsWith("SEARCH") && "USING INDEX" in it }, "$q\n${plan.joinToString("\n")}")
            assertTrue(plan.none { it.trim().startsWith("SCAN n") }, "$q\n${plan.joinToString("\n")}")
        }
    }
}
