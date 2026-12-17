package org.liberationdata.mail.store

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThreadSummaryTest {
    private fun m(id: String, at: Long, vararg labels: String, from: String = "ada@example.org", subject: String? = "Subject", attach: Boolean = false) =
        MessageFacts(id, at, labels.toSet(), subject, from, null, listOf("me@example.com"), "snippet $id", attach)

    private fun box(vararg ms: MessageFacts) = summarise(ms.toList())!!.mailbox

    @Test
    fun `labels give the mailbox`() {
        assertEquals("inbox", box(m("1", 1, "INBOX")))
        assertEquals("sent", box(m("1", 1, "SENT")))
        assertEquals("drafts", box(m("1", 1, "DRAFT")))
        assertEquals("trash", box(m("1", 1, "TRASH")))
        assertEquals("archive", box(m("1", 1, "CATEGORY_PERSONAL")))
        assertEquals("archive", box(m("1", 1)))
        assertEquals("spam", box(m("1", 1, "SPAM", "UNREAD")))
    }

    @Test
    fun `a thread takes its place from all its messages`() {
        // Any message in the Inbox puts the thread there.
        assertEquals("inbox", box(m("1", 1, "SENT"), m("2", 2, "INBOX")))
        // My message, answered and the answer archived: archived, not Sent.
        assertEquals("archive", box(m("1", 1, "SENT"), m("2", 2, "CATEGORY_PERSONAL")))
        // Only mine: sent, with a draft reply still Sent.
        assertEquals("sent", box(m("1", 1, "SENT"), m("2", 2, "DRAFT")))
        // A trashed message doesn't count toward the rest of the thread's place.
        assertEquals("archive", box(m("1", 1, "CATEGORY_PERSONAL"), m("2", 2, "TRASH", "INBOX")))
        assertEquals("trash", box(m("1", 1, "TRASH"), m("2", 2, "TRASH")))
        // A thread with Spam and a live message is shown by the live one.
        assertEquals("inbox", box(m("1", 1, "SPAM"), m("2", 2, "INBOX")))
    }

    @Test
    fun `unread, flagged and attachments are any live message's`() {
        val s = summarise(listOf(m("1", 1, "INBOX", "UNREAD"), m("2", 2, "INBOX", "STARRED", attach = true)))!!
        assertTrue(s.unread)
        assertTrue(s.flagged)
        assertTrue(s.hasAttachments)
        // A starred message in the Trash doesn't flag the thread.
        val t = summarise(listOf(m("1", 1, "INBOX"), m("2", 2, "TRASH", "STARRED", "UNREAD")))!!
        assertFalse(t.flagged)
        assertFalse(t.unread)
        assertEquals(1, t.messageCount)
        assertEquals("1", t.latest.id)
    }

    @Test
    fun `quiet is the newest inbox message's category`() {
        assertEquals("newsletter", summarise(listOf(m("1", 1, "INBOX", "CATEGORY_PROMOTIONS")))!!.quiet)
        for (c in listOf("CATEGORY_SOCIAL", "CATEGORY_UPDATES", "CATEGORY_FORUMS")) assertEquals("notification", summarise(listOf(m("1", 1, "INBOX", c)))!!.quiet)
        assertNull(summarise(listOf(m("1", 1, "INBOX", "CATEGORY_PERSONAL")))!!.quiet)
        // A reply in the primary tab brings the thread out of Quiet.
        assertNull(summarise(listOf(m("1", 1, "INBOX", "CATEGORY_UPDATES"), m("2", 2, "INBOX", "CATEGORY_PERSONAL")))!!.quiet)
        // Only an inbox thread is quiet.
        assertNull(summarise(listOf(m("1", 1, "CATEGORY_PROMOTIONS")))!!.quiet)
    }

    @Test
    fun `newest last, first subject, and nothing for no messages`() {
        val s = summarise(listOf(m("b", 20, "INBOX", subject = "Re: Plans"), m("a", 10, "INBOX", subject = "Plans")))!!
        assertEquals("Plans", s.subject)
        assertEquals(20, s.lastAt)
        assertEquals("b", s.latest.id)
        assertEquals(2, s.messageCount)
        assertNull(summarise(emptyList()))
    }

    @Test
    fun `places list as the UI's threadsIn does`() {
        assertTrue(listedIn(Place.INBOX, "inbox", null, false))
        assertFalse(listedIn(Place.INBOX, "inbox", "newsletter", false))
        assertTrue(listedIn(Place.QUIET, "inbox", "notification", false))
        assertTrue(listedIn(Place.FLAGGED, "archive", null, true))
        assertFalse(listedIn(Place.FLAGGED, "trash", null, true))
        assertTrue(listedIn(Place.SENT, "sent", null, false))
        assertFalse(listedIn(Place.ARCHIVE, "spam", null, false))
    }
}
