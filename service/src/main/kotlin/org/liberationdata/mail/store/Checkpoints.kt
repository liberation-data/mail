package org.liberationdata.mail.store

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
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
 * The log starts again at its beginning only once all of it is copied, which writes coming all the time may put off. Past
 * [LONG] pages, the last of it is copied with the store's [lock] held: little, as the most is copied just before, and
 * only where the disk was quick with that. On a slow one the log grows on till a quiet moment, or till [most] pages: the
 * writes then wait all the same, as it would fill the disk in a first sync of hours. Nor does it start again while
 * anything is being read that began before all was copied: with one read after another there may always be such a one, so
 * past [most] pages those are waited for too, [READS] ms at most, and again at the next try. But while a long read keeps
 * [pages] pages or more from being copied, the lock isn't taken: the writes would wait for nothing, or, were that read
 * to end just then, for all of them to be copied. The log grows on till it ends.
 */
internal class Checkpoints(private val file: Path, private val lock: ReentrantLock, private val pages: Int = PAGES, private val long: Int = LONG, private val most: Int = MOST, private val waitMillis: Long = WAIT, private val quickNanos: Long = QUICK, private val log: (String) -> Unit = {}) : AutoCloseable {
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
            return ask("PASSIVE")
        }
        val grown = copy().pages
        if (grown < long) return
        // What was written during the copying: how long that takes says how long the writes would wait for the last of it.
        val from = System.nanoTime()
        val left = copy().left
        if (left < pages && (System.nanoTime() - from < quickNanos || grown >= most)) lock.withLock { ask(if (grown >= most) "RESTART" else "PASSIVE") }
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

        /** About 64 MB. */
        const val LONG = 16_000

        /** About 256 MB. */
        const val MOST = 64_000

        /** Once for all the writes of a few seconds. */
        const val WAIT = 5_000L

        /** How long reads are waited for, with the writes waiting too: little, as another program may read for hours. */
        private const val READS = 1000

        /** A page in the log, with SQLite's words about it. */
        private const val FRAME = 4096L + 24

        /**
         * How much of the log's end is left for SQLite to put on the disk. Linux may keep a file in large pieces, and the
         * next write waits for the one it starts on: measured on a slowed disk, 1 MB left kept it from waiting more often than 64 KB.
         */
        private const val END = 1024 * 1024L

        /** What a copy of little takes at most on a disk quick enough to have the writes wait for one. */
        const val QUICK = 50_000_000L

        /** After the file's name: a connection opened with it leaves the copying to [Checkpoints]. */
        const val OFF = "?wal_autocheckpoint=0"

        /**
         * What [file] is opened by, with [OFF]. Not one with a `?` in its path: the driver takes what follows the first for
         * settings, and makes another file, named with [OFF], of it. SQLite does that one's copying too, as it would without this.
         */
        fun name(file: Path) = if ('?' in file.toString()) file.toString() else "$file$OFF"
    }
}
