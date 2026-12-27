package org.liberationdata.mail.search

import org.liberationdata.mail.store.BodyNode
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A search is answered while mail is being indexed (#665), from what was indexed before. */
class SearchBesideIndexingTest {
    private val dir = Files.createTempDirectory("search-beside")
    private val index = SearchIndex(dir.resolve("search.db"))

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        index.close()
        dir.deleteRecursively()
    }

    private fun body(n: Int) = BodyNode("gmail:a@example.com:m$n", "gmail:a@example.com:t$n", "gmail:a@example.com", 1000L * n, "Kitchen $n", "ada@example.org", "the kitchen plans", plain = true, fetchedAt = 1)

    @Test
    fun `every kind of search, with a message half way into the index`() {
        index.index(listOf(body(1)))
        index.indexFiles(listOf(FileDoc("f1", body(1).id, body(1).threadId, "kitchen.pdf", null, null)))
        val half = CountDownLatch(1)
        val go = CountDownLatch(1)
        // The second of these is asked for with the first written, and not committed.
        val slow = object : AbstractCollection<BodyNode>() {
            override val size = 2
            override fun iterator() = iterator {
                yield(body(2))
                half.countDown()
                go.await()
                yield(body(3))
            }
        }
        val indexing = thread { index.index(slow) }
        half.await()
        try {
            val found = CompletableFuture.supplyAsync {
                val ranked = index.ranking("kitchen", 10_000).next(10)!!.map { it.messageId }
                listOf(
                    index.search("kitchen", 10).map { it.messageId }, ranked,
                    index.passages("kitchen", listOf(body(1).id)).keys.toList(), index.searchFiles("kitchen", 10).map { it.messageId },
                )
            }.get(30, TimeUnit.SECONDS)
            assertEquals(List(4) { listOf(body(1).id) }, found)
        } finally {
            go.countDown()
            indexing.join()
        }
        assertEquals(3, index.search("kitchen", 10).size, "found once it is indexed")
    }

    /** Searches going on all the while: each reads without failing, and gives only what matches, though rows come and go under it. */
    @Test
    fun `an account's mail indexed and removed over and over while it is searched - nothing of it is found once it is removed`() {
        val gone = "gmail:b@example.com"
        fun theirs(n: Int, words: String) = BodyNode("$gone:$words$n", "$gone:t$n", gone, 1000L * n, words, "ada@example.org", "the $words plans ".repeat(200), plain = true, fetchedAt = 1)
        index.index(listOf(body(1)))
        index.indexFiles(listOf(FileDoc("f1", body(1).id, body(1).threadId, "kitchen.pdf", null, null)))
        fun found(): Set<String> {
            val ranking = index.ranking("kitchen", 10_000)
            return generateSequence { ranking.next(1) }.flatten().map { it.messageId }.toSet() +
                index.search("kitchen", 100).map { it.messageId } + index.searchFiles("kitchen", 100, since = 0).map { it.messageId }
        }
        val stop = AtomicBoolean()
        val searching = List(2) {
            CompletableFuture.supplyAsync {
                generateSequence { if (stop.get()) null else found() }.fold(emptySet<String>()) { all, some -> all + some }
            }
        }
        try {
            repeat(60) {
                index.index((1..20).map { theirs(it, "kitchen") })
                index.indexFiles((1..20).map { FileDoc("$gone:f$it", theirs(it, "kitchen").id, "$gone:t$it", "kitchen $it.pdf", null, null) })
                index.removeAccount(gone)
                assertEquals(setOf(body(1).id), found())
                index.index((1..20).map { theirs(it, "garden") })
                index.removeAccount(gone)
            }
        } finally {
            stop.set(true)
        }
        val all = searching.flatMap { it.get(30, TimeUnit.SECONDS) }.toSet()
        assertEquals(emptySet(), all.filter { "garden" in it }.toSet(), "another message, given for one that matched")
    }
}
