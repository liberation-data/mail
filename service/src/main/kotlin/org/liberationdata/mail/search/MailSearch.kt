package org.liberationdata.mail.search

import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.FileKind
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.PageCursor
import org.liberationdata.mail.store.ThreadNode
import org.liberationdata.mail.store.facts
import org.liberationdata.mail.store.live
import java.time.Instant

/*
 * The mail search, in the service: words, and what narrows them (who from, when, unread, flagged, a kind of file), or
 * only those. It narrows before its limit, over the whole store, so "invoice June" isn't looked for in the best few
 * matches alone (#135). What narrows means what it does in the app's own `search` (src/search.ts): unread and flagged
 * are the conversation's; the sender, the date and the kind are to be met by one message.
 */

/** The kinds of file a search names, as the app's `Filters['has']` (src/search.ts): a photo or a PDF as [FileKind] decides, or any file. */
enum class HasFile(val id: String, private val kind: FileKind?) {
    PHOTO("photo", FileKind.PHOTO), PDF("pdf", FileKind.PDF), ATTACHMENT("attachment", null);

    fun takes(a: AttachmentNode): Boolean = a.listed == true && (kind == null || FileKind.of(a.mimeType, a.name) == kind)

    companion object {
        fun of(id: String): HasFile? = entries.firstOrNull { it.id == id }
    }
}

/** What narrows a search: [from] any of these addresses, from [since] and before [until] (epoch millis), and the rest. */
data class Narrow(
    val from: Set<String> = emptySet(),
    val since: Long? = null,
    val until: Long? = null,
    val unread: Boolean = false,
    val flagged: Boolean = false,
    val kind: HasFile? = null,
) {
    /** Whether a message has the sender and the date, outside the Trash and Spam. */
    fun takes(m: MessageNode): Boolean {
        val at = m.at ?: return false
        return m.facts().live() && (from.isEmpty() || m.fromEmail in from) && (since == null || at >= since) && (until == null || at < until)
    }

    fun takes(t: ThreadNode): Boolean =
        t.mailbox != null && t.mailbox != "trash" && t.mailbox != "spam" && (!unread || t.unread == true) && (!flagged || t.flagged == true)

    companion object {
        val NOTHING = Narrow()

        /** As GET /api/search's parameters give it; an [IllegalArgumentException] names one it can't read, which would otherwise find too much. */
        fun of(q: Map<String, String>): Narrow {
            val from = q["from"].orEmpty().split(',').map { it.trim().lowercase() }.filter { '@' in it }.take(20).toSet()
            require(from.isNotEmpty() || q["from"].isNullOrBlank()) { "bad from" }
            return Narrow(
                from = from,
                since = time(q, "since"),
                until = time(q, "until"),
                unread = on(q, "unread"),
                flagged = on(q, "flagged"),
                kind = q["kind"]?.let { requireNotNull(HasFile.of(it)) { "unknown kind" } },
            )
        }

        private fun time(q: Map<String, String>, name: String): Long? =
            q[name]?.let { requireNotNull(runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()) { "bad $name" } }

        private fun on(q: Map<String, String>, name: String): Boolean = q[name]?.let { require(it == "1") { "bad $name" } } != null
    }
}

/**
 * [candidates]: how many of the index's best matches a narrowed search looks through. [batch] and [scan]: with no words,
 * how many messages or files are read at a time, newest first, and at most, so a rare sender's photo doesn't read a whole
 * mailbox in one request. A batch is bigger than Media's, as each read of one goes through all of the account's messages.
 */
