package org.liberationdata.mail.gmail

import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode

/**
 * What Mail asks of a thread: each field left null leaves that alone. Undo isn't one: see [ThreadChanger.undo].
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

/** A change Gmail wouldn't make: its message says why, in words. [gone]: as the conversation or message was moved or deleted since (#859). */
class ChangeFailedException(message: String, val gone: Boolean = false) : RuntimeException(message)

/** Makes [ThreadChange]s at an account's provider; a refusal is a [ChangeFailedException] saying why, in words. */
interface ThreadChanger {
    /**
     * [did] is told what is done to each message, so a change made in part can be taken back too: also one whose answer
     * was lost, as it may have been made, and taking back what wasn't changes nothing.
     */
    fun apply(threadId: String, change: ThreadChange, deadline: Long? = null, did: (Did) -> Unit = {})

    /**
     * Takes back what a change [did], and only that (#336, #337): each message as it was, in what the change changed of
     * it, a message moved only if it is still where the change put it. What came since (a reply, a flag) stays.
     */
    fun undo(did: List<Did>, deadline: Long? = null)
}

/**
 * Makes [ThreadChange]s in Gmail, then stores the thread's labels as Gmail has them afterwards, so what Mail shows is
 * what Gmail holds (and the next sync agrees). Every call is a label change, safe to repeat: a retry or a second
 * click does no harm. With nobody [waited] for (a rule's changes: only a move to Primary, and its undo), they go behind
 * the calls of whoever waits, and by the categories Gmail has now, as the store may not have heard of a change yet.
 */
class ThreadChanges(private val store: MailStore, private val gmail: GmailClient, private val waited: Boolean = true) : ThreadChanger {

