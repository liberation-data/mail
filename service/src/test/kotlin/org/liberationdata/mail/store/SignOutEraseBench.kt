package org.liberationdata.mail.store

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.fileSize
import kotlin.random.Random
import kotlin.test.Test

/**
 * Not part of the normal run: `MAIL_BENCH_ERASE=1100 ./gradlew test --tests '*SignOutEraseBench*'` (MAIL_BENCH_ERASE_WHOLE=1: a store from
 * before, rewritten whole). Builds a store of
 * about that many MB (made-up bodies, two accounts, one a tenth of it), deletes the small account's, then times
 * [MailStore.erase] on it while another thread writes to the other account's mail every 50 ms, as the window marking
 * mail read or moving it does: how long the store's lock is held, and the longest any of those writes waited.
 */
class SignOutEraseBench {
    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `erase after signing out of the smaller of two accounts in a big store`() {
        val mb = System.getenv("MAIL_BENCH_ERASE")?.toLongOrNull()
        assumeTrue(mb != null, "MAIL_BENCH_ERASE not set")
        val dir = Files.createTempDirectory("erase-bench")
        try {
            val file = dir.resolve("mail.db")
            // A store from before, which isn't made to give back its free pages in steps.
            if (System.getenv("MAIL_BENCH_ERASE_WHOLE") != null) DriverManager.getConnection("jdbc:sqlite:$file").use { c -> c.createStatement().use { it.execute("PRAGMA journal_mode=WAL") } }
            MailStore(file).use { store ->
                val rnd = Random(5)
                val alphabet = "abcdefghijklmnopqrstuvwxyz     "
                val text = { n: Int -> buildString(n) { repeat(n) { append(alphabet[rnd.nextInt(alphabet.length)]) } } }
                val size = 50_000
                val count = (mb!! * 1_000_000 / size).toInt()
                val t0 = System.nanoTime()
                for (batch in (0 until count).chunked(200)) {
                    val rows = batch.map { i -> mapOf("id" to "b$i", "a" to if (i % 10 == 0) "gone" else "stays", "t" to text(size)) }
                    store.execForTest("UNWIND \$rows AS r CREATE (b:Body {id: r.id, account: r.a, text: r.t})", mapOf("rows" to rows))
                }
                store.execForTest("MATCH (b:Body) WHERE b.account = 'gone' DETACH DELETE b")
                // As a sign-out leaves it: the log copied in, so what is erased is the file, not a log of 1 GB.
                DriverManager.getConnection("jdbc:sqlite:${Checkpoints.name(file)}").use { c -> c.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") } }
                println("BENCH made: $count bodies, ${file.fileSize() / 1_000_000} MB, in ${(System.nanoTime() - t0) / 1_000_000} ms")

                val going = AtomicBoolean(true)
                val waits = ArrayList<Long>()
                val writer = Thread {
                    var n = 0
                    while (going.get()) {
                        val from = System.nanoTime()
                        store.execForTest("MATCH (b:Body {id: \$id}) SET b.seen = \$n", mapOf("id" to "b${1 + (n % 9)}", "n" to n))
                        synchronized(waits) { waits += (System.nanoTime() - from) / 1_000_000 }
                        n++
                        Thread.sleep(50)
                    }
                }.apply { isDaemon = true; start() }
                Thread.sleep(500)
                val from = System.nanoTime()
                val cut = store.erase()
                val held = (System.nanoTime() - from) / 1_000_000
                Thread.sleep(500)
                going.set(false)
                writer.join()
                val longest = synchronized(waits) { waits.max() }
                val free = DriverManager.getConnection("jdbc:sqlite:${Checkpoints.name(file)}").use { c -> c.createStatement().use { st -> listOf("auto_vacuum", "freelist_count").map { p -> st.executeQuery("PRAGMA $p").use { it.next(); it.getLong(1) } } } }
                println("BENCH erase: $held ms, done $cut, ${file.fileSize() / 1_000_000} MB after (auto_vacuum ${free[0]}, ${free[1]} pages free); ${waits.size} writes, the longest waited $longest ms")
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
