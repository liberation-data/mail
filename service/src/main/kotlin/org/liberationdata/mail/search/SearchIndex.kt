package org.liberationdata.mail.search

import org.liberationdata.mail.store.BodyNode
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

/*
 * Full-text search over message bodies, subjects and senders, ranked by BM25.
 *
 * The bodies are Body nodes in the graph, with Drivine's @FullTextIndex, and `MAIL_SEARCH=drivine` searches them
 * with `loadMatching`. On SQLite, drivine4j 12 keeps no index for it: each search reads every Body's text, which
 * measured 2-12 s a query over 30k bodies. So by default the same text is also kept in an SQLite FTS5 index in its
 * own file (search.db, beside mail.db), which answers in milliseconds, and is built again from the Body nodes when
 * it is missing. The graph stays the record; this file can be deleted at any time.
 *
 * A search with words ranks by one score (#285): the words' BM25 over one plus the message's age in months
 * ([SearchIndex.ranked]), so of two messages that match alike the newer comes first, and a recent one rises past old
 * ones that say the words more often.
 */

data class SearchHit(val messageId: String, val threadId: String, val score: Double, val passage: String?)

/** A listed file found by its name (or its message's subject or sender). */
data class FileHit(val attachmentId: String, val messageId: String, val threadId: String, val score: Double)

/** What a file is found by: its own name, and its message's subject and sender. */
data class FileDoc(val attachmentId: String, val messageId: String, val threadId: String, val name: String, val subject: String?, val sender: String?)

interface Search {
    /** The best [limit] messages for [query], best first, by the words alone. */
    fun search(query: String, limit: Int): List<SearchHit>

    /**
     * Messages for [query] by the one score a search ranks by (the words' relevance and how recent, as of [now]), best
     * first: [limit] of them after the first [offset]. Where the index keeps no dates: by the words alone.
     */
    fun ranked(query: String, now: Long, limit: Int, offset: Int): List<SearchHit> = search(query, offset + limit).drop(offset)

    /** The best [limit] files for [query], best first; none where files aren't indexed. */
    fun searchFiles(query: String, limit: Int): List<FileHit> = emptyList()
}

/** FTS5's query for [words]: every word, the last a prefix (a search typed so far). Quoted, so nothing typed is syntax. */
internal fun ftsMatch(words: List<String>): String =
    words.mapIndexed { i, w -> "\"$w\"" + if (i == words.lastIndex) "*" else "" }.joinToString(" ")

/** The words of a query, for an index's own query language: letters and digits only, so nothing typed is syntax. */
fun queryWords(query: String): List<String> =
    Regex("""[\p{L}\p{N}]+""").findAll(query).map { it.value }.filter { it.isNotBlank() }.take(12).toList()

class SearchIndex(file: Path) : Search, AutoCloseable {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:$file")

