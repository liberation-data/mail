package org.liberationdata.mail.ai

import org.drivine.manager.PersistenceManager
import org.drivine.query.QueryLanguage
import org.drivine.query.QuerySpecification
import org.drivine.query.Statement
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.AccountEntry
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.aside
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.summaries.OwnMessage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** [Passages]: made-up conversations kept in rag-graph, in a temp file, and found again by their words. No model. */
class PassagesTest {
    private val dir: Path = Files.createTempDirectory("passages")
    private val file: Path = dir.resolve(Passages.FILE)

    @AfterTest
    fun removeFiles() = dir.toFile().deleteRecursively().let { }

    private val plumbing = listOf(
        OwnMessage("m1", "Ada", 1_760_000_000_000, "The plumber can come on Thursday to fix the leaking boiler."),
        OwnMessage("m2", "you", 1_760_000_100_000, "Thursday works. Please ask him to bring a spare valve."),
    )
    private val picnic = listOf(
        OwnMessage("m3", "Grace", 1_760_000_200_000, "Shall we have the picnic by the river on Saturday?"),
    )

    @Test
    fun `a conversation's messages are found by their words, each passage naming its conversation and message`() {
        Passages(file).use { p ->
            p.keep("t1", plumbing)
            p.keep("t2", picnic)
            val boiler = p.search("boiler")
            assertEquals(listOf("t1" to "m1"), boiler.map { it.thread to it.message })
            assertTrue("leaking boiler" in boiler.single().text)
            assertTrue(boiler.single().score > 0)
            assertEquals(listOf("t1" to "m2"), p.search("spare valve").map { it.thread to it.message })
            assertEquals(listOf("t2" to "m3"), p.search("river").map { it.thread to it.message })
            assertEquals(emptyList(), p.search("invoice"))
            assertEquals(emptyList(), p.search("  "))
        }
    }

    /** What is typed is words: Drivine's full-text query language (NOT, OR, a field's name and colon) never reads it. */
    @Test
    fun `words that are a query language's are looked for as words`() {
        Passages(file).use { p ->
            p.keep("t1", plumbing)
            assertEquals(listOf("t1" to "m1"), p.search("NOT boiler").map { it.thread to it.message }, "NOT, not its operator")
            assertEquals(listOf("t1" to "m2"), p.search("Valve:").map { it.thread to it.message }, "a colon, not a field")
            assertEquals(listOf("t1" to "m1"), p.search("NEAR(boiler)").map { it.thread to it.message })
            assertEquals(emptyList(), p.search("OR"))
            assertEquals(emptyList(), p.search(":-*"))
        }
    }

    @Test
    fun `keeping a conversation again replaces what was kept of it, and forgetting it leaves the others`() {
        Passages(file).use { p ->
            p.keep("t1", plumbing)
            p.keep("t2", picnic)
            p.keep("t1", plumbing.take(1) + OwnMessage("m4", "you", 1_760_000_300_000, "Friday instead, the valve is late."))
            assertEquals(emptyList(), p.search("spare"), "the message no longer in it")
            assertEquals(listOf("t1" to "m4"), p.search("Friday").map { it.thread to it.message })
            assertEquals(1, p.search("boiler").size, "kept once, not twice")
            p.forget("t1")
            assertEquals(emptyList(), p.search("boiler"))
            assertEquals(listOf("t2" to "m3"), p.search("picnic").map { it.thread to it.message })
            p.keep("t2", listOf(OwnMessage("m3", "Grace", 1_760_000_200_000, "  ")))
            assertEquals(emptyList(), p.search("picnic"), "a conversation with no words of its own left is forgotten")
        }
    }

    private val ada = "gmail:ada@example.org"
    private val bob = "imap:bob@example.com"

    @Test
    fun `an account's passages go as it is signed out of, and those of accounts Mail no longer has as they are opened`() {
        Passages(file).use { p ->
            p.keep("$ada:t:1", plumbing)
            p.keep("$bob:t:2", picnic)
            p.keep("t3", listOf(OwnMessage("m5", "Ada", 1_760_000_400_000, "The boiler is fixed.")))
            assertEquals(2, p.forgetAccount(ada))
            assertEquals(listOf("t3"), p.search("boiler").map { it.thread }, "of no account named, not of Ada's")
            assertEquals(listOf("$bob:t:2"), p.search("river").map { it.thread })
            assertEquals(0, p.forgetAccount("gmail:bob@example.com"), "another provider's account at that address")
            p.keep("$ada:t:1", plumbing)
        }
        Passages(file).use { p ->
            assertEquals(3, p.keepAccounts(listOf(bob)), "Ada's, and one of no account")
            assertEquals(emptyList(), p.search("boiler"))
            assertEquals(listOf("$bob:t:2"), p.search("river").map { it.thread })
            assertEquals(0, p.keepAccounts(listOf(bob)))
        }
    }

