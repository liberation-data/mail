package org.liberationdata.mail.search

import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Signing out erases the account's data from disk, not only from Mail's view, and the search index is rewritten whole for
 * that, which takes seconds for a big one (1 GB: 7 s). A content fetch indexes with the store's lock held: come then, it
 * waits before taking that lock, so the window's writes to the store don't wait for the index too.
 */
class SearchEraseBesideTest {
    private val dir = Files.createTempDirectory("search-erase-beside")
    private val store = MailStore(dir.resolve("mail.db"))
    private val index = SearchIndex(dir.resolve("search.db"))

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        index.close()
        store.close()
        dir.deleteRecursively()
    }

    private fun body(n: Int, words: String) = BodyNode("gmail:a@example.com:m$n", "gmail:a@example.com:t$n", "gmail:a@example.com", 1000L * n, "About $n", "ada@example.org", words, plain = true, fetchedAt = 1)

    @Test
    fun `the window's writes don't wait for an erase of the search index, which a content fetch waits for before the store's lock`() {
        index.index((0 until 20).map { body(it, "plans $it kitchen") })
        index.removeMessages((0 until 20 step 2).map { "gmail:a@example.com:m$it" })
        store.execForTest("CREATE (b:Body {id: 'w'})")
        var fetched: CompletableFuture<Void>? = null
        var wrote = false
        index.erasingNow = {
            // A content fetch comes as the index is being erased, as it writes ([ContentFetcher]).
            fetched = CompletableFuture.runAsync { index.beside(store) { store.alone { index.index(listOf(body(99, "written meanwhile"))) } } }
            Thread.sleep(200)
            // And the window marks something read.
            wrote = CompletableFuture.runAsync { store.execForTest("MATCH (b:Body {id: 'w'}) SET b.seen = 1") }.thenApply { true }.completeOnTimeout(false, 5, TimeUnit.SECONDS).get()
        }
        assertTrue(index.erase())
        assertTrue(wrote, "the window's write waited for the erase")
        fetched!!.get(10, TimeUnit.SECONDS)
        assertEquals(1, index.search("meanwhile", 10).size)
        assertEquals(10, index.search("kitchen", 100).size)
    }
}
