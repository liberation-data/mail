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
}
