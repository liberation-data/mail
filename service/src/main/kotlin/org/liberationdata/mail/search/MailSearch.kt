package org.liberationdata.mail.search

import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.FileKind
import org.liberationdata.mail.store.Gmail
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

/**
 * What narrows a search: [from] any of these addresses, from [since] and before [until] (epoch millis), and the rest.
 * [names]: what those times are called, for a search with words: "invoice for November" is one that came in November, or
 * says so and came from [EARLIER] before it to [LATER] after (#6), the next November's not among them.
 */
data class Narrow(
    val from: Set<String> = emptySet(),
    val since: Long? = null,
    val until: Long? = null,
    val unread: Boolean = false,
    val flagged: Boolean = false,
    val kind: HasFile? = null,
    val names: List<String> = emptyList(),
    /** Conversations in the Trash too: a smart mailbox may ask for them (#7). Not a trashed message of one that isn't, which it is shown without. */
    val trash: Boolean = false,
    /** Junk alone, as a search made there is (#850); no other finds any. */
    val junk: Boolean = false,
) {
    /** Whether anything is asked for: [trash] and [junk] alone say where to look, not what for. */
    val narrows: Boolean get() = copy(trash = false, junk = false) != NOTHING

    /** The first and last times a message found may have: the index has looked at what it names. */
    val earliest: Long? get() = if (names.isEmpty()) since else since?.minus(EARLIER)
    val latest: Long? get() = if (names.isEmpty()) until else until?.plus(LATER)

    /** Whether a message has the sender and the date, outside the Trash (unless asked for) and Spam, or in Spam where that is searched. */
    fun takes(m: MessageNode): Boolean {
        val at = m.at ?: return false
        return (if (junk) inSpam(m) else m.facts().live() || inTrash(m)) && (from.isEmpty() || m.fromEmail in from) && earliest.let { it == null || at >= it } && latest.let { it == null || at < it }
    }

    /** Spam moved to the Trash may have both labels: it is in the Trash, as its thread is. */
    private fun inTrash(m: MessageNode): Boolean = trash && Gmail.TRASH in m.labelIds.orEmpty()

    private fun inSpam(m: MessageNode): Boolean = m.labelIds.orEmpty().let { Gmail.SPAM in it && Gmail.TRASH !in it }

    fun takes(t: ThreadNode): Boolean =
        t.mailbox != null && (if (junk) t.mailbox == "spam" else (trash || t.mailbox != "trash") && t.mailbox != "spam") && (!unread || t.unread == true) && (!flagged || t.flagged == true)

    /** Whether [m] is one its thread [t] is shown with: a trashed one only in a thread that is in the Trash. */
    fun shows(t: ThreadNode, m: MessageNode): Boolean = t.mailbox == "trash" || !inTrash(m)

    companion object {
        val NOTHING = Narrow()

        /** The most senders one search names: each is found by the index, and a company in an address book may be many (the app's own, src/source.ts). */
        const val MOST_SENDERS = 100

        private const val DAY = 24L * 60 * 60 * 1000
        /** How long before a month, and after it, mail that names it is taken to mean that one, not another year's (src/search.ts has the same). */
        const val EARLIER = 62 * DAY
        const val LATER = 270 * DAY
        /** The most [names] one search has. */
        private const val MOST_NAMES = 8

        /** As GET /api/search's parameters give it; an [IllegalArgumentException] names one it can't read, which would otherwise find too much. */
        fun of(q: Map<String, String>): Narrow {
            val from = q["from"].orEmpty().split(',').map { it.trim().lowercase() }.filter { '@' in it }.take(MOST_SENDERS).toSet()
            require(from.isNotEmpty() || q["from"].isNullOrBlank()) { "bad from" }
            return Narrow(
                from = from,
                since = time(q, "since"),
                until = time(q, "until"),
                unread = on(q, "unread"),
                flagged = on(q, "flagged"),
                trash = on(q, "trash"),
                junk = on(q, "junk"),
                kind = q["kind"]?.let { requireNotNull(HasFile.of(it)) { "unknown kind" } },
                names = q["names"].orEmpty().split(',').map { it.trim() }.filter { queryWords(it).isNotEmpty() }.take(MOST_NAMES),
            ).also { require(it.names.isEmpty() || (it.since != null && it.until != null)) { "names needs since and until" } }
        }

        private fun time(q: Map<String, String>, name: String): Long? =
            q[name]?.let { requireNotNull(runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()) { "bad $name" } }

        private fun on(q: Map<String, String>, name: String): Boolean = q[name]?.let { require(it == "1") { "bad $name" } } != null
    }
}

