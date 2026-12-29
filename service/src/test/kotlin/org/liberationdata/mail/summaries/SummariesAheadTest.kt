package org.liberationdata.mail.summaries

import com.fasterxml.jackson.databind.JsonNode
import org.liberationdata.mail.accounts.Preferences
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.models.ModelWork
import org.liberationdata.mail.models.ModelsException
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.conversationOf
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which conversations are summarised before they are opened, and that one opened never waits for them; made-up mail, a stand-in model. */
class SummariesAheadTest {
    private val dir = Files.createTempDirectory("summaries-ahead")
    private val store = MailStore(dir.resolve("mail.db"))
    private val models = StandIn { "n" to "s" }
    private val logs = ConcurrentLinkedQueue<String>()
    private val work = ModelWork(models, { logs += it }, retryMillis = 60_000, maxRetryMillis = 60_000).start()
    private val preferences = Preferences(null).apply { update { it.copy(summaries = true) } }
    private val summaries = Summaries(store, ContentFiles(dir), models, work, preferences, { logs += it })
    private val ada = Ids.account("ada@example.org")
    private val day = 86_400_000L
    private val today = 1_000 * day
    private val ahead = SummariesAhead(store, summaries, { setOf(ada) }, { setOf("ada@example.org") }, { logs += it }, { today }, idleMillis = 0)

    init {
        store.saveAccount(AccountNode(id = ada, provider = "gmail", email = "ada@example.org"))
    }

    @AfterTest
    fun stop() {
        ahead.close()
        work.close()
        store.close()
        dir.toFile().deleteRecursively()
    }

    private fun words(tag: String, n: Int) = (1..n).joinToString(" ") { "$tag$it" }

    /** Conversation [t], of [n] messages of [words] words, the newest [ago] days ago. */
    private fun put(t: String, ago: Int, n: Int = 3, words: Int = 150, labels: List<String> = listOf("INBOX"), body: Boolean = true) {
        for (i in 1..n) {
            val at = today - ago * day - (n - i) * 1_000L
            store.saveFetched(ada, listOf(Mapping.parse(ada, GmailMessage("$t$i", t, labels, null, at, 100, "text/plain", mapOf("from" to "Tess <tess@example.com>", "message-id" to "<$t$i@x>")))))
            val id = Ids.message(ada, "$t$i")
            if (body) store.saveContent(listOf(MailStore.Content(id, Ids.thread(ada, t), BodyNode(id = id, threadId = Ids.thread(ada, t), account = ada, text = words("$t${i}x", words), plain = true), emptyList())))
        }
    }

    private fun node(t: String) = store.thread(Ids.thread(ada, t))!!
    private fun read(t: String) = summaries.read(node(t), setOf(ada), emptySet())
    private fun open(t: String) = summaries.ask(node(t), setOf(ada), setOf("ada@example.org"))
    /** Which conversation each call was about; "" for one from notes alone. */
    private fun JsonNode.about() = path("messages").firstOrNull()?.path("text")?.asText()?.takeWhile { it.isLetter() }.orEmpty()
    private fun about() = models.asked.toList().map { it.about() }

    private fun await(what: String, test: () -> Boolean) {
        val until = System.nanoTime() + 10_000_000_000
        while (!test()) { check(System.nanoTime() < until) { "never: $what; $logs" }; Thread.sleep(5) }
    }

    /** Every one there is to prepare, in turn. */
    private fun all() {
        while (ahead.next()) await("idle") { summaries.idle() }
    }

    @Test
    fun `the newest long ones of the last 90 days are prepared, one at a time, in the background, once`() {
        put("a", 5); put("b", 1); put("c", 89, labels = emptyList()); put("old", 91)
        put("short", 2, words = 10); put("two", 2, n = 2); put("quiet", 2, labels = listOf("INBOX", "CATEGORY_PROMOTIONS")); put("gone", 2, labels = listOf("TRASH"))
        all()
        assertEquals(listOf("b", "a", "c"), about())
        assertEquals(setOf(Priority.BACKGROUND), models.priorities.toSet())
        assertNotNull(read("b").summary)
        assertNull(read("old").summary)
        assertFalse(ahead.next())
        // More came: that one again.
        put("a", 0, n = 4)
        all()
        assertEquals(listOf("b", "a", "c", "a"), about())
    }

