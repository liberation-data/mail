package org.liberationdata.mail.store

import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The store's log is copied into it beside the writes, not by them (#665). */
class CheckpointsTest {
    private val dir = Files.createTempDirectory("checkpoints")
    private val file = dir.resolve("mail.db")
    private val lock = ReentrantLock()
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:$file${Checkpoints.OFF}").also { c ->
        c.createStatement().use { it.execute("PRAGMA journal_mode=WAL"); it.execute("CREATE TABLE t (x BLOB)") }
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        conn.close()
        dir.deleteRecursively()
    }

    /** Writes at least [pages] pages. */
    private fun write(pages: Int) = conn.createStatement().use { it.execute("INSERT INTO t VALUES (randomblob(${pages * 4096}))") }

    /** How many pages the log has, and how many aren't copied yet. */
    private fun log(): Pair<Int, Int> = conn.createStatement().use { st -> st.executeQuery("PRAGMA wal_checkpoint(NOOP)").use { it.next(); it.getInt(2) to it.getInt(2) - it.getInt(3) } }

    @Test
    fun `a write never copies the log, however long, and the copying leaves nothing over`() {
        write(3 * Checkpoints.PAGES)
        assertTrue(log().second >= 3 * Checkpoints.PAGES, "a write copied it: ${log()}")
        Checkpoints(file, lock).use { it.copy() }
        assertEquals(0, log().second)
        // All of it copied, the log starts again.
        write(1)
        assertTrue(log().first < 20, "${log()}")
    }

    @Test
    fun `a short log is left, and a long one copied soon after a write, without the store's lock`() {
        Checkpoints(file, lock, pages = 50, waitMillis = 1).use { c ->
            write(10)
            c.copy()
            assertTrue(log().second >= 10)
            // Another write holds the store all the while.
            lock.withLock {
                write(100)
                c.wrote()
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (log().second > 0) { assertTrue(System.nanoTime() < until, "not copied: ${log()}"); Thread.sleep(5) }
            }
        }
    }

    @Test
    fun `one grown long has its last pages copied between two writes, so it starts again`() {
        Checkpoints(file, lock, pages = 50, most = 100).use { c ->
            write(100)
            val held = CountDownLatch(1)
            val go = CountDownLatch(1)
            val writer = thread { lock.withLock { held.countDown(); go.await(); write(3) } }
            held.await()
            val copier = thread { c.copy() }
            // It waits for the write going on, and copies that too.
            while (!lock.hasQueuedThread(copier)) Thread.sleep(1)
            go.countDown()
            writer.join(); copier.join()
            assertEquals(0, log().second)
        }
    }

    @Test
    fun `a large write that came first is left for the next try, not copied with the writes waiting (#678)`() {
        Checkpoints(file, lock, pages = 50, most = 100, waitMillis = 60_000).use { c ->
            write(100)
            val held = CountDownLatch(1)
            val go = CountDownLatch(1)
            val writer = thread { lock.withLock { held.countDown(); go.await(); write(200) } }
            held.await()
            val copier = thread { c.copy() }
            while (!lock.hasQueuedThread(copier)) Thread.sleep(1)
            go.countDown()
            writer.join(); copier.join()
            assertTrue(log().second >= 200, "copied: ${log()}")
            c.copy()
            assertEquals(0, log().second)
        }
    }

    @Test
    fun `no write waits for one not grown long, and the store is written out after each copy`() {
        val left = mutableListOf<Int>()
        Checkpoints(file, lock, pages = 5, most = 1000, writeOutStore = { left += log().second }).use { c ->
            write(100)
            // Done with another write holding the store.
            lock.withLock { thread { c.copy() }.join() }
            assertEquals(listOf(0), left)
            write(1000)
            // Before the writes wait, if they do.
            c.copy()
            assertEquals(listOf(0, 0, 0), left)
        }
    }

    @Test
    fun `one grown long starts again though something is being read, once that is done`() {
        Checkpoints(file, lock, pages = 5, most = 100).use { c ->
            // More than once only for a computer too busy to end the read in the time it is waited for.
            val again = (1..10).any {
                write(100)
                val reading = CountDownLatch(1)
                val written = CountDownLatch(1)
                val reader = thread {
                    DriverManager.getConnection("jdbc:sqlite:$file${Checkpoints.OFF}").use { r ->
                        r.autoCommit = false
                        r.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM t").use { it.next() } }
                        reading.countDown()
                        // Still reading as the last of the log is copied, and a while after, or until the next write.
                        while (!lock.isLocked && !written.await(1, TimeUnit.MILLISECONDS)) { }
                        written.await(100, TimeUnit.MILLISECONDS)
                    }
                }
                reading.await()
                c.copy()
                write(1)
                written.countDown()
                reader.join()
                log().first < 20
            }
            assertTrue(again, "it goes on growing: ${log()}")
        }
    }

    @Test
    fun `while a long read keeps much from being copied, however long the log, no write waits for it`() {
        Checkpoints(file, lock, pages = 5, most = 100).use { c ->
            DriverManager.getConnection("jdbc:sqlite:$file${Checkpoints.OFF}").use { r ->
                r.autoCommit = false
                r.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM t").use { it.next() } }
                write(100)
                // Done with another write holding the store.
                lock.withLock {
                    val copier = thread { c.copy() }
                    while (copier.isAlive) { assertFalse(lock.hasQueuedThread(copier), "it waits for the store"); Thread.sleep(1) }
                }
                assertTrue(log().second >= 100, "${log()}")
            }
            c.copy()
            write(1)
            assertTrue(log().first < 20, "it goes on growing: ${log()}")
        }
    }

    @Test
    fun `an erase copies the log its rewrite made into the store with no write waiting, and cuts it with them waiting`() {
        // Whether a write could go on as the store was written out, after each copy.
        val free = mutableListOf<Boolean>()
        val writeOut: (java.nio.file.Path) -> Unit = {
            var could = false
            thread { if (lock.tryLock()) { could = true; lock.unlock() } }.join()
            free += could
        }
        Checkpoints(file, lock, pages = 5, writeOutStore = writeOut).use { c ->
            write(200)
            conn.createStatement().use { it.execute("DELETE FROM t") }
            assertTrue(c.erase())
            assertEquals(listOf(true, true), free)
            // The rewrite is in the store, its log cut to nothing.
            assertEquals(0L, Files.size(dir.resolve("mail.db-wal")))
            assertTrue(Files.size(file) < 10 * 4096L, "not rewritten: ${Files.size(file)}")
        }
    }

    @Test
    fun `the log is not copied beside an erase, whose cut a copy going on would keep from being done`() {
        // SQLite lets one copy of the log go on at a time, and doesn't wait for one: the erase's cut would fail as a read's does.
        val erasing = Thread.currentThread()
        val beside = mutableListOf<String>()
        lateinit var c: Checkpoints
        val writeOut: (java.nio.file.Path) -> Unit = {
            if (Thread.currentThread() != erasing) beside += Thread.currentThread().name
            else if (beside.isEmpty()) {
                // Writes go on as the erase copies, and the copying after a write comes.
                write(50)
                thread(name = "after-a-write") { c.copy() }.join()
            }
        }
        c = Checkpoints(file, lock, pages = 5, writeOutStore = writeOut)
        c.use {
            write(200)
            conn.createStatement().use { it.execute("DELETE FROM t") }
            assertTrue(c.erase())
            assertEquals(emptyList(), beside)
            assertEquals(0L, Files.size(dir.resolve("mail.db-wal")))
        }
    }

    @Test
    fun `the copying after a write skipped beside an erase goes on once it is over`() {
        lateinit var c: Checkpoints
        var tries = 0
        // Its cut kept from being done, as by a read: what was written meanwhile is left in the log.
        val alone: (() -> Boolean) -> Boolean = { block ->
            if (tries++ == 0) lock.withLock(block)
            else {
                write(50)
                thread { c.copy() }.join()
                false
            }
        }
        c = Checkpoints(file, lock, pages = 5, waitMillis = 1)
        c.use {
            write(200)
            conn.createStatement().use { it.execute("DELETE FROM t") }
            assertFalse(c.erase(readsMillis = 1, alone = alone))
            assertTrue(log().second >= 50, "${log()}")
            // Nothing written since, nor told: the copying skipped goes on by itself.
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (log().second > 0) { assertTrue(System.nanoTime() < until, "not copied: ${log()}"); Thread.sleep(5) }
        }
    }

    @Test
    fun `an erase kept from cutting its log by a read says so`() {
        Checkpoints(file, lock).use { c ->
            write(10)
            conn.createStatement().use { it.execute("DELETE FROM t") }
            DriverManager.getConnection("jdbc:sqlite:$file${Checkpoints.OFF}").use { r ->
                r.autoCommit = false
                r.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM t").use { it.next() } }
                assertFalse(c.erase(readsMillis = 50))
            }
            assertTrue(c.erase())
        }
    }

    @Test
    fun `a read going on through an erase keeps no write waiting for it, and the erase says the log is left`() {
        Checkpoints(file, lock, pages = 5).use { c ->
            write(200)
            write(50)
            conn.createStatement().use { it.execute("DELETE FROM t WHERE rowid = 1") }
            DriverManager.getConnection("jdbc:sqlite:$file${Checkpoints.OFF}").use { r ->
                // From before the rewrite, so the pages it rewrote can't be copied in while it goes on.
                r.autoCommit = false
                r.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM t").use { it.next() } }
                var done: Boolean? = null
                val eraser = thread { done = c.erase(readsMillis = 3000) }
                var longest = 0L
                while (eraser.isAlive) {
                    val from = System.nanoTime()
                    lock.withLock { }
                    longest = maxOf(longest, (System.nanoTime() - from) / 1_000_000)
                    Thread.sleep(20)
                }
                eraser.join()
                assertTrue(longest < 1000, "a write waited $longest ms")
                assertEquals(false, done)
            }
            assertTrue(c.erase())
            assertEquals(0L, Files.size(dir.resolve("mail.db-wal")))
        }
    }

    @Test
    fun `a store that was deleted is not made again`() {
        val gone = dir.resolve("gone.db")
        Checkpoints(gone, lock).use { it.copy() }
        assertTrue(Files.notExists(gone))
    }

    @Test
    fun `a log left by the last run is copied soon after the start, with nothing written`() {
        val db = dir.resolve("left.db")
        MailStore(dir.resolve("run.db"), checkpointMillis = NEVER).use { store ->
            store.transaction { for (i in 1..1500) store.saveAccount(account(i)) }
            // As a run that was stopped leaves them.
            for (end in listOf("", "-wal")) Files.copy(dir.resolve("run.db$end"), dir.resolve("left.db$end"))
        }
        val before = Files.size(db)
        MailStore(db, checkpointMillis = 1).use {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (Files.size(db) < before + Checkpoints.PAGES * 4096L) { assertTrue(System.nanoTime() < until, "not copied: ${Files.size(db)}"); Thread.sleep(5) }
        }
    }

    @Test
    fun `a store is the file its path says, whatever is in that`() {
        for (name in listOf("100% & a=b é", "mail?100% é")) {
            // Windows has no name with a question mark.
            val at = runCatching { Files.createDirectory(dir.resolve(name)) }.getOrNull() ?: continue
            val db = at.resolve("store.db")
            MailStore(db, checkpointMillis = NEVER).use { it.saveAccount(account(1)) }
            Checkpoints(db, lock).use { it.copy() }
            assertEquals(listOf(db), Files.list(at).use { it.toList() })
        }
    }

    private fun account(i: Int) = AccountNode(id = "gmail:p$i@example.com", provider = "gmail", email = "p$i@example.com", listPageToken = "n".repeat(4000))

    @Test
    fun `the store's own connections leave the copying to it, and closing copies the rest`() {
        val db = dir.resolve("store.db")
        MailStore(db, checkpointMillis = NEVER).use { store ->
            // A log longer than SQLite's measure.
            store.transaction { for (i in 1..3000) store.saveAccount(account(i)) }
            assertTrue(Files.size(dir.resolve("store.db-wal")) > 2L * Checkpoints.PAGES * 4096)
            assertTrue(Files.size(db) < 4L * Checkpoints.PAGES * 4096, "the write copied it: ${Files.size(db)}")
        }
        assertTrue(Files.size(db) > 2L * Checkpoints.PAGES * 4096)
        assertTrue(Files.notExists(dir.resolve("store.db-wal")))
        MailStore(db).use { assertEquals(3000, it.accounts().size) }
    }

    private companion object {
        val NEVER = TimeUnit.DAYS.toMillis(1)
    }
}
