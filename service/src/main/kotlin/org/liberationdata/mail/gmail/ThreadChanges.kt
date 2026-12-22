package org.liberationdata.mail.gmail

import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore

/**
 * What Mail asks of a thread: each field left null leaves that alone. Undo is the same request with the old values.
 *
 * - [unread]: false marks every message read; true marks the latest unread (not a draft), as Gmail's own Mark as
 *   Unread does.
 * - [flagged]: true stars the latest message (not a draft); false unstars every one.
 * - [mailbox]: `inbox`, `archive`, `trash` or `spam` (junk). Out of the Trash, the thread gets back the labels it had,
 *   then goes where asked; out of Spam (not junk), it loses that label and goes where asked.
 * - [quiet]: `none` takes it out of Quiet (Gmail's Primary category); `newsletter` or `notification` puts it back
 *   (Promotions, or Updates).
 */
data class ThreadChange(
    val unread: Boolean? = null,
    val flagged: Boolean? = null,
    val mailbox: String? = null,
    val quiet: String? = null,
) {
    init {
        require(mailbox == null || mailbox in MAILBOXES) { "mailbox must be one of $MAILBOXES" }
        require(quiet == null || quiet in QUIET) { "quiet must be one of $QUIET" }
    }

    val isEmpty: Boolean get() = unread == null && flagged == null && mailbox == null && quiet == null

    companion object {
        val MAILBOXES = setOf("inbox", "archive", "trash", "spam")
        val QUIET = setOf("none", "newsletter", "notification")
    }
}

/** A change Gmail wouldn't make: its message says why, in words. */
class ChangeFailedException(message: String) : RuntimeException(message)

/** Makes [ThreadChange]s at an account's provider; a refusal is a [ChangeFailedException] saying why, in words. */
interface ThreadChanger {
    fun apply(threadId: String, change: ThreadChange, deadline: Long? = null)
}

/**
 * Makes [ThreadChange]s in Gmail, then stores the thread's labels as Gmail has them afterwards, so what Mail shows is
 * what Gmail holds (and the next sync agrees). Every call is a label change, safe to repeat: a retry or a second
 * click does no harm.
 */
class ThreadChanges(private val store: MailStore, private val gmail: GmailClient) : ThreadChanger {

    /**
     * Makes [change] in the thread's Gmail. [deadline] (System.nanoTime) is when the app stops waiting: no call to
     * Gmail starts after it, so none can land after the window has put the thread back (and after a later change
     * of it); the labels are still read back for [READ_BACK] more, so a write that went through shows.
     */
    override fun apply(threadId: String, change: ThreadChange, deadline: Long?) {
        if (change.isEmpty) return
        val thread = store.thread(threadId) ?: throw ChangeFailedException("That conversation is gone.")
        val messages = store.messagesOf(listOf(threadId)).sortedWith(compareBy({ it.at ?: 0 }, { it.id }))
        val live = messages.filter { m -> m.labelIds.orEmpty().none { it == Gmail.TRASH || it == Gmail.SPAM } }
        // Not a draft where there is mail: a draft's labels go with it when it is sent or discarded.
        val latest = (live.filter { Gmail.DRAFT !in it.labelIds.orEmpty() }.ifEmpty { live }.ifEmpty { messages }).lastOrNull()
        val t = thread.providerId
        // A Gmail thread split here ([org.liberationdata.mail.store.Splits]) is changed a message at a time, so a change
        // reaches only the messages this conversation shows: Gmail's own thread stays as it is.
        val split = store.sharesProviderThread(thread)
        fun modify(add: List<String> = emptyList(), remove: List<String> = emptyList()) =
            if (split) messages.forEach { gmail.modifyMessage(it.providerId, add, remove, deadline) } else gmail.modifyThread(t, add, remove, deadline)
        try {
            when (change.mailbox) {
                "trash" -> if (split) messages.forEach { gmail.trashMessage(it.providerId, deadline) } else gmail.trashThread(t, deadline)
                "spam" -> modify(add = listOf(Gmail.SPAM), remove = listOf(Gmail.INBOX))
                "inbox", "archive" -> {
                    if (thread.mailbox == "trash") {
                        if (split) messages.filter { Gmail.TRASH in it.labelIds.orEmpty() }.forEach { gmail.untrashMessage(it.providerId, deadline) }
                        else gmail.untrashThread(t, deadline)
                    }
                    val notJunk = if (messages.any { Gmail.SPAM in it.labelIds.orEmpty() }) listOf(Gmail.SPAM) else emptyList()
                    if (change.mailbox == "inbox") modify(add = listOf(Gmail.INBOX), remove = notJunk) else modify(remove = listOf(Gmail.INBOX) + notJunk)
                }
            }
            when (change.unread) {
                true -> latest?.let { gmail.modifyMessage(it.providerId, add = listOf(Gmail.UNREAD), deadline = deadline) }
                false -> modify(remove = listOf(Gmail.UNREAD))
                null -> {}
            }
            when (change.flagged) {
                true -> latest?.let { gmail.modifyMessage(it.providerId, add = listOf(Gmail.STARRED), deadline = deadline) }
                false -> modify(remove = listOf(Gmail.STARRED))
                null -> {}
            }
            when (change.quiet) {
                "none" -> modify(add = listOf(Gmail.PERSONAL), remove = QUIET_CATEGORIES)
                "newsletter" -> modify(add = listOf(Gmail.PROMOTIONS), remove = QUIET_CATEGORIES + Gmail.PERSONAL - Gmail.PROMOTIONS)
                "notification" -> modify(add = listOf(Gmail.UPDATES), remove = QUIET_CATEGORIES + Gmail.PERSONAL - Gmail.UPDATES)
            }
        } catch (e: GmailException) {
            // The sign-in withdrawn: the caller says so, as a send does.
            if (e.status == 401) throw e
            throw ChangeFailedException(if (e.status == 404) "That conversation is gone from Gmail." else "Gmail didn't make the change (HTTP ${e.status}).")
        } catch (e: SendTooSlowException) {
            throw ChangeFailedException(TOO_SLOW)
        } finally {
            // What Gmail holds now, whatever went through: a change half made shows as half made. Not over labels a sync
            // wrote while they were read: those may be newer, and are left for the sync to set right.
            store.watchingLabels { changedHere ->
                runCatching { gmail.threadLabels(t, deadline?.let { it + READ_BACK.toNanos() }) }.getOrNull()?.let { now ->
                    store.alone {
                        store.setLabels(thread.account, now.mapKeys { (id, _) -> Ids.message(thread.account, id) }.filterKeys { id -> id !in changedHere && messages.any { it.id == id } })
                    }
                }
            }
        }
    }

    companion object {
        private val QUIET_CATEGORIES = listOf(Gmail.PROMOTIONS) + Gmail.NOTIFICATIONS

        /** How long past the deadline Gmail's labels are still read back, for the window to load the thread as it is. */
        val READ_BACK: java.time.Duration = java.time.Duration.ofSeconds(8)

        /** Why a thread failed when Gmail answered too slowly to change it in time. */
        const val TOO_SLOW = "Gmail was too slow to answer just now."
    }
}
