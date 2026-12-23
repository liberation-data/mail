package org.liberationdata.mail.search

import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.FileKind
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.ThreadNode
import org.liberationdata.mail.store.facts
import org.liberationdata.mail.store.live
import java.time.Instant

/*
 * The mail search, in the service: words, and what narrows them (who from, when, unread, flagged, a kind of file), or
 * only those. It narrows before its limit, over the whole store, so "invoice June" isn't looked for in the best few
 * matches alone (#135). What narrows means what it does in the app's own `search` (src/search.ts): unread and flagged
 * are the conversation's; the sender, the date and the kind are to be met by one message.
 *
 * With words, every match is found, by one score of the words and how recent ([SearchIndex.ranking]), and given a page
 * at a time (#285): a page from an [offset] in threads is the same threads that one long page would have there, so
 * pages one after another hold each thread once, none left out.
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
 * [candidates]: how many of the index's best matches, of the dates asked for, a narrowed search looks through. [scan]: with no words, how many
 * messages' or files' ids are read, newest first: in one or two reads, as each goes through all of the accounts' own.
 * [batch]: how many messages of those, or of the index's matches, are then read whole at a time, until the limit is filled.
 */
class MailSearch(
    private val store: MailStore,
    private val index: Search?,
    private val candidates: Int = CANDIDATES,
    private val batch: Int = 500,
    private val scan: Int = 100_000,
) {
    /**
     * A thread found, by its best message (with no words, its newest) of [messages], those that match. [files]: those
     * found in it, when files were searched for by words. [byName]: its best is a file by its name, which has no passage.
     */
    data class Found(
        val thread: ThreadNode,
        val score: Double,
        val messageId: String,
        val passage: String? = null,
        val messages: Set<String> = setOf(messageId),
        val files: Set<String>? = null,
        val byName: Boolean = false,
    )

    /**
     * At most [limit] threads of [accounts], each once, after the first [offset] of them: with words, those that hold
     * them, best first ([files], or a kind asked for: threads with files found), ranked as of [now]; with none, newest
     * first, and nothing when nothing narrows either.
     */
    fun find(
        accounts: Set<String>,
        words: String,
        narrow: Narrow,
        limit: Int,
        files: Boolean = false,
        offset: Int = 0,
        now: Long = System.currentTimeMillis(),
    ): List<Found> = when {
        words.isBlank() -> newest(accounts, narrow, offset + limit).drop(offset)
        files || narrow.kind != null -> withPassages(words, files(accounts, words, narrow, offset + limit).drop(offset))
        else -> withPassages(words, messages(accounts, words, narrow, limit, offset, now))
    }

    /**
     * A search with words as far as it has been read: the threads found, in order, each once, and how many of the
     * index's matches ([ranking]) were read for them.
     */
    private class Reading(val ranking: Lazy<Ranking>) {
        val found = ArrayList<Found>()
        val seen = HashSet<String>()
        var read = 0
        var done = false
    }

    /** The searches being paged, the last [READINGS] (most recently asked last), by what they are and the time ranked as of. */
    private val readings = object : LinkedHashMap<List<Any>, Reading>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<Any>, Reading>) = size > READINGS
    }

    /**
     * Best first: each thread by its best message, with that message's passage. Every match, when nothing narrows: the
     * index's are read [batch] at a time until the page is filled; narrowed, its best [candidates] of the dates asked for. A page after the
     * first goes on from where the one before it stopped reading (kept for the [READINGS] last searches), so scrolling
     * on costs a page's reading, not all that came before; a search no longer kept is read again from its start, which
     * gives the same threads while the mail is the same.
     */
    private fun messages(accounts: Set<String>, words: String, narrow: Narrow, limit: Int, offset: Int, now: Long): List<Found> {
        val index = index ?: return emptyList()
        val most = if (narrow == Narrow.NOTHING) Int.MAX_VALUE else candidates
        val key = listOf(accounts, words, narrow, now)
        // A first page is read afresh: the same search asked again (more mail since) isn't answered from before.
        val r = synchronized(readings) { (if (offset > 0) readings[key] else null) ?: Reading(lazy { index.ranking(words, now, narrow.since, narrow.until) }).also { readings[key] = it } }
        synchronized(r) {
            while (!r.done && r.found.size < offset + limit) {
                val n = minOf(batch, most - r.read)
                val some = if (n > 0) r.ranking.value.next(n) else null
                if (some == null) {
                    r.done = true
                    break
                }
                r.read += n
                val threads = threadsOf(store.messages(some.map { it.messageId }), accounts, narrow)
                for (h in some) {
                    val t = threads[h.messageId] ?: continue
                    if (r.seen.add(t.id)) r.found += Found(t, h.score, h.messageId, h.passage)
                }
            }
            return r.found.drop(offset).take(limit)
        }
    }

    /** [found], each with its best message's passage: made for these alone, not for every match looked through. */
    private fun withPassages(words: String, found: List<Found>): List<Found> {
        val passages = index?.passages(words, found.filterNot { it.byName }.map { it.messageId }).orEmpty()
        return found.map { f -> if (f.byName) f else f.copy(passage = passages[f.messageId] ?: f.passage) }
    }

    /**
     * Threads with files, best first. A file whose name holds the words counts fully; the files on a message whose text
     * holds them count half, so "invoices" finds Invoice_0412.pdf before a PDF on a message that mentions invoices.
     */
    private fun files(accounts: Set<String>, words: String, narrow: Narrow, limit: Int): List<Found> {
        val most = if (narrow == Narrow.NOTHING) limit * 3 else candidates
        val byName = index?.searchFiles(words, most, narrow.since, narrow.until).orEmpty()
        val byText = index?.best(words, most, narrow.since, narrow.until).orEmpty()
        val threads = threadsOf(store.messages((byName.map { it.messageId } + byText.map { it.messageId }).distinct()), accounts, narrow)
        val files = store.attachmentsOf(threads.keys).mapValues { (_, all) -> all.filter((narrow.kind ?: HasFile.ATTACHMENT)::takes).map { it.id } }
        val found = byName.filter { it.attachmentId in files[it.messageId].orEmpty() }
            .map { h -> Found(threads.getValue(h.messageId), h.score, h.messageId, files = setOf(h.attachmentId), byName = true) } +
            byText.filter { files[it.messageId].orEmpty().isNotEmpty() }
                .map { h -> Found(threads.getValue(h.messageId), h.score * 0.5, h.messageId, h.passage, files = files.getValue(h.messageId).toSet()) }
        return found.groupBy { it.thread.id }.values
            .map { all -> all.maxBy { it.score }.copy(messages = all.mapTo(LinkedHashSet()) { it.messageId }, files = all.flatMapTo(LinkedHashSet()) { it.files.orEmpty() }) }
            .sortedByDescending { it.score }.take(limit)
    }

    /**
     * Newest first, with no words: read from the listed files when a kind is asked for, else from the messages for a
     * sender or a date (by each thread's newest matching one), else from the threads. No score but order: the order
     * read, so a longer [limit] only adds to the end, and pages follow on.
     */
    private fun newest(accounts: Set<String>, narrow: Narrow, limit: Int): List<Found> {
        val matches = when {
            narrow.kind != null || narrow.from.isNotEmpty() || narrow.since != null || narrow.until != null -> matching(accounts, narrow, limit)
            narrow.unread || narrow.flagged -> store.markedThreads(accounts, narrow.unread, narrow.flagged, limit).associateWith { setOf(it.latestMessageId.orEmpty()) }
            else -> emptyMap()
        }
        return matches.entries
            .mapIndexed { i, (thread, messages) -> Found(thread, (matches.size - i).toDouble(), messages.first(), messages = messages) }
    }

    /** The threads of the newest messages that match, until there are [limit], each with its messages that do, newest first. */
    private fun matching(accounts: Set<String>, narrow: Narrow, limit: Int): Map<ThreadNode, Set<String>> {
        val marked = if (narrow.unread || narrow.flagged) store.markedThreadIds(accounts, narrow.unread, narrow.flagged) else null
        val threads = HashMap<String, ThreadNode>()
        val found = LinkedHashMap<String, LinkedHashSet<String>>()
        for (some in newestIds(accounts, narrow, all = marked != null).filter { (_, thread) -> marked == null || thread in marked }.chunked(batch)) {
            val held = threadsOf(store.messages(some.map { it.first }), accounts, narrow)
            for ((id) in some) {
                val t = held[id] ?: continue
                if (t.id !in found && found.size == limit) continue
                threads[t.id] = t
                found.getOrPut(t.id) { LinkedHashSet() }.let { if (it.size < PER_THREAD) it += id }
            }
            if (found.size >= limit) break
        }
        return found.entries.associate { (id, messages) -> threads.getValue(id) to messages }
    }

    /**
     * The newest messages with the sender, the date and the kind of file asked for, newest first: each one's id and its
     * thread's. [all]: many may not match, as their threads must too, so they are read at once, not a first few first.
     */
    private fun newestIds(accounts: Set<String>, narrow: Narrow, all: Boolean): Sequence<Pair<String, String>> {
        fun messages(n: Int) = store.newestMessageIds(accounts, narrow.from, narrow.since, narrow.until, n)
        if (narrow.kind != null) {
            val files = store.newestFiles(accounts, narrow.since, narrow.until, scan).filter(narrow.kind::takes)
            // A file names its message, not who sent it.
            if (narrow.from.isEmpty()) return files.mapNotNull { f -> f.threadId?.let { f.messageId to it } }.distinct().asSequence()
            val ids = files.mapTo(HashSet()) { it.messageId }
            return messages(scan).asSequence().filter { it.first in ids }
        }
        if (all) return messages(scan).asSequence()
        // Nearly all match, so the first few batches mostly fill the limit. Mail that came between the two reads only repeats some.
        return sequence {
            val first = minOf(batch * 4, scan)
            val some = messages(first)
            yieldAll(some)
            if (some.size == first && first < scan) yieldAll(messages(scan).drop(first))
        }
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
        /** A month, as the score counts a message's age ([SearchIndex.ranking]): 30 days. */
        const val MONTH = 30L * 24 * 60 * 60 * 1000
        /** The matching messages of one thread that are named: as many as a thread is sent with (ApiServer.render). */
        private const val PER_THREAD = 30
        /** How many searches' pages are kept, to go on from: one per window searching, and a few over. */
        private const val READINGS = 4
    }
}