    /**
     * Makes [change] in the thread's Gmail. [deadline] (System.nanoTime) is when the app stops waiting: no call to
     * Gmail starts after it, so none can land after the window has put the thread back (and after a later change
     * of it); the labels are still read back for [READ_BACK] more, so a write that went through shows.
     */
    override fun apply(threadId: String, change: ThreadChange, deadline: Long?, did: (Did) -> Unit) {
        if (change.isEmpty) return
        val thread = store.thread(threadId) ?: throw ChangeFailedException("That conversation is gone.", gone = true)
        val messages = store.messagesOf(listOf(threadId)).sortedWith(compareBy({ it.at ?: 0 }, { it.id }))
        val live = messages.filter { m -> m.labelIds.orEmpty().none { it == Gmail.TRASH || it == Gmail.SPAM } }
        // Not a draft where there is mail: a draft's labels go with it when it is sent or discarded.
        val latest = (live.filter { Gmail.DRAFT !in it.labelIds.orEmpty() }.ifEmpty { live }.ifEmpty { messages }).lastOrNull()
        val t = thread.providerId
        // A Gmail thread split here ([org.liberationdata.mail.store.Splits]) is changed a message at a time, so a change
        // reaches only the messages this conversation shows: Gmail's own thread stays as it is.
        val split = store.sharesProviderThread(thread)
        // As the store has them: what each message is given or loses, noted for Undo before it is asked for.
        val labels = messages.associateTo(HashMap()) { it.id to it.labelIds.orEmpty().toMutableSet() }
        fun note(these: List<MessageNode>, add: List<String> = emptyList(), remove: List<String> = emptyList()) = these.forEach { m ->
            val now = labels.getValue(m.id)
            val from = placeOf(now)
            val (added, removed) = add.toSet() - now to (remove.toSet() intersect now)
            now += added
            now -= removed
            val d = Did(m.id, m.providerId, added, removed, from, placeOf(now))
            if (d.added.isNotEmpty() || d.removed.isNotEmpty()) did(d)
        }
        fun modify(add: List<String> = emptyList(), remove: List<String> = emptyList()) {
            if (split) messages.forEach { note(listOf(it), add, remove); gmail.modifyMessage(it.providerId, add, remove, deadline, waited) }
            else {
                note(messages, add, remove)
                gmail.modifyThread(t, add, remove, deadline, waited)
            }
        }
        /** Gmail takes a message to the Trash out of the Inbox and Spam. */
        val outOf = listOf(Gmail.INBOX, Gmail.SPAM)
        /**
         * Before the messages go to the Trash or Spam ([label]), Gmail is asked what the thread holds: a reply it had
         * before Mail did goes too (not where the thread is split here), and is noted for Undo to bring back; a message the person had put there already,
         * which Mail hasn't heard of yet, isn't, so Undo leaves it there. A rule's move to Primary asks so too.
         */
        fun askFirst(label: String, loses: Collection<String> = outOf) {
            for ((id, has) in gmail.threadLabels(t, deadline, waited).orEmpty()) {
                val m = Ids.message(thread.account, id)
                if (m in labels) labels[m] = has.toMutableSet()
                else if (!split && (label !in has || (!waited && has.any { it in loses }))) did(Did(m, id, setOf(label) - has, has intersect loses.toSet() - label, placeOf(has), placeOf(has + label)))
            }
        }
        making(t, thread.account, messages, deadline) {
            when (change.mailbox) {
                "trash" -> {
                    askFirst(Gmail.TRASH)
                    if (split) messages.forEach { note(listOf(it), listOf(Gmail.TRASH), outOf); gmail.trashMessage(it.providerId, deadline) }
                    else {
                        note(messages, listOf(Gmail.TRASH), outOf)
                        gmail.trashThread(t, deadline)
                    }
                }
                "spam" -> {
                    askFirst(Gmail.SPAM)
                    modify(add = listOf(Gmail.SPAM), remove = listOf(Gmail.INBOX))
                }
                "inbox", "archive" -> {
                    if (thread.mailbox == "trash") {
                        if (split) messages.filter { Gmail.TRASH in it.labelIds.orEmpty() }.forEach { note(listOf(it), remove = listOf(Gmail.TRASH)); gmail.untrashMessage(it.providerId, deadline) }
                        else {
                            note(messages, remove = listOf(Gmail.TRASH))
                            gmail.untrashThread(t, deadline)
                        }
                    }
                    val notJunk = if (messages.any { Gmail.SPAM in it.labelIds.orEmpty() }) listOf(Gmail.SPAM) else emptyList()
                    if (change.mailbox == "inbox") modify(add = listOf(Gmail.INBOX), remove = notJunk) else modify(remove = listOf(Gmail.INBOX) + notJunk)
                }
            }
            when (change.unread) {
                true -> latest?.let { note(listOf(it), listOf(Gmail.UNREAD)); gmail.modifyMessage(it.providerId, add = listOf(Gmail.UNREAD), deadline = deadline, waited = waited) }
                false -> modify(remove = listOf(Gmail.UNREAD))
                null -> {}
            }
            when (change.flagged) {
                true -> latest?.let { note(listOf(it), listOf(Gmail.STARRED)); gmail.modifyMessage(it.providerId, add = listOf(Gmail.STARRED), deadline = deadline, waited = waited) }
                false -> modify(remove = listOf(Gmail.STARRED))
                null -> {}
            }
            when (change.quiet) {
                "none" -> {
                    if (!waited) askFirst(Gmail.PERSONAL, QUIET_CATEGORIES)
                    modify(add = listOf(Gmail.PERSONAL), remove = QUIET_CATEGORIES)
                }
                "newsletter" -> modify(add = listOf(Gmail.PROMOTIONS), remove = QUIET_CATEGORIES + Gmail.PERSONAL - Gmail.PROMOTIONS)
                "notification" -> modify(add = listOf(Gmail.UPDATES), remove = QUIET_CATEGORIES + Gmail.PERSONAL - Gmail.UPDATES)
            }
        }
    }

