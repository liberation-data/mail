package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.Quiet
import org.liberationdata.mail.store.QuietRule

/**
 * Says when an account's new mail has just arrived in the Inbox ([Changes.Kind.ARRIVED]), for the window's sound:
 * unread, in the Inbox and not in Quiet, not from the user, no draft (one written on another device, whatever address it
 * goes from), and received since the round before. So it says nothing of old mail a sync brings (moved back into the
 * Inbox by another app, or a folder read again), and nothing at all until one round has worked: an account's first sync,
 * and the mail that came while Mail was closed. A look for new mail during a Gmail account's first sync is a round too ([Looks]).
 */
class NewMail(
    private val changes: Changes,
    /** The rules over Quiet ([org.liberationdata.mail.store.MailStore.quietRules]). */
    private val rules: () -> List<QuietRule> = { emptyList() },
    /** Every address of Mail's accounts, lowercased. */
    private val own: () -> Set<String>,
) {
    /** When the last round that worked began; null until one has. */
    @Volatile private var since: Long? = null

    /** A round that began at [startedAt] worked: what is received from then on is new. */
    fun roundDone(startedAt: Long) {
        since = startedAt
    }

    /** Told of the messages a round brings, once they are stored. */
    fun arrived(messages: List<ParsedMessage>) {
        val from = (since ?: return) - CLOCKS_APART
        val mine = own()
        val rules = rules()
        changes.publish(Changes.Kind.ARRIVED, messages.filter { p ->
            val labels = p.node.labelIds.orEmpty()
            Gmail.INBOX in labels && Gmail.UNREAD in labels && Gmail.DRAFT !in labels && Quiet.of(labels.toSet(), p.from?.email, p.node.subject, rules).reason == null &&
                p.from?.email?.lowercase() !in mine && (p.node.at ?: 0) >= from
        }.map { it.node.threadId }.toSet())
    }

    private companion object {
        /** How far this computer's clock may be ahead of the mail server's, which says when a message was received. */
        const val CLOCKS_APART = 5 * 60_000L
    }
}