/**
 * [candidates]: how many of the index's best matches, of the dates asked for, a narrowed search looks through. [scan]: with
 * no words, how many messages' or files' ids are read at most, newest first. [batch]: how many messages of those, or of the index's matches,
 * are then looked at in one read at most, until the limit is filled. [lookUp]: newest first, how many matches are looked
 * up, at least, before the ids of all the unread, flagged or a sender's are read ([asked]).
 */
class MailSearch(
    private val store: MailStore,
    private val index: Search?,
    private val candidates: Int = CANDIDATES,
    private val batch: Int = 500,
    private val scan: Int = 100_000,
    private val lookUp: Int = 500,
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
     * first, and nothing when nothing narrows either. [newest]: newest first with words too, by each thread's newest match.
     */
    fun find(
        accounts: Set<String>,
        words: String,
        narrow: Narrow,
        limit: Int,
        files: Boolean = false,
        offset: Int = 0,
        now: Long = System.currentTimeMillis(),
        newest: Boolean = false,
    ): List<Found> = withPassages(words, read(accounts, words, narrow, limit, files, offset, now, newest))

    /**
     * How many threads [find] gives newest first, [most] at most: no passages are made, and the reading isn't kept, or
     * a few smart mailboxes counted as mail comes would push out the searches being scrolled through.
     */
    fun count(accounts: Set<String>, words: String, narrow: Narrow, most: Int, files: Boolean = false): Int =
        read(accounts, words, narrow, most, files, 0, System.currentTimeMillis(), newest = true, keep = false).size

    private fun read(accounts: Set<String>, words: String, narrow: Narrow, limit: Int, files: Boolean, offset: Int, now: Long, newest: Boolean, keep: Boolean = true): List<Found> = when {
        words.isBlank() -> inOrder(newest(accounts, narrow.copy(names = emptyList()), limit, offset, now, keep))
        files || narrow.kind != null ->
            if (newest) inOrder(newestFiles(accounts, words, narrow, limit, offset, now, keep)) else files(accounts, words, narrow, offset + limit).drop(offset)
        else -> messages(accounts, words, narrow, limit, offset, now, newest, keep).let { if (newest) inOrder(it) else it }
    }

    /** Newest first, a score says no more than the page's order. */
    private fun inOrder(found: List<Found>): List<Found> = found.mapIndexed { i, f -> f.copy(score = (found.size - i).toDouble()) }

    /**
     * A search as far as it has been read: the threads found, in order, each once. [more] reads on, about as many matches
     * as asked, and gives those that are found; null: that was all. A thread's later matches are left out, or with
     * [joined] named in its first ([PER_THREAD] at most).
     */
    private inner class Reading(private val narrow: Narrow, private val joined: Boolean, private val more: (Int) -> List<Found>?) {
        /** By thread, in the order found. */
        private val found = LinkedHashMap<String, Found>()
        private var done = false

        /**
         * A page after the first is mostly threads read ahead for the one before: given as they are now, as the window
         * takes them for what the store holds. One gone since, or no longer unread, flagged or outside the Trash and Spam as asked, is left
         * out, and the page filled from those after it; its messages aren't looked at again.
         */
        @Synchronized
        fun page(limit: Int, offset: Int): List<Found> {
            while (true) {
                val some = read(limit, offset)
                if (offset == 0) return some
                val now = store.threadsById(some.map { it.thread.id }).filter(narrow::takes).associateBy { it.id }
                if (now.size == some.size) return some.map { it.copy(thread = now.getValue(it.thread.id)) }
                some.forEach { if (it.thread.id !in now) found.remove(it.thread.id) }
            }
        }

        /**
         * Few at first, as nearly all match in most searches, then twice as many, up to [batch]. [joined]: as many at once,
         * so that a thread's older matches (its photos) are named with its newest.
         */
        private fun read(limit: Int, offset: Int): List<Found> {
            var n = if (joined) batch else maxOf(FEWEST, 2 * (offset + limit - found.size))
            while (!done && found.size < offset + limit) {
                n = minOf(n, batch)
                val some = more(n)
                if (some == null) done = true else some.forEach(::add)
                n *= 2
            }
            return found.values.drop(offset).take(limit)
        }

        private fun add(f: Found) {
            val first = found.putIfAbsent(f.thread.id, f) ?: return
            if (joined && first.messages.size < PER_THREAD) found[f.thread.id] = first.copy(messages = first.messages + f.messages)
        }
    }

    /** The searches being paged, the last [READINGS] (most recently asked last), by what they are and the time ranked as of. */
    private val readings = object : LinkedHashMap<List<Any>, Reading>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<Any>, Reading>) = size > READINGS
    }

    /**
     * A page of a search. One after the first goes on from where the one before it stopped reading (kept for the
     * [READINGS] last searches), so scrolling on costs a page's reading, not all that came before; a search no longer
     * kept is read again from its start, which gives the same threads while the mail is the same. [start] reads nothing
     * itself: it is under the lock of every search. Not to [keep]: a count, which has no page after.
     */
    private fun page(key: List<Any>, limit: Int, offset: Int, keep: Boolean, start: () -> Reading): List<Found> {
        if (!keep) return start().page(limit, offset)
        // A first page is read afresh: the same search asked again (more mail since) isn't answered from before.
        val r = synchronized(readings) { (if (offset > 0) readings[key] else null) ?: start().also { readings[key] = it } }
        return try {
            r.page(limit, offset)
        } catch (e: Exception) {
            // What the read that failed was to give is lost to it: asked again, the page is read from the start.
            synchronized(readings) { readings.remove(key, r) }
            throw e
        }
    }

    /**
     * Best first: each thread by its best message ([newest]: newest first, by its newest). Every match, when nothing
     * narrows; narrowed, the index's best [candidates] of the dates asked for, or newest first, the newest of all its
     * matches that are [asked] for, however many others are passed over: an unread one of a common word may be far down.
     */
    private fun messages(accounts: Set<String>, words: String, narrow: Narrow, limit: Int, offset: Int, now: Long, newest: Boolean, keep: Boolean): List<Found> {
        val index = index ?: return emptyList()
        return page(listOf(accounts, words, narrow, now, newest), limit, offset, keep) {
            val ranking by lazy { index.ranking(words, now, narrow.since, narrow.until, narrow.names, newest) }
            val theirs by lazy { looksIn(accounts, narrow) }
            val asked = asked(accounts, narrow)
            var left = if (narrow.narrows && !narrow.junk) candidates else Int.MAX_VALUE
            Reading(narrow, joined = false) { most ->
                val n = if (newest) most else minOf(most, left)
                val some = if (left > 0) ranking.next(n) else null
                some?.let {
                    val threads = if (newest) asked(it.map { h -> h.messageId })
                    else threadsOf(store.messagesToNarrow(it.map { h -> h.messageId }.filter { id -> theirs?.contains(id) != false }), accounts, narrow)
                    val found = it.mapNotNull { h -> threads[h.messageId]?.let { t -> Found(t, h.score, h.messageId, h.passage) } }.take(left)
                    left -= if (newest) found.size else n
                    found
                }
            }
        }
    }

    /** The ids of the messages with the sender and the date asked for, so no other match of the words is read; null with no sender, or more than are read ([scan]). */
    private fun sentBy(accounts: Set<String>, narrow: Narrow): Set<String>? =
        if (narrow.from.isEmpty()) null
        else store.newestMessageIds(accounts, narrow.from, narrow.earliest, narrow.latest, scan).takeIf { it.size < scan }?.mapTo(HashSet()) { it.first }

    /** The ids of the unread or flagged threads, or those in Junk, as asked, so no other thread is read; null where none of these is. */
    private fun markedOnly(accounts: Set<String>, narrow: Narrow): Set<String>? =
        if (narrow.unread || narrow.flagged || narrow.junk) store.markedThreadIds(accounts, narrow.unread, narrow.flagged, narrow.trash, narrow.junk).toHashSet() else null

    /** The ids of the messages from the sender and in the threads asked for ([markedOnly]); null where neither is. */
    private fun only(accounts: Set<String>, narrow: Narrow): Set<String>? {
        val marked = markedOnly(accounts, narrow)?.let(store::messageIdsIn)
        val theirs = sentBy(accounts, narrow) ?: return marked
        return if (marked == null) theirs else theirs.intersect(marked)
    }

    /**
     * The ids of the messages a best-first search reads, so no other match is; null: any. Junk's are known beforehand, being
     * few: its matches are then all found, however many better ones there are in the rest of the mail (#850).
     */
    private fun looksIn(accounts: Set<String>, narrow: Narrow): Set<String>? = if (narrow.junk) only(accounts, narrow) else sentBy(accounts, narrow)

    /**
     * As [threadsOf], of some messages' ids, a list after another: the first [lookUp] are looked up as they come, and on
     * while half of them match, enough for a rare word or where much is unread; only then are the ids of all there are
     * read ([only]), which takes a second with tens of thousands unread, and no others looked up.
     */
    private fun asked(accounts: Set<String>, narrow: Narrow): (List<String>) -> Map<String, ThreadNode> {
        val ids by lazy { only(accounts, narrow) }
        var looked = 0
        var were = 0
        return { some ->
            val all = looked < lookUp || were * 2 > looked
            val threads = threadsOf(store.messagesToNarrow(if (all) some else some.filter { ids?.contains(it) != false }), accounts, narrow)
            if (all) {
                looked += some.size
                were += threads.size
            }
            threads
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
     * [newest]: newest first, of the newest [candidates] of each that are [asked] for.
     */
    private fun files(accounts: Set<String>, words: String, narrow: Narrow, limit: Int, newest: Boolean = false): List<Found> {
        // Junk's few are picked out of everyone's matches by their ids ([looksIn]), so as many are read as ever are.
        val most = if (newest) candidates else if (narrow.junk) scan else if (narrow.narrows) candidates else limit * 3
        val theirs = if (newest) null else looksIn(accounts, narrow)
        val asked = asked(accounts, narrow)
        fun <T> Sequence<List<T>>.newest(id: (T) -> String): List<T> =
            flatMap { some -> asked(some.map(id)).let { threads -> some.filter { id(it) in threads } } }.take(most).toList()
        val byName = index?.searchFiles(words, if (newest) scan else most, narrow.since, narrow.until, narrow.names, newest).orEmpty()
            .let { all -> if (newest) all.asSequence().chunked(batch).newest { it.messageId } else all }
        val byText = (
            if (newest) index?.ranking(words, 0, narrow.since, narrow.until, narrow.names, newest = true)?.let { r -> generateSequence { r.next(batch) }.newest { it.messageId } }
            else index?.best(words, most, narrow.since, narrow.until, narrow.names)
        ).orEmpty()
        val ids = (byName.map { it.messageId } + byText.map { it.messageId }).distinct().filter { theirs?.contains(it) != false }
        val matching = store.messagesToNarrow(ids).filter(narrow::takes)
        val files = store.attachmentsOf(matching.map { it.id }).mapValues { (_, all) -> all.filter((narrow.kind ?: HasFile.ATTACHMENT)::takes).map { it.id } }.filterValues { it.isNotEmpty() }
        val threads = threadsOf(matching.filter { it.id in files }, accounts, narrow)
        val at = matching.associate { it.id to (it.at ?: 0) }
        val found = byName.filter { it.messageId in threads && it.attachmentId in files.getValue(it.messageId) }
            .map { h -> Found(threads.getValue(h.messageId), h.score, h.messageId, files = setOf(h.attachmentId), byName = true) } +
            byText.filter { it.messageId in threads }
                .map { h -> Found(threads.getValue(h.messageId), h.score * 0.5, h.messageId, h.passage, files = files.getValue(h.messageId).toSet()) }
        return found.groupBy { it.thread.id }.values
            .map { all -> all.maxBy { it.score }.copy(messages = all.mapTo(LinkedHashSet()) { it.messageId }, files = all.flatMapTo(LinkedHashSet()) { it.files.orEmpty() }) }
            .let { all -> if (newest) all.sortedByDescending { f -> f.messages.maxOf { at[it] ?: 0 } } else all.sortedByDescending { it.score } }.take(limit)
    }

    /** [files] newest first: found once, and paged from there, so mail that comes meanwhile moves no page. */
    private fun newestFiles(accounts: Set<String>, words: String, narrow: Narrow, limit: Int, offset: Int, now: Long, keep: Boolean): List<Found> =
        page(listOf(accounts, words, narrow, now, "files"), limit, offset, keep) {
            var read = false
            Reading(narrow, joined = false) { if (read) null else files(accounts, words, narrow, Int.MAX_VALUE, newest = true).also { read = true } }
        }

    /**
     * Newest first, with no words: read from the listed files when a kind is asked for, else from the messages for a
     * sender or a date (by each thread's newest matching one), else from the threads. No score but the page's order.
     */
    private fun newest(accounts: Set<String>, narrow: Narrow, limit: Int, offset: Int, now: Long, keep: Boolean): List<Found> {
        if (!narrow.narrows) return emptyList()
        val ofMessages = narrow.kind != null || narrow.from.isNotEmpty() || narrow.since != null || narrow.until != null
        return page(listOf(accounts, "", narrow, now), limit, offset, keep) { if (ofMessages) matching(accounts, narrow) else marked(accounts, narrow) }
    }

    /** The unread or flagged threads, each by its latest message. */
    private fun marked(accounts: Set<String>, narrow: Narrow): Reading {
        val ids by lazy { store.markedThreadIds(accounts, narrow.unread, narrow.flagged, narrow.trash, narrow.junk).iterator() }
        return Reading(narrow, joined = false) { n ->
            ids.next(n)?.let { some ->
                // One changed since its id was read may be neither.
                val threads = store.threadsById(some).filter(narrow::takes).associateBy { it.id }
                some.mapNotNull { threads[it] }.map { Found(it, 0.0, it.latestMessageId.orEmpty()) }
            }
        }
    }

    /** The threads of the newest messages that match, each with its messages that do, newest first. */
    private fun matching(accounts: Set<String>, narrow: Narrow): Reading {
        val marked by lazy { markedOnly(accounts, narrow) }
        val ids by lazy { newestIds(accounts, narrow).filter { (_, thread) -> marked?.contains(thread) != false }.iterator() }
        return Reading(narrow, joined = true) { n ->
            ids.next(n)?.let { some ->
                val threads = threadsOf(store.messagesToNarrow(some.map { it.first }), accounts, narrow)
                some.mapNotNull { (id) -> threads[id]?.let { Found(it, 0.0, id) } }
            }
        }
    }

    /** At most [n] more; null: that was all. */
    private fun <T> Iterator<T>.next(n: Int): List<T>? = if (!hasNext()) null else buildList { while (size < n && hasNext()) add(next()) }

    /**
     * The newest messages with the sender, the date and the kind of file asked for, newest first, read as they are asked
     * for: each one's id and its thread's. A sender's are read at once, by index, and their files looked at; [scan] at most
     * of the messages or files read.
     */
    private fun newestIds(accounts: Set<String>, narrow: Narrow): Sequence<Pair<String, String>> {
        val kind = narrow.kind
        if (narrow.from.isNotEmpty()) {
            val theirs = store.newestMessageIds(accounts, narrow.from, narrow.since, narrow.until, scan).asSequence()
            return if (kind == null) theirs else theirs.chunked(batch).flatMap { some ->
                val files = store.attachmentsOf(some.map { it.first })
                some.filter { (id) -> files[id].orEmpty().any(kind::takes) }
            }
        }
        if (kind == null) return store.messageIdsBySpan(accounts, narrow.since, narrow.until, scan)
        return store.filesBySpan(accounts, narrow.since, narrow.until, scan).filter(kind::takes)
            .mapNotNull { f -> f.threadId?.let { f.messageId to it } }.distinct()
    }

    /**
     * The thread of each of [messages] that matches, by the message's id, where the thread matches too. It is the one the
     * message is in now: a split moves messages to another thread, which the index doesn't know.
     */
    private fun threadsOf(messages: List<MessageNode>, accounts: Set<String>, narrow: Narrow): Map<String, ThreadNode> {
        val matching = messages.filter(narrow::takes)
        val threads = store.threadsById(matching.map { it.threadId }.distinct()).filter { it.account in accounts && narrow.takes(it) }.associateBy { it.id }
        return matching.mapNotNull { m -> threads[m.threadId]?.takeIf { narrow.shows(it, m) }?.let { m.id to it } }.toMap()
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
        /** How many matches are read at first, at least: a page's few threads may share messages, or not match. */
        private const val FEWEST = 60
        /** How many searches' pages are kept, to go on from: one per window searching, and a few over. */
        private const val READINGS = 4
    }
}