    @Test
    fun `none with summaries off or no model, and one whose bodies come late is prepared then`() {
        put("a", 1, body = false); put("b", 2)
        summaries.set(false)
        assertFalse(ahead.next())
        summaries.set(true)
        models.available = false
        assertFalse(ahead.next())
        models.available = true
        all()
        assertEquals(listOf("b"), about())
        put("a", 1)
        all()
        assertEquals(listOf("b", "a"), about())
    }

    @Test
    fun `one opened goes before the rest of one being prepared, which then goes on from where it was`() {
        put("long", 1, n = 4, words = 3_000); put("b", 2)
        val gate = CountDownLatch(1)
        models.answer = { gate.await(10, TimeUnit.SECONDS); "n" to "s" }
        assertTrue(ahead.next())
        await("begun") { models.asked.size == 1 }
        assertTrue(open("b").writing)
        gate.countDown()
        await("both written") { read("b").summary != null && read("long").summary != null }
        val alone = models.asked.size
        assertEquals("b", about()[1])
        assertEquals(1, models.priorities.count { it == Priority.INTERACTIVE })
        // No part twice: as many calls as it takes with nothing between.
        await("idle") { summaries.idle() }
        summaries.set(false); summaries.set(true)
        assertTrue(ahead.next())
        await("written again") { read("long").summary != null }
        assertEquals(alone - 1, models.asked.size - alone)
    }

    @Test
    fun `one that made way and is opened itself goes on as one asked for`() {
        put("long", 1, n = 4, words = 3_000); put("b", 2)
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        models.answer = { a -> (if (a.about() == "b") second else first).await(10, TimeUnit.SECONDS); "n" to "s" }
        assertTrue(ahead.next())
        await("begun") { models.asked.size == 1 }
        open("b")
        first.countDown()
        await("b begun") { models.asked.size == 2 }
        assertTrue(read("long").due)
        assertTrue(open("long").writing)
        second.countDown()
        await("written") { read("long").summary != null }
        assertEquals(setOf(Priority.INTERACTIVE), models.priorities.drop(1).toSet())
        assertEquals(models.asked.size, models.asked.toSet().size, "no part twice")
    }

    @Test
    fun `one prepared that finds the server busy is left at once, so one opened isn't kept waiting, and is prepared later`() {
        put("a", 1); put("b", 2)
        var busy = true
        models.answer = { if (busy) throw ModelsException.Busy("now") else "n" to "s" }
        assertTrue(ahead.next())
        await("refused") { summaries.refused && summaries.idle() }
        busy = false
        // The queue's own wait after a busy answer is a minute here.
        open("b")
        await("b written") { read("b").summary != null }
        await("idle") { summaries.idle() }
        all()
        assertEquals(listOf("a", "b", "a"), about())
    }

    @Test
    fun `one that fails isn't prepared again until it says something else`() {
        put("a", 1); put("b", 2)
        models.answer = { a -> if (a.about() == "a") throw ModelsException.Failed("no") else "n" to "s" }
        all()
        assertEquals(listOf("a", "b"), about())
        // Opened, it has a try of its own.
        assertTrue(read("a").due)
        models.answer = { "n" to "s" }
        open("a")
        await("a written") { read("a").summary != null }
    }

    @Test
    fun `turned off while one is prepared, it isn't kept, nor any begun after`() {
        put("a", 1); put("b", 2)
        val gate = CountDownLatch(1)
        models.answer = { gate.await(10, TimeUnit.SECONDS); "n" to "s" }
        assertTrue(ahead.next())
        await("begun") { models.asked.size == 1 }
        summaries.set(false)
        gate.countDown()
        assertFalse(ahead.next())
        await("over") { !summaries.read(node("a"), setOf(ada), emptySet()).writing }
        assertNull(store.summary(node("a").conversationOf))
        assertEquals(1, models.asked.size)
    }