    @Test
    fun `Mail's AI forgets an account's passages as it is signed out of, and those signed out of while it wasn't open as it opens them`() {
        Passages(file).use { p ->
            p.keep("$ada:t:1", plumbing)
            p.keep("$bob:t:2", picnic)
        }
        val accounts = mutableListOf(bob)
        val ai = Ai(FakeModels(), messagesOf = { if (Ids.accountOf(it) in accounts) picnic else null }, openPassages = { Passages(file) }, accounts = { accounts.toList() })
        assertEquals(0, ai.forgetAccount(bob), "not open yet: nothing to forget")
        ai.start {}
        try {
            ai.loaded.get(60, TimeUnit.SECONDS)
            assertEquals(emptyList(), ai.searchPassages("boiler"), "Ada's, signed out of before, gone as they opened")
            assertEquals(listOf("$bob:t:2"), ai.searchPassages("river").map { it.thread })
            accounts.clear()
            assertEquals(1, ai.forgetAccount(bob))
            assertEquals(emptyList(), ai.searchPassages("river"))
        } finally {
            ai.close()
        }
    }

    /** Signing out takes an account from the store before the list: one still in the store wasn't signed out of (#834). */
    @Test
    fun `the passages of an account in the store stay, though the list of accounts was lost`() {
        val imap = Ids.account("bob@example.org", "imap")
        val listed = Ids.account("cy@example.org")
        val list = dir.resolve("accounts.json")
        MailStore(dir.resolve("mail.db")).use { store ->
            store.saveAccount(AccountNode(imap, "imap", "bob@example.org"))
            val accounts = Accounts(store, MemorySecrets(), AccountList(list), ContentFiles(dir), null, gmailFor = { error("no Gmail here") }, signIn = null, sync = false, log = {})
            fun opened() {
                val ai = Ai(FakeModels(), openPassages = { Passages(file) }, accounts = accounts::kept).start {}
                try {
                    ai.loaded.get(60, TimeUnit.SECONDS)
                } finally {
                    ai.close()
                }
            }
            fun kept() = Passages(file).use { p -> p.search("boiler river").map { it.thread }.toSet() }
            Passages(file).use { p ->
                p.keep("$ada:t:1", plumbing)
                p.keep("$imap:t:2", picnic)
                p.keep("$listed:t:3", picnic)
            }
            // On the list alone, as a sign-out cut off after the store leaves one: its passages go once it is signed out of again.
            AccountList(list).save(listOf(AccountEntry("cy@example.org")))
            opened()
            assertEquals(setOf("$imap:t:2", "$listed:t:3"), kept(), "only Ada's, in neither, went")
            assertTrue(accounts.remove(listed))
            assertEquals("[ ]", Files.readString(list))
            opened()
            assertEquals(setOf("$imap:t:2"), kept())
            // The list made again from the store: signed out of there, it is in neither (#837).
            Files.delete(list)
            accounts.migrate(dir.resolve("none.json"))
            assertTrue(accounts.remove(imap))
            opened()
            assertEquals(emptySet(), kept())
        }
    }

    @Test
    fun `what was kept is there when it is opened again`() {
        Passages(file).use { it.keep("t2", picnic) }
        Passages(file).use { p -> assertEquals(listOf("t2" to "m3"), p.search("river").map { it.thread to it.message }) }
    }

    @Test
    fun `Mail's AI opens them once loaded, keeps a conversation's as Mail shows it, and forgets one it no longer shows`() {
        var shown = true
        val ai = Ai(FakeModels(), messagesOf = { if (it == "t1" && shown) plumbing else null }, openPassages = { Passages(file) }, accounts = { emptyList() }).start {}
        try {
            ai.loaded.get(60, TimeUnit.SECONDS)
            ai.keepPassages("t1")
            assertEquals(listOf("t1" to "m1"), ai.searchPassages("boiler").map { it.thread to it.message })
            shown = false
            ai.keepPassages("t1")
            assertEquals(emptyList(), ai.searchPassages("boiler"))
        } finally {
            ai.close()
        }
    }

    /** An [Ai] with its passages in [file], ready, whose read of a conversation's messages waits for [go] once [reading] is counted down. */
    private class Keeping(file: Path, closeWait: java.time.Duration) {
        val reading = CountDownLatch(1)
        val go = CountDownLatch(1)
        lateinit var passages: Passages
        val ai = Ai(FakeModels(), messagesOf = { reading.countDown(); go.await(); listOf(OwnMessage("m1", "Ada", 1, "The plumber can come on Thursday.")) },
            openPassages = { Passages(file).also { passages = it } }, accounts = { emptyList() }, closeWait = closeWait).start {}
        init { ai.loaded.get(60, TimeUnit.SECONDS) }
    }

