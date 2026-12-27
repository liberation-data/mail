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
        Checkpoints(file, lock, pages = 5, long = 50, quickNanos = Long.MAX_VALUE).use { c ->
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
    fun `on a slow disk no write waits for it, however long the log`() {
        Checkpoints(file, lock, pages = 5, long = 50, quickNanos = 0).use { c ->
            write(100)
            // Done with another write holding the store.
            lock.withLock { thread { c.copy() }.join() }
            assertEquals(0, log().second)
        }
    }

    @Test
    fun `the store's own connections leave the copying to it, and closing copies the rest`() {
        val db = dir.resolve("store.db")
        MailStore(db).use { store ->
            // A log longer than SQLite's measure, in writes too quick to have been copied yet.
            store.transaction { for (i in 1..3000) store.saveAccount(AccountNode(id = "gmail:p$i@example.com", provider = "gmail", email = "p$i@example.com", listPageToken = "n".repeat(4000))) }
            assertTrue(Files.size(dir.resolve("store.db-wal")) > 2L * Checkpoints.PAGES * 4096)
            assertTrue(Files.size(db) < 4L * Checkpoints.PAGES * 4096, "the write copied it: ${Files.size(db)}")
        }
        assertTrue(Files.size(db) > 2L * Checkpoints.PAGES * 4096)
        assertTrue(Files.notExists(dir.resolve("store.db-wal")))
        MailStore(db).use { assertEquals(3000, it.accounts().size) }
    }
}
