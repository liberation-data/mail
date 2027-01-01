package org.liberationdata.mail.search

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.imap.ImapAddressesAgain
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.sync.ForgetContent
import org.liberationdata.mail.sync.NamesSource
import org.liberationdata.mail.sync.SyncStoppedException
import org.liberationdata.mail.sync.deleteShortly
import org.liberationdata.mail.sync.saveInPlace
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Signing out erases the account's data from disk, not only from Mail's view, and the search index is rewritten whole for
 * that, which takes seconds for a big one (1 GB: 7 s). What writes it with the store's lock held, come then, waits
 * before taking that lock, so the window's writes to the store don't wait for the index too.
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

    private fun body(n: Int, words: String) = BodyNode(Ids.message("gmail:a@example.com", "m$n"), "gmail:a@example.com:t$n", "gmail:a@example.com", 1000L * n, "About $n", "ada@example.org", words, plain = true, fetchedAt = 1)

    /** Erases the index as [work], which writes the store and the index, comes, and then a change of the window's: that one mustn't wait. */
    private fun windowGoesOnBeside(work: () -> Unit) {
        store.execForTest("CREATE (b:Body {id: 'w'})")
        var working: CompletableFuture<Void>? = null
        var wrote = false
        index.erasingNow = {
            working = CompletableFuture.runAsync(work)
            Thread.sleep(200)
            // And the window marks something read.
            wrote = CompletableFuture.runAsync { store.execForTest("MATCH (b:Body {id: 'w'}) SET b.seen = 1") }.thenApply { true }.completeOnTimeout(false, 5, TimeUnit.SECONDS).get()
        }
        assertTrue(index.erase())
        assertTrue(wrote, "the window's write waited for the erase")
        working!!.get(10, TimeUnit.SECONDS)
    }

    private fun twentyHalfDeleted() {
        index.index((0 until 20).map { body(it, "plans $it kitchen") })
        index.removeMessages((0 until 20 step 2).map { Ids.message("gmail:a@example.com", "m$it") })
    }

    @Test
    fun `the window's writes don't wait for an erase of the search index, which a content fetch waits for before the store's lock`() {
        twentyHalfDeleted()
        // As it writes ([ContentFetcher]).
        windowGoesOnBeside { index.beside(store) { store.alone { index.index(listOf(body(99, "written meanwhile"))) } } }
        assertEquals(1, index.search("meanwhile", 10).size)
        assertEquals(10, index.search("kitchen", 100).size)
    }

    private fun stored(account: String, n: Int, from: String, at: Long = 1000L * n) = Mapping.parse(
        account, GmailMessage("m$n", "t$n", listOf("INBOX"), null, at, null, null, mapOf("from" to from, "to" to "a@example.com", "subject" to "About $n", "message-id" to "<$n@example.org>")),
    )

    @Test
    fun `nor does a sync that deletes messages, or puts a newer version in one's place (#815)`() {
        val account = "gmail:a@example.com"
        twentyHalfDeleted()
        store.saveFetched(account, listOf(stored(account, 1, "ada@example.org"), stored(account, 3, "ada@example.org")))
        val forget = ForgetContent(store, ContentFiles(dir.resolve("data")), index)
        windowGoesOnBeside { store.deleteShortly(listOf(Ids.message(account, "m1")), forget) { store.alone(it) } }
        assertEquals(9, index.search("kitchen", 100).size)
        // Held under another id of Mail's: an older version of it.
        store.execForTest("MATCH (m:Message {id: \$id}) SET m.providerId = 'm5'", mapOf("id" to Ids.message(account, "m3")))
        index.erasingNow = null
        store.execForTest("MATCH (b:Body {id: 'w'}) DELETE b")
        windowGoesOnBeside { store.saveInPlace(account, listOf(stored(account, 5, "ada@example.org")), forget) }
        assertEquals(8, index.search("kitchen", 100).size)
    }

    @Test
    fun `nor do older messages' addresses put right (#815)`() {
        val account = "imap:a@example.com"
        store.saveFetched(account, listOf(stored(account, 1, "${String("Zoë".toByteArray(), Charsets.ISO_8859_1)} <zoe@example.org>", at = System.currentTimeMillis())))
        val id = store.held(account).single().id
        assertTrue(store.messages(listOf(id)).single().misread())
        store.saveBodies(listOf(body(1, "plans").copy(id = id, account = account)))
        val right = object : NamesSource {
            override fun headers(messages: List<MailStore.Unnamed>) = messages.associate { it.providerId to mapOf("from" to "Zoë <zoe@example.org>", "subject" to "About 1", "to" to "a@example.com") }
        }
        windowGoesOnBeside { ImapAddressesAgain(store, account, right, LinkedBlockingQueue(), log = { error(it) }, searched = index::index, index = index).run({ false }) {} }
        assertEquals("Zoë", store.messages(listOf(id)).single().fromName)
        assertEquals(1, index.search("Zoë", 10).size)
    }

    @Test
    fun `work stopped while it waits for an erase writes nothing after it (#815)`() {
        val account = "imap:a@example.com"
        store.saveFetched(account, listOf(stored(account, 1, "${String("Zoë".toByteArray(), Charsets.ISO_8859_1)} <zoe@example.org>", at = System.currentTimeMillis())))
        val before = store.messages(listOf(store.held(account).single().id)).single()
        val stopped = AtomicBoolean()
        val right = object : NamesSource {
            override fun headers(messages: List<MailStore.Unnamed>) = messages.associate { it.providerId to mapOf("from" to "Zoë <zoe@example.org>", "subject" to "About 1", "to" to "a@example.com") }
                // Said once it waits.
                .also { CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS).execute { stopped.set(true) } }
        }
        windowGoesOnBeside {
            assertFailsWith<SyncStoppedException> { ImapAddressesAgain(store, account, right, LinkedBlockingQueue(), log = { error(it) }, searched = index::index, index = index).run(stopped::get) {} }
        }
        assertEquals(before, store.messages(listOf(before.id)).single())
    }
}
