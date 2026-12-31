package org.liberationdata.mail.summaries

import org.liberationdata.mail.accounts.Preferences
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.models.ModelName
import org.liberationdata.mail.models.ModelWork
import org.liberationdata.mail.models.ModelsException
import org.liberationdata.mail.models.ModelsStatus
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.SummaryNode
import org.liberationdata.mail.store.conversationOf
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** When a conversation's summary is written, kept, added to and gone, over a made-up store and a stand-in model. */
class SummariesTest {
    private val dir = Files.createTempDirectory("summaries")
    private val store = MailStore(dir.resolve("mail.db"))
    private val files = ContentFiles(dir)
    private val models = StandIn()
    private val logs = ConcurrentLinkedQueue<String>()
    private val work = ModelWork(models, { logs += it }, retryMillis = 20, maxRetryMillis = 20).start()
    private val preferences = Preferences(null).apply { update { it.copy(summaries = true) } }
    @Volatile private var now = 1_000_000L
    private val summaries = Summaries(store, files, models, work, preferences, { logs += it }, { now })
    private val told = ConcurrentLinkedQueue<String>()
    private val ada = Ids.account("ada@example.org")
    private val bob = Ids.account("bob@example.org")

    init {
        for (a in listOf(ada, bob)) store.saveAccount(AccountNode(id = a, provider = "gmail", email = Ids.emailOf(a)))
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.SUMMARIES) told += ids }
    }

    @AfterTest
    fun stop() {
        work.close()
        store.close()
        dir.toFile().deleteRecursively()
        assertTrue(logs.none { "word" in it || "Ada" in it || "example" in it }, "words of the mail in the log: $logs")
    }

    /** About 15,000 tokens, more than a call takes. */
    private val long = words("long", 5_000)

    private fun words(tag: String, n: Int) = (1..n).joinToString(" ") { "$tag$it" }

    /** A message stored with its body, [n] days in. */
    private fun put(n: Int, text: String = words("word${n}x", 150), thread: String = "t", acct: String = ada, from: String = "Tess <tess@example.com>", labels: List<String> = listOf("INBOX"), body: Boolean = true, html: String? = null, at: Long = n * 86_400_000L, messageId: String = "$n@x", id: String = "m$n", answers: String? = null, to: String? = null, cc: String? = null) {
        val headers = mapOf("from" to from, "message-id" to "<$messageId>") + listOfNotNull(answers?.let { "in-reply-to" to "<$it>" }, to?.let { "to" to it }, cc?.let { "cc" to it })
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage(id, thread, labels, null, at, 100, "text/plain", headers))))
        val mid = Ids.message(acct, id)
        if (body) store.saveContent(listOf(MailStore.Content(mid, Ids.thread(acct, thread), BodyNode(id = mid, threadId = Ids.thread(acct, thread), account = acct, text = text, plain = html == null, htmlFile = html?.let { files.saveHtml(mid, it) }), emptyList())))
    }

    private fun node(thread: String = "t", acct: String = ada) = store.thread(Ids.thread(acct, thread))!!
    private fun ask(thread: String = "t", again: Boolean = false, shown: Set<String> = setOf(ada, bob), acct: String = ada, only: String? = null) = models.beforeAnswering { summaries.ask(node(thread, acct), shown, setOf("ada@example.org"), only, again) }
    private fun read(thread: String = "t", shown: Set<String> = setOf(ada, bob), acct: String = ada) = summaries.read(node(thread, acct), shown, setOf("ada@example.org"))

    private fun await(what: String, test: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!test()) {
            assertTrue(System.currentTimeMillis() < until, what)
            Thread.sleep(5)
        }
    }

    /** Asks, and waits for it to be written. */
    private fun written(thread: String = "t", again: Boolean = false): SummaryShown {
        assertTrue(ask(thread, again).writing)
        await("written") { !read(thread).writing }
        return assertNotNull(read(thread).summary)
    }

    @Test
    fun `those another model wrote, or an older Mail, are gone as Mail starts, and written again (#739)`() {
        for (n in 1..3) put(n)
        written()
        assertEquals(0, summaries.dropOld(), "this model's stay")
        val kept = store.summary(node().conversationOf)!!
        store.saveSummary(kept.copy(writtenWith = null))
        assertEquals(1, summaries.dropOld(), "from before it was kept")
        assertNull(read().summary)
        written()
        preferences.update { it.copy(models = mapOf("summary" to "qwen3-4b")) }
        assertEquals(1, summaries.dropOld(), "another model's")
        assertTrue(read().due)
        written()
        assertEquals(0, summaries.dropOld())
    }

    @Test
    fun `an older Mail's summaries stay while that they were on couldn't be saved, or they would be off for good (#739)`() {
        for (n in 1..3) put(n)
        written()
        store.saveSummary(store.summary(node().conversationOf)!!.copy(writtenWith = null))
        // Not a file that can be written: a folder with something in it.
        val file = Files.createDirectories(dir.resolve("unsaved.json/x")).parent
        val summaries = Summaries(store, files, models, work, Preferences(file))
        assertTrue(runCatching { summaries.keepOn() }.isFailure)
        assertEquals(0, summaries.dropOld())
        assertTrue(store.hasSummaries(), "the next start goes by them")
    }

    @Test
    fun `all written again when asked, unless none could be (#739)`() {
        for (n in 1..3) put(n)
        written()
        models.state = ModelsStatus.NOT_RUNNING
        assertFalse(summaries.again())
        assertNotNull(read().summary, "kept while no model could write it again")
        models.state = ModelsStatus.RUNNING
        // One being written then is from before: it isn't kept.
        val gate = java.util.concurrent.CountDownLatch(1)
        models.answer = { gate.await(10, java.util.concurrent.TimeUnit.SECONDS); "Old." }
        val before = models.asked.size
        summaries.ask(node(), setOf(ada, bob), setOf("ada@example.org"), again = true)
        await("begun") { models.asked.size > before }
        assertTrue(summaries.again())
        models.answer = { "New." }
        gate.countDown()
        await("idle") { summaries.idle() }
        assertNull(read().summary)
        assertEquals("New.", written().text)
        summaries.set(false)
        assertFalse(summaries.again())
    }

    /** As a Mail with these [was] set starts on the store: what it is then, and whether it is on. */
    private fun started(was: Boolean?): Pair<Boolean?, Boolean> {
        val preferences = Preferences(dir.resolve("started.json")).apply { update { it.copy(summaries = was) } }
        Summaries(store, files, models, work, preferences).keepOn()
        return Preferences(dir.resolve("started.json")).get().let { it.summaries to it.wantsSummaries() }
    }

    @Test
    fun `off until turned on, but a store that has some from when they were on by default stays on (#663)`() {
        assertEquals(null to false, started(null))
        for (n in 1..3) put(n)
        written()
        assertEquals(true to true, started(null))
        // What someone set stands.
        assertEquals(false to false, started(false))
        summaries.set(false)
        assertEquals(null to false, started(null), "those written are gone with the switch")
        assertEquals(true to true, started(true))
    }

    @Test
    fun `a long conversation is summarised when asked for, at interactive priority, naming the model, when, and from how many messages`() {
        put(1)
        put(2, from = "Ada <ADA@example.org>")
        put(3)
        assertEquals(SummaryView(node().conversationOf, null, writing = false, due = true), read())
        assertTrue(models.asked.isEmpty(), "reading asks nothing of a model")
        // The model as people say it (models.json), not as Fornax4j titled it.
        assertEquals(SummaryShown("Ada waits for you.", listOf(Sentence("Ada waits for you.", listOf(Cite("3@x", "word3x1 word3x2 word3x3")))), "Qwen3 4B", now, 3, 0), written())
        assertEquals(listOf("Tess", "you", "Tess"), models.asked.single().path("messages").map { it.path("from").asText() })
        assertEquals(listOf(Priority.INTERACTIVE), models.priorities.toList())
        // Told of just after it stops being written.
        await("told of") { told.isNotEmpty() }
        assertEquals(listOf(node().conversationOf), told.toList())
        // Asked again with nothing new: as kept.
        assertFalse(ask().writing)
        assertEquals(1, models.asked.size)
        // A model with no name of its own goes by its id.
        models.model = ModelName("qwen3-8b", null)
        assertEquals("qwen3-8b", written(again = true).model)
        // One Mail names goes by its name as people say it, not by Fornax4j's title from its file, kept or not.
        models.model = ModelName("gemma4-e4b-q4", "gemma-4-E4B-it")
        assertEquals("Gemma 4 E4B", written(again = true).model)
        store.saveSummary(store.summary(node().conversationOf)!!.copy(modelTitle = "Gemma 4 E4B (Q4_0, text only)"))
        assertEquals("Gemma 4 E4B", read().summary!!.model)
    }

    @Test
    fun `too short, in Quiet, in the Trash, or not all here yet - none is written`() {
        put(1, words("a", 300), "two"); put(2, words("b", 300), "two")
        put(3, "Yes", "short"); put(4, "No", "short"); put(5, words("c", 397), "short")
        for (n in 6..8) put(n, thread = "quiet", labels = listOf("INBOX", "CATEGORY_PROMOTIONS"))
        for (n in 9..11) put(n, thread = "trash", labels = listOf("TRASH"))
        for (n in 12..14) put(n, thread = "coming", body = n != 13)
        for (n in 15..17) put(n, thread = "draft", labels = listOf(if (n == 17) "DRAFT" else "INBOX"))
        for (t in listOf("two", "short", "quiet", "trash", "coming", "draft")) assertFalse(ask(t).writing, t)
        // One more word makes the second long.
        put(18, "Agreed", "short")
        assertTrue(ask("short").writing)
    }

    @Test
    fun `none is asked for with no server, no model, or summaries turned off`() {
        for (n in 1..3) put(n)
        models.state = ModelsStatus.NOT_RUNNING
        assertFalse(ask().writing)
        models.state = ModelsStatus.RUNNING
        for (missing in listOf(false, null)) {
            models.available = missing
            assertFalse(ask().writing)
        }
        models.available = true
        written()
        summaries.set(false)
        assertNull(read().summary)
        assertFalse(ask().writing)
        assertNull(store.summary(node().conversationOf), "turned off, those kept are gone")
        summaries.set(true)
        assertNull(read().summary)
        assertTrue(ask().writing)
    }

    @Test
    fun `what was picked before stands for its messages as more come, and the old summary shows meanwhile`() {
        for (n in 1..3) put(n)
        // More than one call: a shorter one is read again whole.
        put(1, long)
        written()
        assertTrue(models.picks.isNotEmpty())
        models.asked.clear()
        models.picks.clear()
        put(4, "One more thing")
        assertEquals(1, read().summary!!.newer)
        val gate = CountDownLatch(1)
        models.answer = { gate.await(10, TimeUnit.SECONDS); "Tess has one more thing." }
        val meanwhile = ask()
        assertTrue(meanwhile.writing)
        assertEquals("Ada waits for you." to 1, meanwhile.summary!!.let { it.text to it.newer })
        gate.countDown()
        await("written") { !read().writing }
        assertEquals(SummaryShown("Tess has one more thing.", listOf(Sentence("Tess has one more thing.", listOf(Cite("4@x", "One more thing")))), "Qwen3 4B", now, 4, 0), read().summary)
        assertTrue(models.picks.isEmpty())
        val given = models.asked.last().path("messages").map { it.path("text").asText() }
        assertTrue(given.first().startsWith("long1 long2 long3\n") && given.first().length < long.length, "its own words, not all of them")
        assertEquals("One more thing", given.last())
        // One that says nothing itself is covered with no model asked.
        put(5, "")
        val covered = ask()
        assertFalse(covered.writing)
        assertEquals(5 to 0, covered.summary!!.let { it.messages to it.newer }, "said at once, as no event will")
        assertEquals("One more thing", covered.summary.sentences.single().cites.single().words)
        assertEquals(covered, read())
        assertEquals(1, models.asked.size)
    }

    @Test
    fun `what came since is asked for in the whole conversation's language, whatever what came is in`() {
        put(1, "La cabane est réservée pour le week-end et nous avons les clés. Je peux prendre la voiture, mais il me faut une place pour les sacs. ".repeat(300))
        for (n in 2..3) put(n)
        written()
        put(4, "The hut is booked for the weekend and you have the keys. Tess will drive, and she is to say if it is too small for all of the bags.")
        models.answer = { "Tess attend votre réponse pour les clés." }
        written()
        assertTrue(models.sent.last().first().text.endsWith("Write every \"text\" in French."))
    }

    @Test
    fun `one that is a single call is read again whole when more came`() {
        for (n in 1..3) put(n)
        written()
        put(4, "One more thing")
        assertEquals(4, written().messages)
        assertTrue(models.picks.isEmpty())
        assertEquals(4, models.asked.last().path("messages").size())
    }

    @Test
    fun `the whole is read again when a message is gone or an older one turned up, after ten updates, and when asked`() {
        put(1, long)
        for (n in 2..4) put(n)
        fun wholeRead() {
            assertTrue(models.picks.isNotEmpty(), "from the messages, not what was picked before")
            models.picks.clear()
        }
        written()
        wholeRead()
        store.deleteMessages(listOf(Ids.message(ada, "m2")))
        assertNull(read().summary, "a summary with words of a message no longer here isn't shown")
        written()
        wholeRead()
        put(9, at = 1_000)
        written()
        wholeRead()
        for (n in 10 until 10 + Summaries.UPDATES) {
            put(n, "More $n")
            written()
            assertTrue(models.picks.isEmpty())
        }
        put(30, "The last")
        written()
        wholeRead()
        written(again = true)
        wholeRead()
    }

    @Test
    fun `a busy model is tried again, and one that fails isn't asked again by itself until there is more`() {
        for (n in 1..3) put(n)
        var tries = 0
        models.answer = { if (++tries < 3) throw ModelsException.Busy("now") else "At last." }
        assertEquals("At last.", written().text)
        models.answer = { throw ModelsException.Failed("no") }
        put(4, "More")
        ask()
        await("given up") { !read().writing }
        assertEquals("At last.", read().summary!!.text)
        val asked = models.asked.size
        assertFalse(ask().writing)
        assertTrue(ask(again = true).writing)
        await("asked, as the person asked") { models.asked.size == asked + 1 && !read().writing }
        put(5, "And more")
        assertTrue(ask().writing)
    }

    @Test
    fun `a server gone meanwhile isn't waited for`() {
        for (n in 1..3) put(n)
        models.answer = { throw ModelsException.NoServer() }
        ask()
        await("let go") { !read().writing }
        assertEquals(1, models.asked.size)
        models.answer = { "Back." }
        assertEquals("Back.", written().text)
    }

    @Test
    fun `only the one asked for last waits its turn`() {
        for ((i, t) in listOf("a", "b", "c", "d").withIndex()) for (n in 1..3) put(i * 10 + n, words("$t${n}x", 150), t)
        val gate = CountDownLatch(1)
        models.answer = { gate.await(10, TimeUnit.SECONDS); "s" }
        ask("a")
        await("a begun") { models.asked.size == 1 }
        ask("b"); ask("c")
        assertTrue(ask("d").writing)
        assertEquals(listOf(true, false, false, true), listOf("a", "b", "c", "d").map { read(it).writing })
        gate.countDown()
        await("a and d written") { listOf("a", "d").all { read(it).summary != null } }
        assertEquals(2, models.asked.size)
        assertNull(read("b").summary)
        // Those passed over are said to be done with, for a window that shows one.
        await("all told of") { told.toSet() == setOf("a", "b", "c", "d").map { node(it).conversationOf }.toSet() }
    }

    @Test
    fun `asked for another while the model is busy, that one is written`() {
        for (t in listOf("a", "b")) for (n in 1..3) put((if (t == "a") 0 else 10) + n, words("$t${n}x", 150), t)
        models.answer = { a -> if (a.path("messages")[0].path("text").asText().startsWith("a")) throw ModelsException.Busy("now") else "s" }
        ask("a")
        await("a tried") { models.asked.isNotEmpty() }
        ask("b")
        await("b written") { read("b").summary != null }
        assertFalse(read("a").writing)
    }

    @Test
    fun `asked for after another found the model busy, it has all its own tries`() {
        for (t in listOf("a", "b")) for (n in 1..3) put((if (t == "a") 0 else 10) + n, words("$t${n}x", 150), t)
        var a = 0
        var b = 0
        models.answer = {
            if (it.path("messages")[0].path("text").asText().startsWith("a")) {
                if (++a == ModelWork.BUSY_TRIES - 1) ask("b")
                throw ModelsException.Busy("now")
            }
            if (++b < 4) throw ModelsException.Busy("now") else "s"
        }
        ask("a")
        await("b written") { read("b").summary != null }
        assertEquals(ModelWork.BUSY_TRIES - 1 to 4, a to b)
    }

    @Test
    fun `one that waited and is dropped is told of, so nothing says it is being written`() {
        for ((i, t) in listOf("a", "b").withIndex()) for (n in 1..3) put(i * 10 + n, words("$t${n}x", 150), t)
        ModelWork(models, capacity = 1).start().use { work ->
            val summaries = Summaries(store, files, models, work, preferences)
            fun ask(t: String) = models.beforeAnswering { summaries.ask(node(t), setOf(ada), emptySet()) }
            for (drop in listOf({ summaries.set(false); summaries.set(true) }, { work.submit("other") {}; Unit })) {
                val gate = CountDownLatch(1)
                val asked = models.asked.size
                models.answer = { gate.await(10, TimeUnit.SECONDS); "s" }
                ask("a")
                await("a begun") { models.asked.size == asked + 1 }
                assertTrue(ask("b").writing)
                told.clear()
                drop()
                gate.countDown()
                await("both told of") { told.containsAll(listOf("a", "b").map { node(it).conversationOf }) }
                assertFalse(summaries.read(node("b"), setOf(ada), emptySet()).writing)
            }
        }
    }

    @Test
    fun `a quote of a message in the conversation is left out, and nobody else is called you`() {
        put(1)
        put(2, "> ${words("quoted", 60)}\n\n${words("two", 150)}", from = "You <mallory@example.com>", answers = "1@x")
        put(3, "> ${words("other", 60)}\n\n${words("three", 150)}", answers = "elsewhere@x")
        written()
        val sent = models.asked.single().path("messages")
        assertEquals(listOf("Tess", "mallory@example.com", "Tess"), sent.map { it.path("from").asText() })
        assertEquals(listOf(words("two", 150), words("other", 60) + "\n" + words("three", 150)), sent.drop(1).map { it.path("text").asText() })
    }

    /** What Mail's AI is given of a conversation ([Summaries.ownMessages]): what a summary would be written from, however short. */
    @Test
    fun `a conversation's own messages for Mail's AI - each once, oldest first, as a summary would read them, none where none would be`() {
        put(2, "Thursday works.", from = "Ada <ada@example.org>", acct = ada)
        put(1, "The plumber can come.", acct = ada)
        put(1, "The plumber can come.", acct = bob)
        put(3, "a draft", labels = listOf("DRAFT"))
        put(4, "Shall we have a picnic?", thread = "one")
        for (n in 5..6) put(n, thread = "quiet", labels = listOf("INBOX", "CATEGORY_PROMOTIONS"))
        put(7, thread = "trash", labels = listOf("TRASH"))
        val mine = setOf("ada@example.org")
        val own = summaries.ownMessages(node(), setOf(ada, bob), mine)
        assertEquals(listOf("1@x" to "Tess", "2@x" to "you"), own.map { it.key to it.from })
        assertEquals(listOf("The plumber can come.", "Thursday works."), own.map { it.text })
        assertEquals(listOf("Shall we have a picnic?"), summaries.ownMessages(node("one"), setOf(ada), mine).map { it.text }, "one message is enough")
        for (t in listOf("quiet", "trash")) assertEquals(emptyList(), summaries.ownMessages(node(t), setOf(ada), mine), t)
        summaries.set(false)
        assertEquals(emptyList(), summaries.ownMessages(node(), setOf(ada, bob), mine), "summaries off")
    }

    @Test
    fun `turned off, or signed out of, while it is written - it isn't kept`() {
        for (n in 1..3) put(n)
        for (stop in listOf({ summaries.set(false); summaries.set(true) }, { store.removeAccount(ada); Unit })) {
            val conversation = node().conversationOf
            val gate = CountDownLatch(1)
            models.answer = { gate.await(10, TimeUnit.SECONDS); "s" }
            val asked = models.asked.size
            ask()
            await("begun") { models.asked.size == asked + 1 }
            told.clear()
            stop()
            gate.countDown()
            await("over") { told.isNotEmpty() }
            assertNull(store.summary(conversation))
        }
    }

    @Test
    fun `a conversation in two accounts is read once, and signing out of either takes its summary`() {
        for (n in 1..3) put(n)
        put(1, acct = bob)
        put(4, "Only Bob has this", acct = bob, thread = "t", messageId = "4@x")
        // One conversation, by the first message, which both hold.
        assertEquals(node().conversationOf, node(acct = bob).conversationOf)
        assertEquals(4, written().messages)
        assertEquals(4, models.asked.single().path("messages").size())
        assertNull(read(shown = setOf(ada)).summary, "shown without Bob's, it isn't of what is shown")
        val conversation = node().conversationOf
        assertEquals(setOf(ada, bob), store.summary(conversation)!!.accounts.toSet())
        store.removeAccount(bob)
        assertNull(store.summary(conversation))
    }

    @Test
    fun `of a message in two accounts, the copy whose body is here is read, whichever the reader shows`() {
        for (n in 1..3) {
            put(n, body = false)
            put(n, words("bob${n}x", 150), acct = bob)
        }
        // One account's server refused its copy for good.
        store.markBodyless(listOf(Ids.message(ada, "m2")))
        assertTrue(ask(acct = bob).writing)
        await("written") { read(acct = bob).summary != null }
        assertEquals((1..3).map { words("bob${it}x", 150) }, models.asked.single().path("messages").map { it.path("text").asText() })
    }

    @Test
    fun `in one account's own mailbox, the summary is of that account's messages, kept beside the whole's`() {
        for (n in 1..3) put(n)
        put(1, acct = bob)
        put(4, "Only Bob has this", acct = bob)
        val conversation = node().conversationOf
        assertEquals(4, written().messages)
        val adas = ask(only = ada)
        assertEquals("$ada|$conversation", adas.id)
        assertTrue(adas.writing && adas.summary == null)
        await("written") { !summaries.read(node(), setOf(ada, bob), emptySet(), ada).writing }
        assertEquals(3, summaries.read(node(), setOf(ada, bob), emptySet(), ada).summary!!.messages)
        assertEquals(4, read().summary!!.messages)
        assertEquals(0, store.sweepSummaries())
        // Where no other account has any of it, it is the same one.
        for (n in 11..13) put(n, words("own${n}x", 150), "own")
        assertEquals(node("own").conversationOf, ask("own", only = ada).id)
    }

    @Test
    fun `a server that stayed busy doesn't count against the conversation, and one that timed out does`() {
        for (n in 1..3) put(n)
        for (timedOut in listOf(false, true)) {
            models.answer = { throw ModelsException.Busy("now", timedOut) }
            assertTrue(ask().writing)
            await("given up") { !read().writing }
        }
        assertFalse(ask().writing)
    }

    @Test
    fun `turned off, or signed out of, while the server is busy - the model isn't asked again`() {
        ModelWork(models, retryMillis = 300, maxRetryMillis = 300).start().use { work ->
            val summaries = Summaries(store, files, models, work, preferences)
            models.answer = { throw ModelsException.Busy("now") }
            for (stop in listOf({ summaries.set(false); summaries.set(true) }, { store.removeAccount(ada); Unit })) {
                for (n in 1..3) put(n)
                val asked = models.asked.size
                told.clear()
                assertTrue(models.beforeAnswering { summaries.ask(node(), setOf(ada), emptySet()) }.writing)
                await("tried") { models.asked.size == asked + 1 }
                stop()
                await("let go") { told.isNotEmpty() }
                assertEquals(asked + 1, models.asked.size)
            }
        }
    }

    @Test
    fun `too short, or failed at, it is looked at again once its messages say something else`() {
        put(1); put(2)
        put(3, body = false)
        store.markBodyless(listOf(Ids.message(ada, "m3")))
        put(4, "Yes")
        assertFalse(ask().writing, "300 words, with one that can't be had")
        // It could be had after all.
        put(3)
        models.answer = { throw ModelsException.Failed("no") }
        ask()
        await("failed") { models.asked.size == 1 && !read().writing }
        assertFalse(ask().writing)
        put(4, "No, sorry")
        models.answer = { "Now." }
        ask()
        await("written") { read().summary != null }
        assertEquals(2, models.asked.size)
    }

    @Test
    fun `one that failed, was written when the person asked, and is as it was then again isn't left without`() {
        for (n in 1..3) put(n)
        models.answer = { throw ModelsException.Failed("no") }
        ask()
        await("failed") { models.asked.size == 1 && !read().writing }
        models.answer = { "s" }
        written(again = true)
        put(4, "More")
        written()
        store.deleteMessages(listOf(Ids.message(ada, "m4")))
        assertNull(read().summary)
        written()
    }

    @Test
    fun `looked at, it says whether one is due, and has none written`() {
        put(1); put(2)
        assertFalse(read().due, "short")
        put(3)
        assertTrue(read().due)
        assertFalse(read().writing)
        assertEquals(0, models.asked.size)
        assertFalse(ask().due, "asked for")
        await("written") { read().summary != null && !read().writing }
        assertFalse(read().due, "up to date")
        put(4, "One more thing")
        assertTrue(read().due, "newer mail")
        models.state = ModelsStatus.NOT_RUNNING
        assertFalse(read().due, "no server")
    }

    @Test
    fun `mail with only HTML is read by its paragraphs, less what was quoted`() {
        put(1, words("one", 200))
        put(2, "flat words", html = "<p>${words("two", 200)}</p><p>${words("one", 200)}</p>")
        put(3, words("three", 50))
        written()
        assertEquals(words("two", 200), models.asked.single().path("messages")[1].path("text").asText())
    }

    @Test
    fun `summaries of threads gone, or in a conversation of another id since, are swept`() {
        for (n in 1..3) put(n)
        written()
        val kept = store.summary(node().conversationOf)!!
        store.saveSummary(kept.copy(id = "another", conversation = "another"))
        store.saveSummary(kept.copy(id = Ids.thread(ada, "gone"), conversation = Ids.thread(ada, "gone"), threadId = Ids.thread(ada, "gone")))
        assertEquals(2, store.sweepSummaries())
        assertEquals(kept, store.summary(kept.id))
        assertEquals(0, store.sweepSummaries())
        assertNull(store.summary("another"))
        // Of Ada's part of a conversation that Bob has none of any more, and of a message no longer here.
        store.saveSummary(kept.copy(id = "$ada|${kept.id}"))
        assertEquals(1, store.sweepSummaries())
        store.deleteMessages(listOf(Ids.message(ada, "m2")))
        assertEquals(1, store.sweepSummaries())
        assertNull(store.summary(kept.id))
        assertFalse(store.saveSummary(SummaryNode("x", "x", "gmail:nobody@example.org", "x", emptyList(), emptyList(), 0, "", model = "", writtenAt = 0)))
    }

    @Test
    fun `who each message went to, the reader as 'you', and the reader's names less one someone else has here (#783)`() {
        val named = Summaries(store, files, models, work, preferences, { logs += it }, { now }, readers = { _, mine -> Reader.of(mine, listOf("Alex Blake")) })
        put(1, to = "Ada <ada@example.org>")
        put(2, from = "Alex Morgan <alexm@example.com>", to = "Tess <tess@example.com>", cc = "ada@example.org, Sam <sam@example.com>")
        put(3, from = "ada@example.org", to = "Tess <tess@example.com>, Alex Morgan <alexm@example.com>")
        assertTrue(models.beforeAnswering { named.ask(node(), setOf(ada, bob), setOf("ada@example.org")) }.writing)
        await("written") { !named.read(node(), setOf(ada, bob), setOf("ada@example.org")).writing }
        assertEquals(listOf("you", "Tess, cc: you, Sam", "Tess, Alex Morgan"), models.asked.single().path("messages").map { it.path("to").asText() })
        val told = models.sent.single().first().text
        assertTrue(Summariser.TO in told)
        assertTrue(Summariser.named(listOf("Alex Blake")) in told, "\"Alex\" is someone else here: $told")
    }

    @Test
    fun `a To whose names aren't one for each address gives none of them`() {
        val m = MessageNode(id = "m", account = ada, providerId = "p", threadId = "t", toEmails = listOf("ada@example.org", "tess@example.com", "sam@example.com"), toNames = listOf("Tess", "Sam"))
        assertEquals("you, tess@example.com, sam@example.com", Summaries.to(m, setOf("ada@example.org")))
    }
}