    @Test
    fun `one opened while it is prepared goes on as one asked for`() {
        put("long", 1, n = 4, words = 3_000)
        val gate = CountDownLatch(1)
        models.answer = { gate.await(10, TimeUnit.SECONDS); "n" to "s" }
        assertTrue(ahead.next())
        await("begun") { models.asked.size == 1 }
        assertTrue(read("long").due, "so the window asks for it")
        assertTrue(open("long").writing)
        gate.countDown()
        await("written") { read("long").summary != null }
        assertEquals(setOf(Priority.INTERACTIVE), models.priorities.drop(1).toSet())
        assertEquals(models.asked.size, models.asked.toSet().size, "no part twice")
    }

    /** "long", summarised before, is having a message that came since added as it is prepared; [then] begins with that call held, and gets what lets it go. */
    private fun whileAddedTo(then: (CountDownLatch) -> Unit) {
        put("long", 1, n = 4, words = 3_000)
        all()
        put("long", 1, n = 5, words = 3_000)
        val before = models.asked.size
        val gate = CountDownLatch(1)
        models.answer = { gate.await(10, TimeUnit.SECONDS); "n" to "s" }
        assertTrue(ahead.next())
        await("begun") { models.asked.size == before + 1 }
        then(gate)
        await("idle") { summaries.idle() }
        val kept = store.summary(node("long").conversationOf)!!
        assertEquals(5, kept.covers.size)
        assertEquals(0, kept.updates, "from the whole conversation")
    }

    private fun again(t: String) = summaries.ask(node(t), setOf(ada), setOf("ada@example.org"), again = true)

    @Test
    fun `Summarise again on one being added to as it is prepared reads the whole conversation`() = whileAddedTo { gate ->
        assertTrue(again("long").writing)
        gate.countDown()
    }

    @Test
    fun `Summarise again on one that made way as it was added to reads the whole conversation`() = whileAddedTo { gate ->
        put("b", 2)
        val b = CountDownLatch(1)
        models.answer = { a -> if (a.about() == "b") b.await(10, TimeUnit.SECONDS); "n" to "s" }
        open("b")
        gate.countDown()
        await("b begun") { "b" in about() }
        assertTrue(again("long").writing)
        b.countDown()
    }

    @Test
    fun `one that begins to be prepared just as it is opened is written once`() {
        put("a", 1)
        val gate = CountDownLatch(1)
        models.answer = { gate.await(10, TimeUnit.SECONDS); "n" to "s" }
        var begins = true
        val own = object : AbstractSet<String>() {
            override val size = 1
            override fun iterator() = listOf("ada@example.org").iterator()
            // As its messages are read for the one opened.
            override fun contains(element: String): Boolean {
                if (begins) {
                    begins = false
                    assertTrue(ahead.next())
                    await("begun") { models.asked.size == 1 }
                }
                return element == "ada@example.org"
            }
        }
        assertTrue(summaries.ask(node("a"), setOf(ada), own).writing)
        gate.countDown()
        await("idle") { summaries.idle() }
        assertNotNull(read("a").summary)
        assertEquals(listOf("a"), about())
    }

    @Test
    fun `one opened doesn't wait for one prepared to be asked again for its notes`() {
        put("a", 1); put("b", 2)
        val gate = CountDownLatch(1)
        models.answer = { gate.await(10, TimeUnit.SECONDS); (if (models.asked.size == 1) "" else "n") to "s" }
        assertTrue(ahead.next())
        await("begun") { models.asked.size == 1 }
        open("b")
        gate.countDown()
        await("both written") { read("a").summary != null && read("b").summary != null }
        assertEquals(listOf("a", "b", "a"), about())
    }