    @Test
    fun `closing waits for a write of the passages in progress, then closes them, and nothing is written after`() {
        val k = Keeping(file, java.time.Duration.ofSeconds(60))
        val keeping = aside { k.ai.keepPassages("t1") }
        assertTrue(k.reading.await(10, TimeUnit.SECONDS))
        val closing = aside { k.ai.close() }
        Thread.sleep(300)
        assertFalse(closing.isDone, "not closed under the write")
        k.go.countDown()
        keeping.get(10, TimeUnit.SECONDS)
        closing.get(10, TimeUnit.SECONDS)
        assertFails("closed once the write ended") { k.passages.search("plumber") }
        assertEquals("Mail is closing.", assertFailsWith<Ai.NotReady> { k.ai.keepPassages("t1") }.message)
        assertEquals(0, k.ai.forgetAccount("a"), "a sign-out after it writes nothing")
        Passages(file).use { p -> assertEquals(listOf("t1"), p.search("plumber").map { it.thread }, "the write in progress was kept") }
    }

    @Test
    fun `a write that outlasts closing's wait closes the passages itself as it ends`() {
        val k = Keeping(file, java.time.Duration.ofMillis(100))
        val keeping = aside { k.ai.keepPassages("t1") }
        assertTrue(k.reading.await(10, TimeUnit.SECONDS))
        k.ai.close()
        assertEquals(emptyList(), k.passages.search("plumber"), "still open, as the write goes on: closing didn't wait for it")
        k.go.countDown()
        keeping.get(10, TimeUnit.SECONDS)
        assertFails("closed by the write as it ended") { k.passages.search("plumber") }
    }

    @Test
    fun `closed while the opening forgets accounts signed out of, past closing's wait, the opening closes them and is never ready`() {
        val reading = CountDownLatch(1)
        val go = CountDownLatch(1)
        lateinit var passages: Passages
        val before = Thread.getAllStackTraces().keys
        val ai = Ai(FakeModels(), openPassages = { Passages(file).also { passages = it } },
            accounts = { reading.countDown(); go.await(); emptyList() }, closeWait = java.time.Duration.ofMillis(100)).start {}
        val opening = Thread.getAllStackTraces().keys.single { it.name == "ai" && it !in before }
        assertTrue(reading.await(60, TimeUnit.SECONDS))
        ai.close()
        assertEquals(emptyList(), passages.search("plumber"), "still open, as the opening goes on: closing didn't wait for it")
        go.countDown()
        opening.join(10_000)
        assertFalse(opening.isAlive)
        assertFalse(ai.ready)
        assertFalse(ai.loaded.isDone)
        assertFails("closed by the opening as it ended") { passages.search("plumber") }
    }

    @Test
    fun `with none opened, or none opening, there are no passages, and why is said`() {
        val none = Ai(FakeModels(), accounts = { emptyList() }).start {}
        try {
            none.loaded.get(60, TimeUnit.SECONDS)
            assertEquals("Mail’s AI keeps no passages here.", assertFailsWith<Ai.NotReady> { none.searchPassages("boiler") }.message)
        } finally {
            none.close()
        }
        val broken = Ai(FakeModels(), openPassages = { error("a damaged file") }, accounts = { emptyList() }).start {}
        try {
            assertIs<Ai.NotReady>(assertFailsWith<ExecutionException> { broken.loaded.get(60, TimeUnit.SECONDS) }.cause)
            assertIs<Ai.State.Failed>(broken.state)
            assertFailsWith<Ai.NotReady> { broken.keepPassages("t1") }
        } finally {
            broken.close()
        }
        // Mail's accounts not read as they open: the AI fails, and nothing kept is forgotten.
        Passages(file).use { it.keep("t2", picnic) }
        val unread = Ai(FakeModels(), openPassages = { Passages(file) }, accounts = { error("the list couldn't be read") }).start {}
        try {
            assertIs<Ai.NotReady>(assertFailsWith<ExecutionException> { unread.loaded.get(60, TimeUnit.SECONDS) }.cause)
            assertIs<Ai.State.Failed>(unread.state)
        } finally {
            unread.close()
        }
        Passages(file).use { p -> assertEquals(listOf("t2" to "m3"), p.search("river").map { it.thread to it.message }) }
    }

    /** Every read the store makes, through [Passages]' own persistence manager. */
    private val asked = ConcurrentLinkedQueue<QuerySpecification<*>>()
    private val recording: (PersistenceManager) -> PersistenceManager = { pm ->
        object : PersistenceManager by pm {
            override fun <T : Any> query(spec: QuerySpecification<T>): List<T> {
                asked += spec
                return pm.query(spec)
            }
        }
    }

