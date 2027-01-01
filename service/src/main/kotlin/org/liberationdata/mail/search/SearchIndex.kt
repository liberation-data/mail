package org.liberationdata.mail.search

import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.Checkpoints
import org.liberationdata.mail.store.MailStore
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/*
 * Full-text search over message bodies, subjects and senders, ranked by BM25.
 *
 * The bodies are Body nodes in the graph. Their text is also kept in an SQLite FTS5 index in its own file (search.db,
 * beside mail.db), which answers in milliseconds, and is built again from the Body nodes when it is missing. The graph
 * stays the record; this file can be deleted at any time. (Drivine can index the bodies too, but knows no dates, files or
 * passages, and keeps the index in mail.db.)
 *
 * A search with words ranks by one score (#285): the words' BM25 over one plus the message's age in months
 * ([SearchIndex.ranking]), so of two messages that match alike the newer comes first, and a recent one rises past old
 * ones that say the words more often.
 */

data class SearchHit(val messageId: String, val threadId: String, val score: Double, val passage: String?)

/** A listed file found by its name (or its message's subject or sender). */
data class FileHit(val attachmentId: String, val messageId: String, val threadId: String, val score: Double)

/** What a file is found by: its own name, and its message's subject and sender. */
data class FileDoc(val attachmentId: String, val messageId: String, val threadId: String, val name: String, val subject: String?, val sender: String?)

/** Every match of a search, best first, ranked once and read some at a time. */
fun interface Ranking {
    /** At most [n] more; null: that was all. */
    fun next(n: Int): List<SearchHit>?
}

/**
 * Where a search takes [since] and [until] (epoch millis: from, and before; null: any), a message the index has no time for
 * is given whatever they are: whoever asks looks at the message's own too. [names]: what those times are called ("november",
 * "2026 11"), where a message from around then ([Narrow.EARLIER], [Narrow.LATER]) that says one of them, or has a file whose name does,
 * counts as of them, and for [NAMED] times as much: the invoice for November often comes in December (#6).
 */
interface Search {
    /** The best [limit] messages for [query], best first, by the words alone. */
    fun search(query: String, limit: Int): List<SearchHit>

    /** As [search], of those times, with no passages where [passages] gives them. */
    fun best(query: String, limit: Int, since: Long? = null, until: Long? = null, names: List<String> = emptyList()): List<SearchHit>

    /**
     * Every message for [query] of those times, by the one score a search ranks by (the words' relevance and how recent,
     * as of [now]), with no passages where [passages] gives them. [newest]: newest first, and not scored.
     */
    fun ranking(query: String, now: Long, since: Long? = null, until: Long? = null, names: List<String> = emptyList(), newest: Boolean = false): Ranking

    /** The passage around [query]'s words in each of [messageIds] whose text has one, by its id: those [best] and [ranking] left out. */
    fun passages(query: String, messageIds: Collection<String>): Map<String, String>

    /** The best [limit] files for [query], on messages of those times, best first; [newest]: the newest, by their messages' times. */
    fun searchFiles(query: String, limit: Int, since: Long? = null, until: Long? = null, names: List<String> = emptyList(), newest: Boolean = false): List<FileHit>
}

/**
 * [block], which writes to [store] with its lock held and indexes in [this]: after an erase of the index going on
 * ([SearchIndex.erase]), which waits for those going on, so the store's lock isn't held waiting for it, keeping the
 * window's writes waiting too. Within the store's lock already, as it is.
 */
fun <T> SearchIndex?.beside(store: MailStore, block: () -> T): T =
    if (this == null || store.holdsLock()) block() else erasing.readLock().withLock(block)

/** FTS5's query for [words]: every word, the last a prefix (a search typed so far). Quoted, so nothing typed is syntax. */
internal fun ftsMatch(words: List<String>): String =
    words.mapIndexed { i, w -> "\"$w\"" + if (i == words.lastIndex) "*" else "" }.joinToString(" ")

/** FTS5's query for text that says any of [names], each as a phrase, in [columns] (not the sender's: April and May are people too). Null: no names. */
internal fun ftsNaming(names: List<String>, columns: String): String? =
    names.map(::queryWords).filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }?.joinToString(" OR ", "{$columns} : (", ")") { "\"${it.joinToString(" ")}\"" }

