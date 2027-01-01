package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.Ids

/**
 * Thread ids for conversations split by the person ([SplitNode]). A message moved to a new conversation, and every
 * message that answers it by its headers (In-Reply-To, References), goes into a **part** of its provider thread:
 * `<provider thread's node id>:s:<the split message's provider id>`. A part is a thread of its own in the store, so
 * the list shows it as a row of its own, and the provider's thread stays as the provider has it (Gmail's threadId is
 * never changed on the server). Threads join a conversation only with threads of the same split ([joinedBy]): a reply
 * to a split-off message, which names the messages before it in its References too, joins the split-off part and
 * not the conversation it left.
 *
 * What the provider has in Spam of a thread whose other messages aren't there is in a part too, its **junk** ([junk]),
 * so Junk lists it and the conversation it says it belongs to doesn't hold it (#856). No split makes that part, nor is
 * it kept: a message is in it only while its labels say so ([MailStore.refreshThreads]). What goes from it to the Trash
 * is in another, [binned], till it leaves the Trash: its labels don't say it was junk any more, only that part does.
 */
object Splits {
    private const val MARK = ":s:"

    /** In place of a split's message: no provider names a message so. */
    private const val JUNK = "junk"
    private const val BINNED = "junk-binned"

    /** The provider's own thread a thread id is, or is a part of. */
    fun base(threadId: String): String = threadId.substringBefore(MARK)

    /** The provider's thread id (Gmail's threadId; an IMAP message's own) of a thread node id, part or not. */
    fun providerThread(threadId: String): String = base(threadId).substringAfterLast(":t:")

    /** The part of [threadId]'s provider thread that holds the messages of [split] (a split message's node id). */
    fun part(threadId: String, split: String): String = base(threadId) + MARK + split.substringAfterLast(":m:")

    /** The part of [threadId]'s provider thread for its messages in Spam, where others of it aren't. */
    fun junk(threadId: String): String = base(threadId) + MARK + JUNK

    /** The part for what was in [junk] and is in the Trash now: listed there on its own, not with the conversation. */
    fun binned(threadId: String): String = base(threadId) + MARK + BINNED

    /** The splits a Mail from before junk parts takes those of [account] for. */
    fun junkAsSplit(account: String): List<String> = listOf(JUNK, BINNED).map { Ids.message(account, it) }

    fun isPart(threadId: String): Boolean = MARK in threadId

    /** Whether [threadId] is a part for junk, in the Trash ([isBinned]) or not. */
    fun isJunk(threadId: String): Boolean = threadId.substringAfter(MARK, "").let { it == JUNK || it == BINNED }

    fun isBinned(threadId: String): Boolean = threadId.substringAfter(MARK, "") == BINNED

    /** What [threadId] may be joined with: threads of the same split, and junk parts only with each other. */
    fun joinedBy(threadId: String): String? = if (isJunk(threadId)) threadId.substringAfter(MARK) else sideOf(threadId)

    /** The split whose part [threadId] is (its message's node id), or null for a provider's thread, or its junk. */
    fun sideOf(threadId: String): String? {
        if (MARK !in threadId || isJunk(threadId)) return null
        val account = Ids.accountOf(threadId) ?: return null
        return Ids.message(account, threadId.substringAfter(MARK))
    }
}
