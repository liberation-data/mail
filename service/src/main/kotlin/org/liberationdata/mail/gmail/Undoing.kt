package org.liberationdata.mail.gmail

import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.store.quietOf

/**
 * What a change did to one message ([ThreadChanger.apply]), kept for its Undo: the labels it was given and those it lost,
 * `UNREAD` and `STARRED` for read and flagged whatever the provider (sent mail marked unread on IMAP too, which the store
 * never shows so); and the place it went from and to: a folder, or on Gmail what its labels make it (none of them, Archive).
 */
data class Did(
    val message: String,
    val providerId: String,
    val added: Set<String> = emptySet(),
    val removed: Set<String> = emptySet(),
    val from: FolderRole? = null,
    val to: FolderRole? = null,
) {
    /** For a move to Primary: whether the message, with [labels] now, is still as it left it, not filed elsewhere since. */
    fun stillPrimary(labels: Set<String>): Boolean = quietOf(labels) == null && labels.containsAll(added)
}

/**
 * What each step the window made did, by the step's id and thread, for Undo to take back just that (#336, #337): the
 * messages it changed, in what it changed of them. Kept in memory, the latest [most] steps: once Mail has restarted
 * there is nothing to go by, and Undo says so rather than guess.
 */
class Steps(private val most: Int = 500) {
    private val kept = LinkedHashMap<String, HashMap<String, MutableList<Did>>>()

    /** [step] is about to change [thread]: gives where to note what it does. Asked again (it waited for the keyring), it goes on noting. */
    @Synchronized
    fun begin(step: String, thread: String): (Did) -> Unit {
        val did = kept.getOrPut(step) { HashMap() }.getOrPut(thread) { ArrayList() }
        while (kept.size > most) kept.remove(kept.keys.first())
        return { synchronized(this) { did += it } }
    }

    /** What [step] did in [thread], in order: nothing, if it changed nothing there; null when it isn't known. */
    @Synchronized
    fun of(step: String, thread: String): List<Did>? = kept[step]?.get(thread)?.toList()

    /** [step] is taken back in [thread]: asked again (the answer was lost), there is nothing more to do. */
    @Synchronized
    fun undone(step: String, thread: String) {
        kept[step]?.get(thread)?.clear()
    }

    companion object {
        const val FORGOTTEN = "Can’t undo this now: Mail restarted since."

        /** Said of a message left where it was moved after the step (#353): the rest is taken back. */
        const val MOVED_SINCE = "A message was moved since, so Undo left it where it is."
    }
}