    /**
     * Gmail is asked where the messages are now, not the store: that may not have heard yet of one moved or deleted on
     * another device, nor of a reply the change took along.
     */
    override fun undo(did: List<Did>, deadline: Long?) {
        if (did.isEmpty()) return
        val stored = store.messages(did.map { it.message }.distinct())
        // All of one Gmail thread, though it may have been split here since.
        val thread = stored.firstNotNullOfOrNull { store.thread(it.threadId) } ?: throw ChangeFailedException(GONE, gone = true)
        making(thread.providerId, thread.account, stored, deadline) {
            val now = gmail.threadLabels(thread.providerId, deadline, waited).orEmpty()
            // One deleted since (a draft saved again is another message) has nothing to put back.
            val there = did.filter { it.providerId in now }
            if (there.isEmpty()) throw ChangeFailedException(GONE, gone = true)
            // Moved again since, by another app or a later step: it stays there.
            val stay = there.groupBy { it.providerId }.filter { (id, its) -> placeOf(now.getValue(id)) != its.last().to }
            // The last done first.
            for (d in there.asReversed()) {
                // A rule's is taken back long after: a message filed elsewhere in Gmail since stays there.
                if (!waited && !d.stillPrimary(now.getValue(d.providerId))) continue
                val stays = d.providerId in stay
                takeBack(d.providerId, if (stays) d.copy(added = d.added - PLACES, removed = d.removed - PLACES) else d, deadline)
            }
            // Not one the step didn't move, nor one back already where the step had it from.
            if (stay.any { (id, its) -> its.first().from != its.last().to && placeOf(now.getValue(id)) != its.first().from }) throw ChangeFailedException(Steps.MOVED_SINCE)
        }
    }

    /** The reverse of [did] on Gmail's message [id]. */
    private fun takeBack(id: String, did: Did, deadline: Long?) {
        if (Gmail.TRASH in did.added) gmail.untrashMessage(id, deadline)
        val add = did.removed - Gmail.TRASH
        val remove = did.added - Gmail.TRASH
        if (add.isNotEmpty() || remove.isNotEmpty()) gmail.modifyMessage(id, add, remove, deadline, waited)
        if (Gmail.TRASH in did.removed) gmail.trashMessage(id, deadline)
    }

    /** [block], its calls to Gmail for thread [t] ([messages] of it): a refusal said in words, and what Gmail holds then stored. */
    private fun making(t: String, account: String, messages: List<MessageNode>, deadline: Long?, block: () -> Unit) {
        try {
            block()
        } catch (e: GmailException) {
            // The sign-in withdrawn: the caller says so, as a send does.
            if (e.status == 401) throw e
            throw if (e.status == 404) ChangeFailedException(GONE, gone = true) else ChangeFailedException("Gmail didn't make the change (HTTP ${e.status}).")
        } catch (e: SendTooSlowException) {
            throw ChangeFailedException(TOO_SLOW)
        } finally {
            // What Gmail holds now, whatever went through: a change half made shows as half made. Not over labels a sync
            // wrote while they were read: those may be newer, and are left for the sync to set right.
            store.askThenWrite({ runCatching { gmail.threadLabels(t, deadline?.let { it + READ_BACK.toNanos() }, waited) }.getOrNull() }) { now, changedHere ->
                if (now != null) store.setLabels(account, now.mapKeys { (id, _) -> Ids.message(account, id) }.filterKeys { id -> id !in changedHere && messages.any { it.id == id } })
            }
        }
    }

    companion object {
        private const val GONE = "That conversation is gone from Gmail."

        /** The labels that say where a message is; none of them, it is archived. */
        private val PLACES = setOf(Gmail.INBOX, Gmail.TRASH, Gmail.SPAM)
        private fun placeOf(labels: Collection<String>) = when {
            Gmail.TRASH in labels -> FolderRole.TRASH
            Gmail.SPAM in labels -> FolderRole.JUNK
            Gmail.INBOX in labels -> FolderRole.INBOX
            else -> FolderRole.ARCHIVE
        }
        private val QUIET_CATEGORIES = listOf(Gmail.PROMOTIONS) + Gmail.NOTIFICATIONS

        /** How long past the deadline Gmail's labels are still read back, for the window to load the thread as it is. */
        val READ_BACK: java.time.Duration = java.time.Duration.ofSeconds(8)

        /** Why a thread failed when Gmail answered too slowly to change it in time. */
        const val TOO_SLOW = "Gmail was too slow to answer just now."
    }
}
