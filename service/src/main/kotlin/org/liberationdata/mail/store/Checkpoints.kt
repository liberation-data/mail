package org.liberationdata.mail.store

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * SQLite keeps what is written in a log beside the store (`mail.db-wal`), and copies it into the store once that has
 * [PAGES] pages. Left to itself, the write that gets there does the copying as it commits, waits for the disk, and keeps
 * every other write waiting: for seconds on a slow or busy disk, though it changed one message (#665). So Mail's
 * connections never do it ([OFF]), and this does, on a thread and a connection of its own, soon after a write
 * ([wrote]). Others read and write meanwhile. SQLite puts the log on the disk itself before it copies, which on some file
 * systems keeps them waiting too, so most of that is done before ([WriteOut]). Nothing is less safe for it: a write is as
 * much on the disk as before, and what is only in the log is read from there, after a crash too.
 *
 * The log starts again at its beginning only once all of it is copied and nothing reads what was in it, which writes
 * coming all the time, and one read after another, may put off: so it would fill the disk in a first sync of hours. Past
 * [most] pages the writes wait for that, with the store's [lock] held: for the last of it to be copied, little as the most
 * is copied just before, and for the reads going on, [READS] ms at most, and again at the next try. But while a long read
 * keeps [pages] pages or more from being copied, the lock isn't taken: the writes would wait for nothing, or, were that
 * read to end just then, for all of them to be copied. The log grows on till it ends.
 */
internal class Checkpoints(private val file: Path, private val lock: ReentrantLock, private val pages: Int = PAGES, private val most: Int = MOST, private val waitMillis: Long = WAIT, private val writeOutStore: (Path) -> Unit = { WriteOut.opened(it) }, private val log: (String) -> Unit = {}) : AutoCloseable {
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mail-checkpoint").apply { isDaemon = true } }
    private val due = AtomicBoolean()

    /** Something was written: what the log holds is looked at after [waitMillis], once for all the writes until then. */
    fun wrote() {
        if (due.compareAndSet(false, true)) runCatching { worker.schedule(::run, waitMillis, TimeUnit.MILLISECONDS) }
    }

    private fun run() {
        due.set(false)
        // Nothing is lost by a failure: the log is copied by a later try, or as the store is closed.
        runCatching(::copy).onFailure { log("Copying the store's log into it failed: ${it.javaClass.simpleName}") }
    }

    /**
     * Held by a copy and by [erase]: SQLite lets one copy of the log go on at a time and doesn't wait for another, so the
     * erase's cut, finding one, would fail as for a read, and leave the log to the next start.
     */
    private val copying = ReentrantLock()

    /** Copies the log into the store, if it is long enough; during an erase, which copies it, after it. */
    internal fun copy() {
        if (!copying.tryLock()) return wrote()
        try {
            // Opening it would make an empty one.
            if (Files.exists(file)) DriverManager.getConnection("jdbc:sqlite:${name(file)}").use(::copy)
        } finally {
            copying.unlock()
        }
    }

    private fun copy(conn: Connection) {
        fun ask(mode: String) = checkpoint(conn, mode)
        conn.createStatement().use { it.execute("PRAGMA synchronous=NORMAL"); it.execute("PRAGMA busy_timeout=$READS") }
        if (ask("NOOP").left < pages) return
        if (copyAside(conn).pages < most) return
        // Again, for what was written during the first, which may have been long.
        if (copyAside(conn).left < pages) lock.withLock {
            // A large write came first, while the lock was waited for: copied by the next try, with nothing waiting (#678).
            if (ask("NOOP").left >= pages) return wrote()
            val from = System.nanoTime()
            val copied = ask("RESTART")
            val ms = (System.nanoTime() - from) / 1_000_000
            if (ms >= SLOW) log("Slow copy of the store's log: the writes waited $ms ms for the last of its ${copied.pages} pages")
        }
    }

    private fun checkpoint(conn: Connection, mode: String) = conn.createStatement().use { st -> st.executeQuery("PRAGMA wal_checkpoint($mode)").use { it.next(); Log(it.getInt(2), it.getInt(3)) } }

    /** What the log holds copied into the store, as much as can be with the writes going on, and both written out ([WriteOut]). */
    private fun copyAside(conn: Connection): Log {
        // Twice: what was written during the first, which may be long, is little. Less the end, which the next write starts on.
        repeat(2) {
            val bytes = checkpoint(conn, "NOOP").pages * FRAME - END
            if (bytes > 0) WriteOut.of(file.resolveSibling("${file.fileName}-wal"), bytes)
        }
        // SQLite puts the store on the disk only when nothing was written as it copied: else the next copy does it for all
        // of these, with the writes waiting if that is the last. So they are written out here.
        return checkpoint(conn, "PASSIVE").also { writeOutStore(file) }
    }

    /**
     * As [Companion.erase], for the store, whose writes wait only while it is rewritten ([alone]: with its lock held): its
     * log then holds the whole store written again, which is copied into it as the writes go on, as [copy] does, and only
     * the last of that is copied, and the log cut, with them waiting again (#821). The rewrite isn't put on the disk as it
     * ends (synchronous NORMAL): the copy does that, and until the log is cut, `erasing` stays, so a power cut before has
     * it done again at the next start. Reads going on are waited for [readsMillis] at most, as [copy] waits for them: with
     * the lock let go while one keeps [pages] pages or more from being copied, and then [READS] ms at most with it held, for
     * each try at the cut. The copying after a write ([copy]) waits for it.
     */
    fun erase(readsMillis: Int = ERASE_WAIT, alone: (() -> Boolean) -> Boolean = { lock.withLock(it) }): Boolean {
        // Opening it would make an empty one.
        if (!Files.exists(file)) return true
        return copying.withLock { DriverManager.getConnection("jdbc:sqlite:${name(file)}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA synchronous=NORMAL")
                st.execute("PRAGMA busy_timeout=${minOf(READS, readsMillis)}")
                alone { st.execute("VACUUM"); true }
                // Twice, as [copy]: the second for what was written during the first.
                repeat(2) { copyAside(conn) }
                val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readsMillis.toLong())
                fun cutSoon(): Boolean {
                    while (true) {
                        val tried = checkpoint(conn, "PASSIVE").left < pages
                        if (tried && alone { cut(st) }) return true
                        if (System.nanoTime() >= until) return false
                        // After a try the writes waited for, as long again for them before the next.
                        Thread.sleep(if (tried) READS.toLong() else ERASE_POLL)
                    }
                }
                cutSoon()
            }
        } }
    }

    /** How many [pages] the log has, and how many of them are [copied] into the store. */
    private data class Log(val pages: Int, val copied: Int) {
        val left get() = pages - copied
    }

    /** Ends the copying, waiting for one going on: the store's own connections copy the rest as they close. */
    override fun close() {
        worker.shutdownNow()
        worker.awaitTermination(1, TimeUnit.MINUTES)
    }

    companion object {
        /** SQLite's own measure, about 4 MB. */
        const val PAGES = 1000

        /** About 128 MB. */
        const val MOST = 32_000

        /** Once for all the writes of a few seconds. */
        const val WAIT = 5_000L

        /** How long reads are waited for, with the writes waiting too: little, as another program may read for hours. */
        private const val READS = 1000

        /** From how long the writes' wait is logged, in ms: as a slow write is ([WriteTimes]). */
        private const val SLOW = 500

        /** A page in the log, with SQLite's words about it. */
        private const val FRAME = 4096L + 24

        /**
         * How much of the log's end is left for SQLite to put on the disk. Linux may keep a file in large pieces, and the
         * next write waits for the one it starts on: measured on a slowed disk, 1 MB left kept it from waiting more often than 64 KB.
         */
        private const val END = 1024 * 1024L

        /** After the file's name: a connection opened with it leaves the copying to [Checkpoints]. */
        const val OFF = "?wal_autocheckpoint=0"

        /**
         * After the file's name too, for every connection to each of Mail's SQLite files (the store, the search index, the AI's
         * passages): what is deleted is overwritten with zeros where that costs no write more, in a page written anyway. FAST,
         * not ON: ON also writes every page freed whole again, as zeros, which made a new account's batches of headers take
         * twice as long (SaveFetchedBench: 310 ms to 670 ms). Neither overwrites the copies of rows left in pages as they
         * were moved to others (as pages split and fill): only writing the file again whole after signing out takes those ([erase]).
         */
        const val SECURE = "secure_delete=fast"

        /**
         * What [file] is opened by, with [OFF] and [SECURE]. Not one with a `?` in its path: the driver takes what follows the
         * first for settings, and makes another file, named with them, of it. SQLite does that one's copying too, as it would
         * without this.
         */
        fun name(file: Path) = if ('?' in file.toString()) file.toString() else "$file$OFF&$SECURE"

        /** [file] with [SECURE] alone, for a store that leaves its copying to SQLite (the AI's passages); as [name], not one with a `?`. */
        fun secure(file: Path) = if ('?' in file.toString()) file.toString() else "$file?$SECURE"

        /** How long [erase] waits for reads going on, in ms. */
        const val ERASE_WAIT = 10_000

        /** How often the store's [erase] looks again whether reads still keep its log from being cut, in ms: with the lock let go. */
        private const val ERASE_POLL = 50L

        /**
         * What was deleted from [file] gone from the disk too (signing out: the store, the search index, the AI's passages):
         * the file written again whole (VACUUM), with no free space and no copies of rows moved within it, so without what was
         * deleted, then its log copied in and cut to nothing, as the log holds the pages from before each change. With no
         * write going on: its writers' lock held, or nothing else writing it. True when the log was cut; false when a read
         * went on for [ERASE_WAIT] ms, which keeps the pages it reads in the log.
         */
        fun erase(file: Path): Boolean {
            // Opening it would make an empty one.
            if (!Files.exists(file)) return true
            return DriverManager.getConnection("jdbc:sqlite:${name(file)}").use(::erase)
        }

        /** The same on [conn], a connection to the file with no transaction open: how long it waits for others is as it was after. */
        fun erase(conn: Connection): Boolean = waiting(conn) { st ->
            st.execute("VACUUM")
            cut(st)
        }

        /** [block] on [conn] waiting up to [ERASE_WAIT] ms for others; how long it waits is as it was after. */
        private fun <T> waiting(conn: Connection, block: (Statement) -> T): T = conn.createStatement().use { st ->
            val was = st.executeQuery("PRAGMA busy_timeout").use { it.next(); it.getInt(1) }
            st.execute("PRAGMA busy_timeout=$ERASE_WAIT")
            try {
                block(st)
            } finally {
                st.execute("PRAGMA busy_timeout=$was")
            }
        }

        /** The log copied in and cut to nothing: true unless a read kept it from being. */
        private fun cut(st: Statement): Boolean = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use { it.next(); it.getInt(1) == 0 }
    }
}