    init {
        conn.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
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

    override fun close() = conn.close()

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
     * Whether the index was built in full from the Body nodes (ContentFetcher), with their times: false for a new one, one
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
            conn.commit()
        } catch (e: Exception) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    /** Files for [query]: the name counts five times the message's subject, the sender twice. */
    @Synchronized
    override fun searchFiles(query: String, limit: Int): List<FileHit> {
        val words = queryWords(query)
        if (words.isEmpty()) return emptyList()
        val sql = """
            SELECT fdoc.aid, fdoc.mid, fdoc.tid, bm25(file, 5.0, 1.0, 2.0) AS s
            FROM file JOIN fdoc ON fdoc.rowid = file.rowid
            WHERE file MATCH ? ORDER BY s LIMIT ?
        """.trimIndent()
        return conn.prepareStatement(sql).use { st ->
            st.setString(1, ftsMatch(words))
            st.setInt(2, limit)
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
            val addDoc = conn.prepareStatement("INSERT INTO doc (mid, tid, at) VALUES (?, ?, ?)")
            val redate = conn.prepareStatement("UPDATE doc SET at = ? WHERE rowid = ?")
            val drop = conn.prepareStatement("DELETE FROM body WHERE rowid = ?")
            val add = conn.prepareStatement("INSERT INTO body (rowid, subject, sender, text) VALUES (?, ?, ?, ?)")
            for (b in bodies) {
                find.setString(1, b.id)
                val existing = find.executeQuery().use { if (it.next()) it.getLong(1) else null }
                val rowid = if (existing != null) {
                    drop.setLong(1, existing); drop.executeUpdate()
                    redate.setObject(1, b.at); redate.setLong(2, existing); redate.executeUpdate()
                    existing
                } else {
                    addDoc.setString(1, b.id); addDoc.setString(2, b.threadId); addDoc.setObject(3, b.at); addDoc.executeUpdate()
                    conn.createStatement().use { st -> st.executeQuery("SELECT last_insert_rowid()").use { it.next(); it.getLong(1) } }
                }
                add.setLong(1, rowid); add.setString(2, b.subject ?: ""); add.setString(3, b.sender ?: ""); add.setString(4, b.text ?: "")
                add.executeUpdate()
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
    @Synchronized
    override fun search(query: String, limit: Int): List<SearchHit> {
        val words = queryWords(query)
        if (words.isEmpty()) return emptyList()
        val match = ftsMatch(words)
        val sql = """
            SELECT doc.mid, doc.tid, bm25(body, 3.0, 2.0, 1.0) AS s, snippet(body, 2, '', '', '…', 28)
            FROM body JOIN doc ON doc.rowid = body.rowid
            WHERE body MATCH ? ORDER BY s LIMIT ?
        """.trimIndent()
        return conn.prepareStatement(sql).use { st ->
            st.setString(1, match)
            st.setInt(2, limit)
            st.executeQuery().use { rs ->
                val out = mutableListOf<SearchHit>()
                // bm25() is lower for better; the hits are given as positive scores, best first.
                while (rs.next()) out += SearchHit(rs.getString(1), rs.getString(2), -rs.getDouble(3), rs.getString(4)?.takeIf { it.isNotBlank() })
                out
            }
        }
    }

    /**
     * As [search] matches, ranked by one score: the words' BM25 over one plus the message's age in months as of [now]
     * (a month old counts half, two months a third, a year about a thirteenth; [MailSearch.MONTH]). It falls off
     * slowly, so a much better old match still comes before a weak new one, but of two alike the newer is first, and a
     * recent message rises past old ones that say the words more often. Ties: the newer, then the order indexed, so
     * pages of it ([offset]) follow on from each other. A message with no time counts as from 1970.
     */
    @Synchronized
    override fun ranked(query: String, now: Long, limit: Int, offset: Int): List<SearchHit> {
        val words = queryWords(query)
        if (words.isEmpty()) return emptyList()
        val sql = """
            SELECT doc.mid, doc.tid, -bm25(body, 3.0, 2.0, 1.0) / (1.0 + max(0, ? - coalesce(doc.at, 0)) / ?) AS s, snippet(body, 2, '', '', '…', 28)
            FROM body JOIN doc ON doc.rowid = body.rowid
            WHERE body MATCH ? ORDER BY s DESC, coalesce(doc.at, 0) DESC, doc.rowid LIMIT ? OFFSET ?
        """.trimIndent()
        return conn.prepareStatement(sql).use { st ->
            st.setLong(1, now)
            st.setDouble(2, MailSearch.MONTH.toDouble())
            st.setString(3, ftsMatch(words))
            st.setInt(4, limit)
            st.setInt(5, offset)
            st.executeQuery().use { rs ->
                val out = mutableListOf<SearchHit>()
                while (rs.next()) out += SearchHit(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getString(4)?.takeIf { it.isNotBlank() })
                out
            }
        }
    }

    private companion object {
        /** The `user_version` of an index built in full, with messages' times (#285). */
        const val BUILT = 1
    }
}