class MailSearch(
    private val store: MailStore,
    private val index: Search?,
    private val candidates: Int = CANDIDATES,
    private val batch: Int = 1_000,
    private val scan: Int = 10_000,
) {
    /**
     * A thread found, by its best message (with no words, its newest) of [messages], those that match. [files]: those
     * found in it, when files were searched for by words.
     */
    data class Found(
        val thread: ThreadNode,
        val score: Double,
        val messageId: String,
        val passage: String? = null,
        val messages: Set<String> = setOf(messageId),
        val files: Set<String>? = null,
    )

    /**
     * At most [limit] threads of [accounts], each once: with words, those that hold them, best first ([files], or a kind
     * asked for: threads with files found); with none, newest first, and nothing when nothing narrows either.
     */
    fun find(accounts: Set<String>, words: String, narrow: Narrow, limit: Int, files: Boolean = false): List<Found> = when {
        words.isBlank() -> newest(accounts, narrow, limit)
        files || narrow.kind != null -> files(accounts, words, narrow, limit)
        else -> messages(accounts, words, narrow, limit)
    }

    /** Best first: each thread by its best message, with that message's passage. */
    private fun messages(accounts: Set<String>, words: String, narrow: Narrow, limit: Int): List<Found> {
        val hits = index?.search(words, if (narrow == Narrow.NOTHING) limit * 5 else candidates).orEmpty()
        // A part at a time: the best few hundred mostly fill the limit, and no more are looked up then.
        return hits.asSequence().chunked(500).flatMap { some ->
            val threads = threadsOf(store.messages(some.map { it.messageId }), accounts, narrow)
            some.mapNotNull { h -> threads[h.messageId]?.let { Found(it, h.score, h.messageId, h.passage) } }
        }.distinctBy { it.thread.id }.take(limit).toList()
    }

    /**
     * Threads with files, best first. A file whose name holds the words counts fully; the files on a message whose text
     * holds them count half, so "invoices" finds Invoice_0412.pdf before a PDF on a message that mentions invoices.
     */
    private fun files(accounts: Set<String>, words: String, narrow: Narrow, limit: Int): List<Found> {
        val most = if (narrow == Narrow.NOTHING) limit * 3 else candidates
        val byName = index?.searchFiles(words, most).orEmpty()
        val byText = index?.search(words, most).orEmpty()
        val threads = threadsOf(store.messages((byName.map { it.messageId } + byText.map { it.messageId }).distinct()), accounts, narrow)
        val files = store.attachmentsOf(threads.keys).mapValues { (_, all) -> all.filter((narrow.kind ?: HasFile.ATTACHMENT)::takes).map { it.id } }
        val found = byName.filter { it.attachmentId in files[it.messageId].orEmpty() }
            .map { h -> Found(threads.getValue(h.messageId), h.score, h.messageId, files = setOf(h.attachmentId)) } +
            byText.filter { files[it.messageId].orEmpty().isNotEmpty() }
                .map { h -> Found(threads.getValue(h.messageId), h.score * 0.5, h.messageId, h.passage, files = files.getValue(h.messageId).toSet()) }
        return found.groupBy { it.thread.id }.values
            .map { all -> all.maxBy { it.score }.copy(messages = all.mapTo(LinkedHashSet()) { it.messageId }, files = all.flatMapTo(LinkedHashSet()) { it.files.orEmpty() }) }
            .sortedByDescending { it.score }.take(limit)
    }

    /**
     * Newest first, with no words: read from the listed files when a kind is asked for, else from the messages for a
     * sender or a date, else from the threads. No score but order.
     */
    private fun newest(accounts: Set<String>, narrow: Narrow, limit: Int): List<Found> {
        val matches = when {
            narrow.kind != null || narrow.from.isNotEmpty() || narrow.since != null || narrow.until != null -> matching(accounts, narrow, limit)
            narrow.unread || narrow.flagged -> store.markedThreads(accounts, narrow.unread, narrow.flagged, limit).associateWith { setOf(it.latestMessageId.orEmpty()) }
            else -> emptyMap()
        }
        return matches.entries.sortedWith { a, b -> PageCursor.NEWEST_FIRST.compare(a.key, b.key) }
            .mapIndexed { i, (thread, messages) -> Found(thread, (matches.size - i).toDouble(), messages.first(), messages = messages) }
    }

    /** The threads of the newest messages that match, until there are [limit] or [scan] are read, each with its messages that do, newest first. */
    private fun matching(accounts: Set<String>, narrow: Narrow, limit: Int): Map<ThreadNode, Set<String>> {
        val threads = HashMap<String, ThreadNode>()
        val found = LinkedHashMap<String, LinkedHashSet<String>>()
        var cursor = narrow.until?.let(PageCursor::before)
        var read = 0
        while (found.size < limit && read < scan) {
            val asked = minOf(batch, scan - read)
            val size: Int
            val messages: List<MessageNode>
            if (narrow.kind != null) {
                val files = store.listedFiles(accounts, cursor, asked)
                size = files.size
                files.lastOrNull()?.let { cursor = PageCursor(it.at ?: 0, it.id) }
                messages = store.messages(files.filter(narrow.kind::takes).map { it.messageId }.distinct())
            } else {
                messages = store.newestMessages(accounts, narrow.from, narrow.since, cursor, asked)
                size = messages.size
                messages.lastOrNull()?.let { cursor = PageCursor(it.at ?: 0, it.id) }
            }
            read += size
            val held = threadsOf(messages, accounts, narrow)
            for (m in messages.sortedWith(compareByDescending<MessageNode> { it.at ?: 0 }.thenByDescending { it.id })) {
                val t = held[m.id] ?: continue
                if (t.id !in found && found.size == limit) continue
                threads[t.id] = t
                found.getOrPut(t.id) { LinkedHashSet() }.let { if (it.size < PER_THREAD) it += m.id }
            }
            // The last of them, or (files, which are read whatever their date) past the date asked for.
            if (size < asked || (narrow.since != null && cursor!!.at < narrow.since)) break
        }
        return found.entries.associate { (id, messages) -> threads.getValue(id) to messages }
    }

    /**
     * The thread of each of [messages] that matches, by the message's id, where the thread matches too. It is the one the
     * message is in now: a split moves messages to another thread, which the index doesn't know.
     */
    private fun threadsOf(messages: List<MessageNode>, accounts: Set<String>, narrow: Narrow): Map<String, ThreadNode> {
        val matching = messages.filter(narrow::takes)
        val threads = store.threadsById(matching.map { it.threadId }.distinct()).filter { it.account in accounts && narrow.takes(it) }.associateBy { it.id }
        return matching.mapNotNull { m -> threads[m.threadId]?.let { m.id to it } }.toMap()
    }

    companion object {
        /**
         * The best matches a narrowed search looks through: enough that a month of a common word is in them, few enough to
         * look up as the person types.
         */
        const val CANDIDATES = 4_000
        /** The matching messages of one thread that are named: as many as a thread is sent with (ApiServer.render). */
        private const val PER_THREAD = 30
    }
}
