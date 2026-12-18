package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.Ids

/**
 * Thread ids for conversations split by the person ([SplitNode]). A message moved to a new conversation, and every
 * message that answers it by its headers (In-Reply-To, References), goes into a **part** of its provider thread:
 * `<provider thread's node id>:s:<the split message's provider id>`. A part is a thread of its own in the store, so
 * the list shows it as a row of its own, and the provider's thread stays as the provider has it (Gmail's threadId is
 * never changed on the server). Threads join a conversation only with threads of the same split ([sideOf]): a reply
 * to a split-off message, which names the messages before it in its References too, joins the split-off part and
 * not the conversation it left.
 */
object Splits {
    private const val MARK = ":s:"

    /** The provider's own thread a thread id is, or is a part of. */
    fun base(threadId: String): String = threadId.substringBefore(MARK)

    /** The provider's thread id (Gmail's threadId; an IMAP message's own) of a thread node id, part or not. */
    fun providerThread(threadId: String): String = base(threadId).substringAfterLast(":t:")

    /** The part of [threadId]'s provider thread that holds the messages of [split] (a split message's node id). */
    fun part(threadId: String, split: String): String = base(threadId) + MARK + split.substringAfterLast(":m:")

    /** The split whose part [threadId] is (its message's node id), or null for a provider's thread. */
    fun sideOf(threadId: String): String? {
        if (MARK !in threadId) return null
        val account = Ids.accountOf(threadId) ?: return null
        return Ids.message(account, threadId.substringAfter(MARK))
    }
}
