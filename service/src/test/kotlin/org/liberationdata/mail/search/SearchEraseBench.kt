package org.liberationdata.mail.search

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.fileSize
import kotlin.random.Random
import kotlin.test.Test

/**
 * Not part of the normal run: `MAIL_BENCH_SEARCH=200000 ./gradlew test --tests '*SearchEraseBench*'`. Indexes about that
 * many made-up messages, two accounts, one a tenth of them, forgets the small one's, then times [SearchIndex.erase] while
 * a content fetch indexes a body every 200 ms with the store's lock held, as it does (waiting for the erase before it takes that), and the window writes to the store
 * every 50 ms: the longest each waited.
 */
class SearchEraseBench {
    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `erase of the search index after signing out of the smaller of two accounts`() {
        val total = System.getenv("MAIL_BENCH_SEARCH")?.toIntOrNull()
        assumeTrue(total != null, "MAIL_BENCH_SEARCH not set")
        val dir = Files.createTempDirectory("search-erase-bench")
        try {
            val file = dir.resolve("search.db")
            MailStore(dir.resolve("mail.db")).use { store ->
                SearchIndex(file).use { index ->
                    val rnd = Random(3)
                    val words = (0 until 20_000).map { buildString { repeat(rnd.nextInt(3, 11)) { append('a' + rnd.nextInt(26)) } } }
                    val body = { i: Int -> (if (i % 10 == 0) "gmail:gone@example.com" else "gmail:stays@example.com").let { a -> BodyNode("$a:m$i", "t$i", a, i.toLong(), "Subject $i ${words[rnd.nextInt(words.size)]}", "p${i % 3000}@example.org", (0 until rnd.nextInt(50, 600)).joinToString(" ") { words[rnd.nextInt(words.size)] }, plain = true) } }
                    val t0 = System.nanoTime()
                    for (batch in (0 until total!!).chunked(500)) index.index(batch.map(body))
                    index.removeMessages((0 until total step 10).map { "gmail:gone@example.com:m$it" })
                    println("BENCH made: $total bodies, ${file.fileSize() / 1_000_000} MB, in ${(System.nanoTime() - t0) / 1_000_000} ms")
                    store.execForTest("CREATE (b:Body {id: 'w'})")

                    val going = AtomicBoolean(true)
                    val fetches = ArrayList<Long>()
                    val writes = ArrayList<Long>()
                    fun every(ms: Long, into: MutableList<Long>, step: (Int) -> Unit) = Thread {
                        var n = 0
                        while (going.get()) {
                            val from = System.nanoTime()
                            step(n++)
                            synchronized(into) { into += (System.nanoTime() - from) / 1_000_000 }
                            Thread.sleep(ms)
                        }
                    }.apply { isDaemon = true; start() }
                    val fetcher = every(200, fetches) { n -> index.beside(store) { store.alone { index.index(listOf(body(total + 1 + n * 10))) } } }
                    val window = every(50, writes) { n -> store.execForTest("MATCH (b:Body {id: 'w'}) SET b.seen = \$n", mapOf("n" to n)) }
                    Thread.sleep(500)
                    val from = System.nanoTime()
                    val done = index.erase()
                    val took = (System.nanoTime() - from) / 1_000_000
                    Thread.sleep(500)
                    going.set(false)
                    fetcher.join(); window.join()
                    println("BENCH erase: $took ms, done $done, ${file.fileSize() / 1_000_000} MB after; the longest fetch waited ${fetches.max()} ms, the longest window write ${writes.max()} ms")
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