    @Test
    fun `one that took too long to prepare isn't prepared again, but is written when it is opened`() {
        put("a", 1)
        models.answer = { throw ModelsException.Busy("now", timedOut = true) }
        assertTrue(ahead.next())
        await("refused") { summaries.refused && summaries.idle() }
        assertFalse(ahead.next())
        models.answer = { "n" to "s" }
        assertTrue(open("a").writing)
        await("written") { read("a").summary != null }
    }

    @Test
    fun `a model that turns out not to be there is left for as long as a busy server`() {
        put("a", 1)
        models.answer = { throw ModelsException.NotAvailable("qwen3-4b") }
        assertTrue(ahead.next())
        await("over") { summaries.idle() }
        assertTrue(summaries.refused)
    }

    @Test
    fun `turned off and on again, those written before are prepared again`() {
        put("a", 1)
        all()
        summaries.set(false); summaries.set(true)
        all()
        assertEquals(listOf("a", "a"), about())
        // And all to be written again (#739).
        assertTrue(summaries.again())
        all()
        assertEquals(listOf("a", "a", "a"), about())
    }

    @Test
    fun `mail that changes has them listed again, but not before the wait is over, and one gone to the Trash since is left`() {
        put("a", 1); put("b", 2)
        SummariesAhead(store, summaries, { setOf(ada) }, { emptySet() }, { logs += it }, { today }, idleMillis = 600_000).use { slow ->
            assertTrue(slow.next())
            await("idle") { summaries.idle() }
            put("c", 0)
            put("b", 2, labels = listOf("TRASH"))
            assertFalse(slow.next())
            assertEquals(listOf("a"), about())
        }
        all()
        assertEquals(listOf("a", "c"), about())
    }

    @Test
    fun `one in the Trash as it is looked at, and taken back before they are listed again, is prepared`() {
        put("a", 1); put("b", 2)
        SummariesAhead(store, summaries, { setOf(ada) }, { emptySet() }, { logs += it }, { today }, idleMillis = 600_000).use { slow ->
            assertTrue(slow.next())
            await("idle") { summaries.idle() }
            put("b", 2, labels = listOf("TRASH"))
            assertFalse(slow.next())
            put("b", 2)
            assertTrue(slow.next())
        }
    }

    @Test
    fun `mail that changed is listed again after a listing that failed`() {
        put("a", 1)
        var fails = false
        SummariesAhead(store, summaries, { setOf(ada) }, { emptySet() }, { logs += it }, { check(!fails); today }, idleMillis = 0).use {
            assertTrue(it.next())
            await("idle") { summaries.idle() }
            put("b", 0)
            fails = true
            assertFailsWith<IllegalStateException> { it.next() }
            fails = false
            assertTrue(it.next())
        }
    }

    @Test
    fun `one that can't be read doesn't keep the rest from being prepared`() {
        put("a", 1); put("b", 2)
        var fails = true
        val own = object : AbstractSet<String>() {
            override val size = 1
            override fun iterator() = listOf("ada@example.org").iterator()
            override fun contains(element: String): Boolean = if (fails) error("can't be read") else false
        }
        SummariesAhead(store, summaries, { setOf(ada) }, { own }, { logs += it }, { today }, idleMillis = 0).use {
            assertFailsWith<IllegalStateException> { it.next() }
            fails = false
            assertTrue(it.next())
            await("b written") { read("b").summary != null }
            assertEquals(listOf("b"), about())
        }
    }

    @Test
    fun `it runs by itself, and stops as Mail quits`() {
        put("a", 1); put("b", 2)
        SummariesAhead(store, summaries, { setOf(ada) }, { emptySet() }, { logs += it }, { today }, startMillis = 1, restMillis = 5, idleMillis = 20).start().use {
            await("both") { read("a").summary != null && read("b").summary != null }
        }
        put("c", 0)
        Thread.sleep(100)
        assertEquals(listOf("a", "b"), about())
    }
}
