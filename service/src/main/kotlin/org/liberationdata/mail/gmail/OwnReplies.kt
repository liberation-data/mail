package org.liberationdata.mail.gmail

import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.Splits

/**
 * Marks read, as it arrives, a reply sent from one of the user's own addresses into another of their accounts: a
 * follow-up sent from one account lands in the other as new mail, and the conversation the user just answered would
 * show as unread. Only a reply with someone else on it counts: a note or reminder to themselves (a new message,
 * or one with only their own addresses on it) stays unread, as it is meant to be seen.
 *
 * Runs on mail the incremental sync, or a first sync's look for new mail, brings, never on what a first sync lists: it never sweeps old mail. The change is an
 * ordinary mark-read in Gmail, so Mark as Unread takes it back.
 *
 * From is all it goes by, and Gmail delivers mail that only claims to be from the user: a stranger's spoof that joins
 * a thread the user is in, with someone else on it, would be marked read too. Mail Gmail puts in Spam (where a spoof
 * that fails its checks goes) or Trash is left alone, and the rule only ever marks read: nothing is moved or deleted.
 */
class OwnReplies(
    private val store: MailStore,
    private val gmail: GmailClient,
    /** Every address of Mail's accounts, signed in or out (still the user's own), lowercased. */
    private val own: () -> Set<String>,
    /** The user's setting: Settings › Accounts. */
    private val enabled: () -> Boolean,
    private val log: (String) -> Unit = ::println,
) {
    /** The messages of [arrived] the rule marks read: from the user, unread, a reply in a known thread, someone else on it. */
    fun chosen(arrived: List<ParsedMessage>): List<ParsedMessage> {
        val mine = own()
        val candidates = arrived.filter { p ->
            val from = p.from?.email?.lowercase()
            val labels = p.node.labelIds.orEmpty()
            from != null && from in mine &&
                Gmail.UNREAD in labels && Gmail.SPAM !in labels && Gmail.TRASH !in labels &&
                (p.to + p.cc).any { it.email.lowercase() !in mine }
        }
        if (candidates.isEmpty()) return emptyList()
        val threads = candidates.map { it.node.threadId }.toSet()
        val byThread = store.messagesOf(threads).groupBy { it.threadId }
        // During a first sync, threads with a message listed and not fetched yet. That may be one from after this one (both
        // came as the listing began), so only for a message whose own headers say it answers another.
        val toCome = store.threadsToCome(threads)
        // A reply: its thread already held a message from before it, or has one to come.
        return candidates.filter { p ->
            val at = p.node.at ?: return@filter false
            byThread[p.node.threadId].orEmpty().any { it.id != p.node.id && (it.at ?: Long.MAX_VALUE) < at } ||
                (p.node.inReplyTo != null && (p.node.threadId in toCome || answersUnlisted(p.node, at)))
        }
    }

    /**
     * Whether [m], which says it answers a message, is in a thread with one from before it ([at]) that Mail hasn't heard of yet:
     * Gmail is asked, only while the mailbox is still being listed, some minutes for a new account, as its newest headers
     * come meanwhile. One from after it doesn't count, as in [chosen]: what it answers may never have come to this account.
     */
    private fun answersUnlisted(m: MessageNode, at: Long): Boolean = store.account(m.account)?.phase == "listing" && try {
        gmail.threadTimes(Splits.providerThread(m.threadId)).orEmpty().any { (id, came) -> id != m.providerId && came < at }
    } catch (e: InterruptedException) {
        // Signing out, or Mail closing: nothing more is asked, or marked.
        throw e
    } catch (e: Exception) {
        log("Couldn't look for what an own reply answers (${e.javaClass.simpleName})")
        false
    }

    /**
     * Marks [chosen] read in Gmail, then in the store. A failure is logged (its class only) and left unread; it never
     * fails the sync that told it.
     */
    fun arrived(account: String, arrived: List<ParsedMessage>) {
        var marked = 0
        try {
            if (!enabled()) return
            for (p in chosen(arrived)) {
                try {
                    gmail.modifyMessage(p.node.providerId, remove = listOf(Gmail.UNREAD))
                    marked++
                    val now = store.labelsOf(listOf(p.node.id))[p.node.id] ?: continue
                    store.setLabels(account, mapOf(p.node.id to now - Gmail.UNREAD))
                } catch (e: Exception) {
                    log("Couldn't mark an own reply read in ${Ids.emailOf(account)} (${e.javaClass.simpleName})")
                }
            }
        } catch (e: Exception) {
            log("Couldn't look for own replies in ${Ids.emailOf(account)} (${e.javaClass.simpleName})")
        } finally {
            if (marked > 0) log("Marked $marked own ${if (marked == 1) "reply" else "replies"} read in ${Ids.emailOf(account)}")
        }
    }
}