/** The words of a query, for an index's own query language: letters and digits only, so nothing typed is syntax. */
fun queryWords(query: String): List<String> =
    Regex("""[\p{L}\p{N}]+""").findAll(query).map { it.value }.filter { it.isNotBlank() }.take(12).toList()

class SearchIndex(file: Path) : Search, AutoCloseable {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:$file")

    init {
        conn.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            // What is deleted is overwritten, so signing out erases an account's words from disk, not only from Mail's view ([Checkpoints.SECURE]).
            st.execute("PRAGMA secure_delete=FAST")
            // `at`: the message's time, for the score (#285). An index from before it had none: it is added, and the
            // index is built again from the Body nodes, as a missing one is (ContentFetcher), while it is searched as it
            // is (a message not yet dated counts as from 1970).
            st.execute("CREATE TABLE IF NOT EXISTS doc (rowid INTEGER PRIMARY KEY, mid TEXT NOT NULL UNIQUE, tid TEXT NOT NULL, at INTEGER)")
            val dated = st.executeQuery("PRAGMA table_info(doc)").use { rs -> generateSequence { if (rs.next()) rs.getString("name") else null }.any { it == "at" } }
            st.execute(
                "CREATE VIRTUAL TABLE IF NOT EXISTS body USING fts5(subject, sender, text, tokenize = 'unicode61 remove_diacritics 2')",
            )
            if (!dated) st.execute("ALTER TABLE doc ADD COLUMN at INTEGER")
            // Files: a name like "Invoice_2026-03.pdf" is split at _ - . so each part is a word.
            st.execute("CREATE TABLE IF NOT EXISTS fdoc (rowid INTEGER PRIMARY KEY, aid TEXT NOT NULL UNIQUE, mid TEXT NOT NULL, tid TEXT NOT NULL)")
            // Files are forgotten by their message when it is deleted.
            st.execute("CREATE INDEX IF NOT EXISTS fdoc_mid ON fdoc (mid)")
            st.execute(
                "CREATE VIRTUAL TABLE IF NOT EXISTS file USING fts5(name, subject, sender, tokenize = \"unicode61 remove_diacritics 2 separators '_-.'\")",
            )
        }
    }

    /**
     * The matches with their times and nothing else of `doc`, from an index that holds only that (#421): `doc`'s own rows are
     * wide with ids, and read from the disk for a common word they were most of the wait. SQLite keeps it with `doc`, but by
     * itself takes the wide rows. Where it can't be made (the disk full, say), Mail starts all the same and searches by those.
     */
    private val times = "body JOIN doc ${if (runCatching { conn.createStatement().use { it.execute("CREATE INDEX IF NOT EXISTS doc_time ON doc (rowid, at)") } }.isSuccess) "INDEXED BY doc_time" else ""} ON doc.rowid = body.rowid"

    /** The highest row `doc` has had: SQLite gives a deleted last row's number to the next one, which a [Ranking] still held would take for its match. */
    private var lastRow = conn.createStatement().use { st -> st.executeQuery("SELECT coalesce(max(rowid), 0) FROM doc").use { it.next(); it.getLong(1) } }

    /**
     * What searches read by, one at a time: they never wait for mail being indexed, on [conn], which can take seconds on
     * a busy disk (#665). Each read finds what was indexed when it began.
     */
    private val reading: Connection = DriverManager.getConnection("jdbc:sqlite:$file").also { r -> r.createStatement().use { it.execute("PRAGMA secure_delete=FAST") } }

    override fun close() {
        synchronized(reading) { reading.close() }
        synchronized(this) { conn.close() }
    }

    /** Forgets everything of one account (signed out): its messages' text and its files, found by their ids' prefix. */
    @Synchronized
    fun removeAccount(account: String) {
        val prefix = "$account:"
        conn.autoCommit = false
        try {
            conn.prepareStatement("DELETE FROM body WHERE rowid IN (SELECT rowid FROM doc WHERE substr(mid, 1, ?) = ?)").use { it.setInt(1, prefix.length); it.setString(2, prefix); it.executeUpdate() }
            conn.prepareStatement("DELETE FROM doc WHERE substr(mid, 1, ?) = ?").use { it.setInt(1, prefix.length); it.setString(2, prefix); it.executeUpdate() }
            conn.prepareStatement("DELETE FROM file WHERE rowid IN (SELECT rowid FROM fdoc WHERE substr(mid, 1, ?) = ?)").use { it.setInt(1, prefix.length); it.setString(2, prefix); it.executeUpdate() }
            conn.prepareStatement("DELETE FROM fdoc WHERE substr(mid, 1, ?) = ?").use { it.setInt(1, prefix.length); it.setString(2, prefix); it.executeUpdate() }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    /**
     * The accounts whose messages' words or files are here, by their messages' ids ([Ids.accountOf]): for those an earlier
     * Mail left ([org.liberationdata.mail.accounts.Accounts.eraseLeftovers]). One of an id of no account isn't named.
     */
    @Synchronized
    fun accounts(): Set<String> = listOf("doc", "fdoc").flatMapTo(HashSet()) { docs ->
        conn.createStatement().use { st -> st.executeQuery("SELECT DISTINCT mid FROM $docs").use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.mapNotNull(Ids::accountOf).toSet() } }
    }

    /**
     * What was deleted gone from the disk too, after signing out ([MailStore.erase]). FTS5 keeps each word, lowercased, in
     * its index, and a deleted row's are only marked deleted there until its part of the index is merged with the others,
     * which may be never: so the index is merged into one part (`optimize`), which leaves them out. Then the file is
     * rewritten whole and its log (`search.db-wal`) cut to nothing ([Checkpoints.erase]). Indexing waits meanwhile, searches
     * don't; those that index with the store's lock held wait before taking it ([beside]), so the window's writes to the
     * store don't wait for this (1 GB, 200,000 messages: 7 s to 10 s; the writes waited 10 ms at most). FTS5's own
     * secure-delete, which takes a row's words out as it is deleted, made deleting ten times as slow (10,000 messages: 7 s
     * to 80 s), and merging the index in steps never ended with mail being indexed between. True when the log was cut.
     */
    fun erase(): Boolean {
        // Those writing now are waited for a moment, not for ever: one may wait for this sign-out to be over. Past that,
        // it goes on all the same, and those that come wait with the store's lock held, as before.
        val gated = erasing.writeLock().tryLock(GATE_WAIT, TimeUnit.MILLISECONDS)
        try {
            return synchronized(this) {
                erasingNow?.invoke()
                conn.createStatement().use { st -> for (table in listOf("body", "file")) st.execute("INSERT INTO $table($table) VALUES('optimize')") }
                Checkpoints.erase(conn)
            }
        } finally {
            if (gated) erasing.writeLock().unlock()
        }
    }

    /** Taken whole by [erase], and shared by those who index with the store's lock held ([beside]), before they take that. */
    internal val erasing = ReentrantReadWriteLock(true)

    /** For tests: run by [erase] as it begins, with this index's lock held, once nothing of [beside] is going on and none can start (or [GATE_WAIT] has passed). */
    @Volatile internal var erasingNow: (() -> Unit)? = null

    /** Forgets messages (deleted): their text and their files, by the messages' ids. */
    @Synchronized
    fun removeMessages(ids: Collection<String>) {
        if (ids.isEmpty()) return
        conn.autoCommit = false
        try {
            for ((table, docs) in listOf("body" to "doc", "file" to "fdoc")) {
                conn.prepareStatement("DELETE FROM $table WHERE rowid IN (SELECT rowid FROM $docs WHERE mid = ?)").use { drop ->
                    conn.prepareStatement("DELETE FROM $docs WHERE mid = ?").use { forget ->
                        for (id in ids) {
                            drop.setString(1, id); drop.executeUpdate()
                            forget.setString(1, id); forget.executeUpdate()
                        }
                    }
                }
            }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    @Synchronized
    fun count(): Long = conn.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM doc").use { it.next(); it.getLong(1) } }

    /**
     * Whether the index was built in full from the Body nodes and their files (ContentFetcher), with their times: false for a new one, one
     * from before times were kept, and one whose build was stopped part way, so each is built again.
     */
    @Synchronized
    fun built(): Boolean = conn.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { it.next(); it.getInt(1) >= BUILT } }

    /** Says the index was built in full ([built]). */
    @Synchronized
    fun builtInFull() {
        conn.createStatement().use { it.execute("PRAGMA user_version = $BUILT") }
    }

    @Synchronized
    fun fileCount(): Long = conn.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM fdoc").use { it.next(); it.getLong(1) } }

    /** Adds or replaces files. */
    @Synchronized
    fun indexFiles(files: Collection<FileDoc>) {
        if (files.isEmpty()) return
        conn.autoCommit = false
        try {
            val find = conn.prepareStatement("SELECT rowid FROM fdoc WHERE aid = ?")
            val addDoc = conn.prepareStatement("INSERT INTO fdoc (aid, mid, tid) VALUES (?, ?, ?)")
            val drop = conn.prepareStatement("DELETE FROM file WHERE rowid = ?")
            val add = conn.prepareStatement("INSERT INTO file (rowid, name, subject, sender) VALUES (?, ?, ?, ?)")
            // Closed after, as one left open keeps [erase] from rewriting the file.
            try {
                for (f in files) {
                    find.setString(1, f.attachmentId)
                    val existing = find.executeQuery().use { if (it.next()) it.getLong(1) else null }
                    val rowid = if (existing != null) {
                        drop.setLong(1, existing); drop.executeUpdate(); existing
                    } else {
                        addDoc.setString(1, f.attachmentId); addDoc.setString(2, f.messageId); addDoc.setString(3, f.threadId); addDoc.executeUpdate()
                        conn.createStatement().use { st -> st.executeQuery("SELECT last_insert_rowid()").use { it.next(); it.getLong(1) } }
                    }
                    add.setLong(1, rowid); add.setString(2, f.name); add.setString(3, f.subject ?: ""); add.setString(4, f.sender ?: "")
                    add.executeUpdate()
                }
            } finally {
                listOf(find, addDoc, drop, add).forEach { it.close() }
            }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    /** Files for [query]: the name counts five times the message's subject, the sender twice. */
    override fun searchFiles(query: String, limit: Int, since: Long?, until: Long?, names: List<String>, newest: Boolean): List<FileHit> = synchronized(reading) {
        val words = queryWords(query)
        if (words.isEmpty()) return@synchronized emptyList()
        // A file's time is its message's: looked up for every match, so only where one is asked for.
        val dated = since != null || until != null || newest
        val said = saying(names)
        val sql = """
            ${naming(said)}
            SELECT fdoc.aid, fdoc.mid, fdoc.tid, bm25(file, 5.0, 1.0, 2.0)${weight(said)} AS s
            FROM file JOIN fdoc ON fdoc.rowid = file.rowid ${if (dated) "LEFT JOIN doc ON doc.mid = fdoc.mid" else ""}
            WHERE file MATCH ? ${if (dated) "AND ${within(said)}" else ""} ORDER BY ${if (newest) "coalesce(doc.at, 0) DESC, file.rowid" else "s"} LIMIT ?
        """.trimIndent()
        reading.prepareStatement(sql).use { st ->
            var at = 1
            said.forEach { st.setString(at++, it) }
            st.setString(at++, ftsMatch(words))
            if (dated) at = st.within(at, since, until, said)
            st.setInt(at, limit)
            st.executeQuery().use { rs ->
                val out = mutableListOf<FileHit>()
                while (rs.next()) out += FileHit(rs.getString(1), rs.getString(2), rs.getString(3), -rs.getDouble(4))
                out
            }
        }
    }

    /** Adds or replaces the bodies. */
    @Synchronized
    fun index(bodies: Collection<BodyNode>) {
        if (bodies.isEmpty()) return
        conn.autoCommit = false
        try {
            val find = conn.prepareStatement("SELECT rowid FROM doc WHERE mid = ?")
            val addDoc = conn.prepareStatement("INSERT INTO doc (rowid, mid, tid, at) VALUES (1 + max(?, (SELECT coalesce(max(rowid), 0) FROM doc)), ?, ?, ?)")
            val redate = conn.prepareStatement("UPDATE doc SET at = ? WHERE rowid = ?")
            val drop = conn.prepareStatement("DELETE FROM body WHERE rowid = ?")
            val add = conn.prepareStatement("INSERT INTO body (rowid, subject, sender, text) VALUES (?, ?, ?, ?)")
            // Closed after, as one left open keeps [erase] from rewriting the file.
            try {
                for (b in bodies) {
                    find.setString(1, b.id)
                    val existing = find.executeQuery().use { if (it.next()) it.getLong(1) else null }
                    val rowid = if (existing != null) {
                        drop.setLong(1, existing); drop.executeUpdate()
                        redate.setObject(1, b.at); redate.setLong(2, existing); redate.executeUpdate()
                        existing
                    } else {
                        addDoc.setLong(1, lastRow); addDoc.setString(2, b.id); addDoc.setString(3, b.threadId); addDoc.setObject(4, b.at); addDoc.executeUpdate()
                        conn.createStatement().use { st -> st.executeQuery("SELECT last_insert_rowid()").use { it.next(); it.getLong(1) } }.also { lastRow = it }
                    }
                    add.setLong(1, rowid); add.setString(2, b.subject ?: ""); add.setString(3, b.sender ?: ""); add.setString(4, b.text ?: "")
                    add.executeUpdate()
                }
            } finally {
                listOf(find, addDoc, redate, drop, add).forEach { it.close() }
            }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    /**
     * Every word must be there; the last may be the start of one, as a search typed so far is. Subject counts three
     * times a body word, the sender twice. The passage is FTS5's snippet of the body around the words.
     */
    override fun search(query: String, limit: Int): List<SearchHit> {
        val best = best(query, limit)
        val passages = passages(query, best.map { it.messageId })
        return best.map { it.copy(passage = passages[it.messageId]) }
    }

    override fun best(query: String, limit: Int, since: Long?, until: Long?, names: List<String>): List<SearchHit> = synchronized(reading) {
        val words = queryWords(query)
        if (words.isEmpty()) return@synchronized emptyList()
        // bm25() is lower for better; the hits are given as positive scores, best first.
        val said = saying(names)
        val sql = """
            ${naming(said)}
            SELECT doc.mid, doc.tid, s
            FROM (SELECT body.rowid AS r, bm25(body, 3.0, 2.0, 1.0)${weight(said)} AS s FROM $times WHERE body MATCH ? AND ${within(said)} ORDER BY s, r LIMIT ?)
            JOIN doc ON doc.rowid = r ORDER BY s, r
        """.trimIndent()
        reading.prepareStatement(sql).use { st ->
            var at = 1
            said.forEach { st.setString(at++, it) }
            st.setString(at++, ftsMatch(words))
            at = st.within(at, since, until, said)
            st.setInt(at, limit)
            st.executeQuery().use { rs ->
                val out = mutableListOf<SearchHit>()
                while (rs.next()) out += SearchHit(rs.getString(1), rs.getString(2), -rs.getDouble(3), null)
                out
            }
        }
    }

    /**
     * Asked for the few that are shown (#361): in the query that finds the best, FTS5 makes one for every match first. In
     * one pass of the matches (`+` keeps SQLite from looking each up): looked up one by one, a common word's are read again for each.
     */
    override fun passages(query: String, messageIds: Collection<String>): Map<String, String> = synchronized(reading) {
        val words = queryWords(query)
        if (words.isEmpty() || messageIds.isEmpty()) return@synchronized emptyMap()
        val sql = """
            SELECT doc.mid, snippet(body, 2, '', '', '…', 28) FROM body JOIN doc ON doc.rowid = body.rowid
            WHERE body MATCH ? AND +body.rowid IN (SELECT rowid FROM doc WHERE mid IN (${messageIds.joinToString { "?" }}))
        """.trimIndent()
        reading.prepareStatement(sql).use { st ->
            st.setString(1, ftsMatch(words))
            messageIds.forEachIndexed { i, id -> st.setString(i + 2, id) }
            st.executeQuery().use { rs ->
                val out = HashMap<String, String>()
                while (rs.next()) rs.getString(2)?.takeIf { it.isNotBlank() }?.let { out[rs.getString(1)] = it }
                out
            }
        }
    }

    /**
     * As [search] matches, ranked by one score: the words' BM25 over one plus the message's age in months as of [now]
     * (a month old counts half, two months a third, a year about a thirteenth; [MailSearch.MONTH]). It falls off
     * slowly, so a much better old match still comes before a weak new one, but of two alike the newer is first, and a
     * recent message rises past old ones that say the words more often. Ties: the newer, then the order indexed, so
     * pages of it follow on from each other. A message with no time counts as from 1970.
     *
     * [newest]: newest first instead, for a smart mailbox (#7), and every score 0: scoring them all would take most of the time.
     *
     * Every match is scored whatever is read of them, which is most of what a search costs: so once, and kept as numbers (#361).
     */
    override fun ranking(query: String, now: Long, since: Long?, until: Long?, names: List<String>, newest: Boolean): Ranking = synchronized(reading) {
        val words = queryWords(query)
        if (words.isEmpty()) return@synchronized Ranking { null }
        val said = saying(names)
        val score = if (newest) "0.0" else "-bm25(body, 3.0, 2.0, 1.0)${weight(said)} / (1.0 + max(0, ? - coalesce(doc.at, 0)) / ?)"
        val sql = """
            ${naming(said)}
            SELECT doc.rowid, $score AS s
            FROM $times
            WHERE body MATCH ? AND ${within(said)} ORDER BY ${if (newest) "" else "s DESC, "}coalesce(doc.at, 0) DESC, doc.rowid
        """.trimIndent()
        var rows = LongArray(1024)
        var scores = DoubleArray(1024)
        var n = 0
        reading.prepareStatement(sql).use { st ->
            var at = 1
            said.forEach { st.setString(at++, it) }
            if (!newest) {
                st.setLong(at++, now)
                st.setDouble(at++, MailSearch.MONTH.toDouble())
            }
            st.setString(at++, ftsMatch(words))
            st.within(at, since, until, said)
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    if (n == rows.size) {
                        rows = rows.copyOf(n * 2)
                        scores = scores.copyOf(n * 2)
                    }
                    rows[n] = rs.getLong(1)
                    scores[n++] = rs.getDouble(2)
                }
            }
        }
        Ranked(rows.copyOf(n), scores.copyOf(n))
    }

    /** What [ranking] gives: the matches' rows in `doc`, and their scores. One deleted since is left out. */
    private inner class Ranked(private val rows: LongArray, private val scores: DoubleArray) : Ranking {
        private var read = 0

        override fun next(n: Int): List<SearchHit>? = synchronized(reading) {
            if (read == rows.size) return null
            val to = minOf(rows.size, read + n)
            reading.prepareStatement("SELECT mid, tid FROM doc WHERE rowid = ?").use { st ->
                (read until to).mapNotNull { i ->
                    st.setLong(1, rows[i])
                    st.executeQuery().use { rs -> if (rs.next()) SearchHit(rs.getString(1), rs.getString(2), scores[i], null) else null }
                }
            }.also { read = to } // Not before: a read that failed is asked for again.
        }
    }

    /** [NAMING]'s two parameters, a query's first; none: no names. */
    private fun saying(names: List<String>) = listOfNotNull(ftsNaming(names, "subject text"), ftsNaming(names, "name"))

    /** What a query starts with, where there are names. */
    private fun naming(said: List<String>) = if (said.isEmpty()) "" else NAMING

    /** The condition for the times asked for, or with names, for those around them too where a message says one. */
    private fun within(said: List<String>) = if (said.isEmpty()) WITHIN else "($WITHIN OR ($WITHIN AND doc.rowid IN naming))"

    /** What a match's score is times where it says one of the names. */
    private fun weight(said: List<String>) = if (said.isEmpty()) "" else " * (CASE WHEN doc.rowid IN naming THEN $NAMED ELSE 1 END)"

    /** Sets [within]'s parameters, the first of them [at]: the times, and with names those around them. Gives the next. */
    private fun PreparedStatement.within(at: Int, since: Long?, until: Long?, said: List<String>): Int {
        setLong(at, since ?: Long.MIN_VALUE)
        setLong(at + 1, until ?: Long.MAX_VALUE)
        if (said.isEmpty()) return at + 2
        setLong(at + 2, since?.let { it - Narrow.EARLIER } ?: Long.MIN_VALUE)
        setLong(at + 3, until?.let { it + Narrow.LATER } ?: Long.MAX_VALUE)
        return at + 4
    }

    private companion object {
        /** The `user_version` of an index built in full, with messages' times (#285). */
        const val BUILT = 1
        /** How long [erase] waits for those writing beside it ([beside]) to be done, in ms. */
        const val GATE_WAIT = 1000L
        /** How much more a message counts that names the times asked for than one that only came then. */
        const val NAMED = 4
        /** The messages that say one of the names asked for, or have a file whose name does: read once for a search, not for each match. */
        const val NAMING = "WITH naming AS MATERIALIZED (SELECT rowid FROM body WHERE body MATCH ? UNION ALL " +
            "SELECT doc.rowid FROM file JOIN fdoc ON fdoc.rowid = file.rowid JOIN doc ON doc.mid = fdoc.mid WHERE file MATCH ?)"
        /** Of the times asked for ([within]), or with none kept. */
        const val WITHIN = "coalesce(doc.at >= ? AND doc.at < ?, 1)"
    }
}
