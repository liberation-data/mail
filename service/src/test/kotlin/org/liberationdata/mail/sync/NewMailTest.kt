package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.QuietRule
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which of a round's messages are new mail just arrived in the Inbox: what the window's sound goes by. */
class NewMailTest {
    private val acct = Ids.account("me@work.example")
    private val changes = Changes()
    private val told = mutableListOf<Set<String>>()
    private val newMail = NewMail(changes) { setOf("me@work.example", "me@home.example") }
    private val hour = 3_600_000L
    /** When the round before began. */
    private val before = 100 * hour

    init {
        changes.listen { kind, ids -> if (kind == Changes.Kind.ARRIVED) told += ids }
    }

    private fun msg(id: String, at: Long = before + 60_000, from: String? = "Tess <tess@example.org>", labels: List<String> = listOf("INBOX", "UNREAD")) =
        Mapping.parse(acct, GmailMessage(id, "t-$id", labels, "s", at, 100, "text/plain", listOfNotNull(from?.let { "from" to it }).toMap()))

    private fun arrived(vararg messages: ParsedMessage): List<Set<String>> {
        told.clear()
        newMail.arrived(messages.toList())
        return told.toList()
    }

    @Test
    fun `nothing is told before a round has worked, so not a first sync nor what came while Mail was closed`() {
        assertEquals(emptyList(), arrived(msg("a")))
        newMail.roundDone(before)
        assertEquals(listOf(setOf(Ids.thread(acct, "t-a"))), arrived(msg("a")))
    }

    @Test
    fun `several messages are told together, once`() {
        newMail.roundDone(before)
        assertEquals(listOf(setOf(Ids.thread(acct, "t-a"), Ids.thread(acct, "t-b"))), arrived(msg("a"), msg("b")))
    }

    @Test
    fun `mail filed for Quiet that a rule keeps in the Inbox is new mail (#428)`() {
        val ruled = NewMail(changes, { listOf(QuietRule("r", "tess@example.org")) }) { emptySet() }
        ruled.roundDone(before)
        told.clear()
        ruled.arrived(listOf(msg("a", labels = listOf("INBOX", "UNREAD", "CATEGORY_UPDATES")), msg("b", from = "bob@example.org", labels = listOf("INBOX", "UNREAD", "CATEGORY_UPDATES"))))
        assertEquals(listOf(setOf(Ids.thread(acct, "t-a"))), told.toList())
    }

    @Test
    fun `mail read, quiet, sent, outside the Inbox or from the user is not new mail`() {
        newMail.roundDone(before)
        assertEquals(emptyList(), arrived(
            msg("read", labels = listOf("INBOX")),
            msg("newsletter", labels = listOf("INBOX", "UNREAD", "CATEGORY_PROMOTIONS")),
            msg("notification", labels = listOf("INBOX", "UNREAD", "CATEGORY_UPDATES")),
            msg("spam", labels = listOf("SPAM", "UNREAD")),
            msg("filtered", labels = listOf("UNREAD")),
            msg("sent", from = "me@work.example", labels = listOf("SENT")),
            msg("own", from = "Me <ME@home.example>"),
        ))
    }

    @Test
    fun `a draft written on another device is not new mail, whatever its labels and its From`() {
        newMail.roundDone(before)
        assertEquals(emptyList(), arrived(
            msg("draft", from = "me@work.example", labels = listOf("DRAFT")),
            msg("alias", from = "Me <sales@work.example>", labels = listOf("DRAFT", "INBOX", "UNREAD")),
        ))
    }

    @Test
    fun `old mail a round brings, moved back or read again, is not new`() {
        newMail.roundDone(before)
        assertEquals(emptyList(), arrived(msg("old", at = before - hour)))
        // A computer whose clock is a little ahead of the server's still hears its mail.
        assertEquals(1, arrived(msg("skewed", at = before - 60_000)).size)
    }

    @Test
    fun `a sender that can't be read is new mail all the same`() {
        newMail.roundDone(before)
        assertEquals(1, arrived(msg("nobody", from = null)).size)
    }
}
