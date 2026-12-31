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

    /** Copies the log into the store, if it is long enough. */
    internal fun copy() {
        // Opening it would make an empty one.
        if (Files.exists(file)) DriverManager.getConnection("jdbc:sqlite:${name(file)}").use(::copy)
    }

    private fun copy(conn: Connection) {
        fun ask(mode: String) = conn.createStatement().use { st -> st.executeQuery("PRAGMA wal_checkpoint($mode)").use { it.next(); Log(it.getInt(2), it.getInt(3)) } }
        conn.createStatement().use { it.execute("PRAGMA synchronous=NORMAL"); it.execute("PRAGMA busy_timeout=$READS") }
        if (ask("NOOP").left < pages) return
        fun copy(): Log {
            // Twice: what was written during the first, which may be long, is little. Less the end, which the next write starts on.
            repeat(2) {
                val bytes = ask("NOOP").pages * FRAME - END
                if (bytes > 0) WriteOut.of(file.resolveSibling("${file.fileName}-wal"), bytes)
            }
            // SQLite puts the store on the disk only when nothing was written as it copied: else the next copy does it for all
            // of these, with the writes waiting if that is the last. So they are written out here.
            return ask("PASSIVE").also { writeOutStore(file) }
        }
        if (copy().pages < most) return
        // Again, for what was written during the first, which may have been long.
        if (copy().left < pages) lock.withLock {
            // A large write came first, while the lock was waited for: copied by the next try, with nothing waiting (#678).
            if (ask("NOOP").left >= pages) return wrote()
            val from = System.nanoTime()
            val copied = ask("RESTART")
            val ms = (System.nanoTime() - from) / 1_000_000
            if (ms >= SLOW) log("Slow copy of the store's log: the writes waited $ms ms for the last of its ${copied.pages} pages")
        }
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
         * twice as long (SaveFetchedBench: 310 ms to 670 ms), and what is left in pages freed whole goes as they are given
         * back after signing out ([pacedErase], [erase]).
         */
        const val SECURE = "secure_delete=fast"

        /**
         * What [file] is opened by, with [OFF] and [SECURE]. Not one with a `?` in its path: the driver takes what follows the
         * first for settings, and makes another file, named with them, of it. SQLite does that one's copying too, as it would
         * without this, and leaves what is deleted in free space till signing out gives it back ([pacedErase]).
         */
        fun name(file: Path) = if ('?' in file.toString()) file.toString() else "$file$OFF&$SECURE"

        /** [file] with [SECURE] alone, for a store that leaves its copying to SQLite (the AI's passages); as [name], not one with a `?`. */
        fun secure(file: Path) = if ('?' in file.toString()) file.toString() else "$file?$SECURE"

        /** How long [erase] waits for reads going on, in ms. */
        const val ERASE_WAIT = 10_000

        /**
         * What was deleted from [file] gone from the disk too (signing out), for a file the window's writes don't wait for
         * (the search index, the AI's passages; the store goes in steps, [pacedErase]): the file written again whole (VACUUM),
         * with no free space, so without what was deleted, then its log copied in and cut to nothing, as the log holds the
         * pages from before each change. With no write going on: its writers' lock held, or nothing else writing it. True
         * when the log was cut; false when a read went on for [ERASE_WAIT] ms, which keeps the pages it reads in the log.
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

        /** SQLite's `auto_vacuum` of a file that gives back its free pages when asked (`incremental_vacuum`). */
        private const val INCREMENTAL = 2

        /** How many pages each step of [pacedErase] gives back: about 4 MB, a few tens of ms. */
        const val ERASE_STEP = 1000

        /**
         * A new [file] made to give back its free pages in steps ([pacedErase]): SQLite's `auto_vacuum=INCREMENTAL`, which is
         * set only on a file without tables, so before anything else opens it. One there already is left as it is.
         */
        fun paced(file: Path) {
            if (Files.exists(file)) return
            DriverManager.getConnection("jdbc:sqlite:${name(file)}").use { c ->
                c.createStatement().use { it.execute("PRAGMA auto_vacuum=INCREMENTAL"); it.execute("PRAGMA journal_mode=WAL") }
            }
        }

        /**
         * [erase] in steps, for the store, whose writers wait for each: each [alone] (with its writers' lock held), so others
         * write between: rewriting a store of 1.1 GB whole kept them waiting 4.3 s; in steps, 0.5 s at most (SignOutEraseBench).
         * In a file that gives back its free pages ([paced]), [ERASE_STEP] of them at a time go (`incremental_vacuum`), each moved over by a page from the file's end or
         * cut off with it, so none is left with what was deleted; what is deleted in a page still used was overwritten as it
         * was deleted ([SECURE]). Then the log is copied in, most of it with others writing, and cut to nothing. A file from
         * before is rewritten whole once (VACUUM), made to give back its free pages from then on. True when all of it is done;
         * false when a read kept the log from being cut, for [ERASE_WAIT] ms, or others freed pages as fast as they were given back.
         */
        fun pacedErase(file: Path, alone: (() -> Unit) -> Unit): Boolean {
            if (!Files.exists(file)) return true
            return DriverManager.getConnection("jdbc:sqlite:${name(file)}").use { conn ->
                waiting(conn) { st ->
                    fun ask(pragma: String) = st.executeQuery("PRAGMA $pragma").use { it.next(); it.getLong(1) }
                    var done = false
                    if (ask("auto_vacuum") != INCREMENTAL.toLong()) {
                        alone { st.execute("PRAGMA auto_vacuum=INCREMENTAL"); st.execute("VACUUM"); done = cut(st) }
                    } else {
                        // Pages others' writes free meanwhile go too; should they free them faster than this gives them back,
                        // it stops, false, to be done again ([org.liberationdata.mail.accounts.Accounts.eraseLeft]).
                        var left = ask("freelist_count")
                        while (left > 0) {
                            // executeUpdate, which steps it to its end: execute gives back one page only.
                            var now = left
                            alone { st.executeUpdate("PRAGMA incremental_vacuum($ERASE_STEP)"); now = ask("freelist_count") }
                            if (now >= left) return@waiting false
                            left = now
                        }
                        st.executeQuery("PRAGMA wal_checkpoint(PASSIVE)").use { it.next() }
                        alone { done = cut(st) }
                    }
                    done
                }
            }
        }
    }
}
