package org.liberationdata.mail.ai

import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.api.FirstPages
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [Ai]'s states, and that it loads only once the window's first pages are out, with nothing waiting for it. No platform is loaded here: a stand-in [Ai]'s `load`. */
class AiTest {
    private val logs = ConcurrentLinkedQueue<String>()

    /** A load that waits for [go], then fails with [fail]. */
    private class Loader(val fail: Exception) {
        val called = CountDownLatch(1)
        val go = CountDownLatch(1)
        fun load(): AiPlatform {
            called.countDown()
            go.await()
            throw fail
        }
    }

    @Test
    fun `not started, then loading, then failed with a plain reason logged once, with no words of what failed`() {
        val loader = Loader(IllegalStateException("Subject: the plumber's quote from ada@example.org"))
        val ai = Ai(FakeModels(), log = { logs += it }, load = { loader.load() }, accounts = { emptyList() })
        assertIs<Ai.State.NotStarted>(ai.state)
        assertEquals("Mail’s AI starts once the mail is on screen.", ai.reason)
        assertFalse(ai.ready)
        val pages = CountDownLatch(1)
        ai.start { pages.await() }
        Thread.sleep(200)
        assertIs<Ai.State.NotStarted>(ai.state, "it waits for the first pages")
        pages.countDown()
        assertTrue(loader.called.await(10, TimeUnit.SECONDS))
        assertIs<Ai.State.Loading>(ai.state)
        assertEquals("Mail’s AI is still starting.", ai.reason)
        val started = System.nanoTime()
        assertFailsWith<Ai.NotReady> { ai.propositions(listOf()) }
        assertTrue(System.nanoTime() - started < 1_000_000_000, "refused at once, not waited for")
        loader.go.countDown()
        val e = assertFailsWith<ExecutionException> { ai.loaded.get(10, TimeUnit.SECONDS) }
        assertIs<Ai.NotReady>(e.cause)
        val failed = assertIs<Ai.State.Failed>(ai.state)
        assertEquals("Mail’s AI couldn’t start (IllegalStateException). Mail works as before without it.", failed.reason)
        assertEquals(failed.reason, ai.reason)
        assertEquals(listOf(failed.reason), logs.toList(), "logged once")
        assertTrue(logs.none { "plumber" in it || "@" in it }, "nothing of the mail in the log")
        assertFailsWith<Ai.NotReady> { ai.propositions(listOf()) }.also { assertEquals(failed.reason, it.message) }
        assertFailsWith<IllegalStateException> { ai.start {} }
    }

    @Test
    fun `ready once loaded, and the future says so`() {
        val models = FakeModels()
        val ai = Ai(models, log = { logs += it }, accounts = { emptyList() }).start {}
        try {
            assertEquals(Unit, ai.loaded.get(60, TimeUnit.SECONDS))
            assertTrue(ai.ready)
            assertNull(ai.reason)
            assertIs<Ai.State.Ready>(ai.state)
            assertTrue(logs.single().startsWith("Mail’s AI is ready ("), logs.toString())
        } finally {
            ai.close()
        }
    }

    @Test
    fun `closed while it waits, never loaded`() {
        val loaded = AtomicBoolean()
        val pages = CountDownLatch(1)
        val before = Thread.getAllStackTraces().keys
        val ai = Ai(FakeModels(), log = { logs += it }, load = { loaded.set(true); error("not here") }, accounts = { emptyList() }).start { pages.await() }
        ai.close()
        pages.countDown()
        // Its thread ended: it looked, and loaded nothing.
        startedSince(before).filter { it.name == "ai" }.forEach { it.join(60_000) }
        assertFalse(loaded.get())
        assertEquals(emptyList(), logs.toList())
    }

    /** Threads now running that weren't in [before]. */
    private fun startedSince(before: Set<Thread>): List<Thread> = Thread.getAllStackTraces().keys.filter { it.isAlive && it !in before }

    @Test
    fun `closed while it loads, the platform is closed as it is loaded, the passages never opened, and none of its threads stay`() {
        val before = Thread.getAllStackTraces().keys
        val made = java.util.concurrent.atomic.AtomicReference<Ai>()
        val opened = AtomicBoolean()
        val ai = Ai(FakeModels(), log = { logs += it }, load = { models ->
            AiPlatform.load(models).also { made.get().close() }
        }, openPassages = { opened.set(true); null }, accounts = { emptyList() })
        made.set(ai)
        ai.start {}
        startedSince(before).filter { it.name == "ai" }.forEach { it.join(60_000) }
        assertFalse(opened.get())
        assertFalse(ai.ready)
        assertFalse(ai.loaded.isDone)
        assertEquals(emptyList(), logs.toList())
        // Spring's and Embabel's threads, if it made any, gone with its context.
        val deadline = System.nanoTime() + 5_000_000_000
        while (startedSince(before).isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(50)
        assertEquals(emptyList(), startedSince(before).map { it.name })
    }

    @Test
    fun `it loads only after the window's first page has been served, and pages are answered while it loads`() {
        val dir = Files.createTempDirectory("ai-first-pages")
        val store = MailStore(dir.resolve("mail.db"))
        val acct = Ids.account("me@example.com")
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m1", "t1", listOf("INBOX"), "hi", 1000, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "subject" to "Hi")))))
        val pages = FirstPages(fallbackMillis = 60_000)
        val port = ServerSocket(0).use { it.localPort }
        val server = ApiServer(store, null, port, firstPages = pages).also { it.start() }
        // Loading takes as long as the test likes: until [go].
        val loadingAfterPage = AtomicBoolean()
        val called = CountDownLatch(1)
        val go = CountDownLatch(1)
        val ai = Ai(FakeModels(), load = {
            loadingAfterPage.set(pages.isOpen)
            called.countDown()
            go.await()
            error("stand-in")
        }, accounts = { emptyList() }).start { pages.await() }
        try {
            val http = HttpClient.newHttpClient()
            fun get(path: String) = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, get("/api/ready").statusCode())
            Thread.sleep(300)
            assertEquals(1L, called.count, "not loading while Mail answers but no page is out")
            assertIs<Ai.State.NotStarted>(ai.state)
            val page = get("/api/threads?place=inbox&limit=100")
            assertEquals(200, page.statusCode())
            assertTrue("Hi" in page.body())
            assertTrue(called.await(10, TimeUnit.SECONDS), "loading once the first page is out")
            assertTrue(loadingAfterPage.get(), "the page was out before it began")
            assertIs<Ai.State.Loading>(ai.state)
            // Loading holds nothing of Mail's: another page comes at once.
            val started = System.nanoTime()
            assertEquals(200, get("/api/threads?place=inbox&limit=100").statusCode())
            assertTrue(System.nanoTime() - started < 5_000_000_000)
        } finally {
            go.countDown()
            ai.close()
            server.stop()
            store.close()
        }
    }
}
