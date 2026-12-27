package org.liberationdata.mail.store

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Mail's store is shared (#297): another program, Drivine Studio among them, may open the live file with its own
 * SQLite while the service writes. Studio's is Node's built-in node:sqlite, a separately built SQLite from the service's
 * sqlite-jdbc; even its read-only open joins the write-ahead log and writes read marks into `-shm`, and it sets
 * busy_timeout 0. Here such readers open, read and close the store over and over while the service writes and reads
 * through its own code, and the service must neither crash (a SIGBUS in sqlite-jdbc on `-shm` kills this JVM, and with
 * it the test run) nor lose a write.
 *
 * What crashed it was the service's own: the look for another database ([FileSweep]) opened and closed `-shm`, which
 * dropped the service's POSIX locks on it, and a reader then took the file as unused and cut it short under the
 * service's mapping. Before the fix this crashed within a minute (MAIL_SHARED_STORE_SECONDS=60); FileSweepTest checks
 * the locks themselves, at once.
 *
 * Needs node 22.5 or later on the PATH (node:sqlite); skipped without it. MAIL_SHARED_STORE_SECONDS runs it longer.
 */
class SharedStoreTest {
    private val seconds = System.getenv("MAIL_SHARED_STORE_SECONDS")?.toLongOrNull() ?: 4

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun `readers on Node's SQLite neither crash the service nor lose its writes`() {
        assumeTrue(nodeSqlite, "needs node with node:sqlite on the PATH")
        val dir = Files.createTempDirectory("shared-store")
        val db = dir.resolve("mail.db")
        val reader = dir.resolve("reader.mjs").also { Files.copy(javaClass.getResourceAsStream("/shared-store-reader.mjs")!!, it) }
        val name = "x".repeat(4_000) // Pages enough that the log is copied into the store as the writes go on.
        var written = 0
        val readers = mutableListOf<Process>()
        try {
            MailStore(db, checkpointMillis = 50).use { store ->
                val files = ContentFiles(dir)
                store.saveOutgoing(file("first", name)); written++
                listOf(0, 0, 5_000).mapTo(readers) { busy ->
                    ProcessBuilder("node", reader.toString(), db.toString(), busy.toString(), (seconds * 1000).toString())
                        .redirectError(ProcessBuilder.Redirect.INHERIT).start()
                }
                val stop = AtomicBoolean(false)
                val readFailed = AtomicReference<Throwable?>(null)
                val serviceReads = Thread {
                    try {
                        while (!stop.get()) store.count("MATCH (f:OutgoingFile) RETURN count(f)", emptyMap())
                    } catch (e: Throwable) {
                        readFailed.set(e)
                    }
                }.also { it.start() }
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
                while (System.nanoTime() < until) {
                    store.saveOutgoing(file("f$written", name)); written++
                    // What the service does beside its writes that touches the store's files: the log put on the disk, and
                    // the look for files left over, which reads the head of each file in the store's folder.
                    if (written % 50 == 0) store.flushToDisk()
                    if (written % 20 == 0) FileSweep(store, files).run()
                }
                stop.set(true)
                serviceReads.join()
                readFailed.get()?.let { throw AssertionError("a read of the service's failed beside the readers", it) }
                val reports = readers.map { p ->
                    assertTrue(p.waitFor(seconds + 30, TimeUnit.SECONDS), "a reader didn't finish")
                    p.inputStream.bufferedReader().readText().trim()
                }
                for (r in reports) {
                    assertTrue(r.contains("\"errors\":[]"), "a reader failed with more than busy: $r")
                    assertTrue(!r.contains("\"opens\":0,"), "a reader never opened the store: $r")
                }
                println("SharedStoreTest: $written writes in $seconds s beside readers $reports")
                assertEquals(written.toLong(), store.count("MATCH (f:OutgoingFile) RETURN count(f)", emptyMap()))
            }
            // Every write is there once the service has closed the store, and the file is whole.
            MailStore(db).use { assertEquals(written.toLong(), it.count("MATCH (f:OutgoingFile) RETURN count(f)", emptyMap())) }
            DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
                c.createStatement().executeQuery("PRAGMA integrity_check").use { rs -> rs.next(); assertEquals("ok", rs.getString(1)) }
            }
        } finally {
            readers.forEach { it.destroyForcibly() }
            dir.deleteRecursively()
        }
    }

    private fun file(id: String, name: String) =
        OutgoingFileNode(id = id, name = name, type = "text/plain", size = 1, sha256 = "00", at = System.currentTimeMillis())

    private companion object {
        val nodeSqlite: Boolean = runCatching {
            val p = ProcessBuilder("node", "-e", "require('node:sqlite')").redirectErrorStream(true).start()
            p.inputStream.readAllBytes()
            p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0
        }.getOrDefault(false)
    }
}