    /** SQLite's plan of [spec], a read the object manager made in SQL (Drivine plans only Cypher): one line a step. */
    private fun planOfSql(pm: PersistenceManager, spec: QuerySpecification<*>): List<String> = pm.query(
        QuerySpecification.withStatement(Statement("EXPLAIN QUERY PLAN " + spec.statement!!.text, QueryLanguage.SQL))
            .bind(spec.parameters).transform(List::class.java),
    ).map { it[3].toString() }

    /**
     * embabel-agent-rag-graph#91: storing a document reads its chunks by `root_document_id`, which rag-graph's own indexes
     * don't serve on SQLite, so each read went through every chunk in the store. The very read rag-graph makes as it stores
     * a message, planned by SQLite: by Mail's index ([Passages.CHUNK_BY_DOCUMENT]), and without it, as rag-graph alone has
     * it, through every chunk. And rag-graph#97: the lookup by uri a changed message's document is replaced from, by
     * [Passages.BY_URI], and without it through every document.
     */
    @Test
    fun `storing a message reads its own chunks by an index, not every chunk in the store (rag-graph#91)`() {
        Passages(file, NoEmbeddings, recording).use { p ->
            p.keep("t2", picnic)
            asked.clear()
            p.keep("t1", plumbing)
            // The read of a document's chunks (ChunkPlaceFragment by rootDocumentId), once for each message: the only one naming both.
            val reads = asked.filter { it.statement?.text.orEmpty().let { s -> "\"Chunk\"" in s && "root_document_id" in s && "ordinal" !in s } }
            assertEquals(2, reads.size, "a read of its chunks as each message is stored: ${asked.map { it.statement?.text }}")
            val read = reads.first()
            val withIndex = planOfSql(p.pm, read)
            assertTrue(withIndex.single().startsWith("SEARCH n_ USING INDEX drivine_ix2_Chunkrootdocumentid_"), "by Mail's index: $withIndex")

            assertTrue(p.pm.indexes.drop(Passages.CHUNK_BY_DOCUMENT))
            val without = planOfSql(p.pm, read)
            // Every chunk: SQLite reads them all, through whichever of rag-graph's chunk indexes covers every one.
            assertTrue(without.single().startsWith("SCAN n_"), "without it, every chunk: $without")
            println("rag-graph#91, the read of a document's chunks as it is stored:\n  with Mail's index: $withIndex\n  rag-graph's own:   $without")

            // embabel-agent-rag-graph#97: a message whose words changed has its document replaced, found by its uri first.
            asked.clear()
            p.keep("t1", plumbing.take(1) + plumbing[1].copy(text = "Friday instead, the valve is late."))
            val byUri = asked.filter { it.statement?.text.orEmpty().let { s -> "\"ContentElement\"" in s && "uri" in s } }
            assertTrue(byUri.isNotEmpty(), "a lookup by uri as a changed message is replaced: ${asked.map { it.statement?.text }}")
            val uriWithIndex = planOfSql(p.pm, byUri.first())
            assertTrue(uriWithIndex.any { it.startsWith("SEARCH n_ USING INDEX drivine_ix2_ContentElementuri_") } && uriWithIndex.none { it.startsWith("SCAN") }, "by Mail's index: $uriWithIndex")
            assertTrue(p.pm.indexes.drop(Passages.BY_URI))
            val uriWithout = planOfSql(p.pm, byUri.first())
            assertTrue(uriWithout.any { it.startsWith("SCAN n_") }, "without it, every element: $uriWithout")
            println("rag-graph#97, the lookup of a document by its uri as it is replaced:\n  with Mail's index: $uriWithIndex\n  rag-graph's own:   $uriWithout")
        }
        // Made again when opened.
        Passages(file).use { p ->
            assertTrue(p.pm.indexes.find(Passages.CHUNK_BY_DOCUMENT) != null)
            assertTrue(p.pm.indexes.find(Passages.BY_URI) != null)
        }
    }

    /** What is kept of a conversation is found by its own index ([Passages.BY_THREAD]), not by reading every message's document. */
    @Test
    fun `what is kept of a conversation is looked up by an index`() {
        Passages(file, NoEmbeddings, recording).use { p ->
            p.keep("t2", picnic)
            asked.clear()
            p.keep("t1", plumbing)
            val lookup = asked.single { "metadata.thread" in it.statement?.text.orEmpty() }
            val plan = p.pm.plan(lookup).lines
            println("The lookup of what is kept of a conversation: $plan")
            assertTrue(plan.any { "USING INDEX drivine_ix2_Documentmetadatathread_" in it } && plan.none { it.trimStart().startsWith("SCAN") }, "by its index: $plan")
        }
    }
}
