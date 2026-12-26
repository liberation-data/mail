package org.liberationdata.mail.models

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The background queue, over made-up models. */
class ModelWorkTest {
    /** Records each call's priority; [embedding] decides what an embed does. */
    private class FakeModels(var embedding: (List<String>) -> Unit = {}) : Models {
        val priorities = ConcurrentLinkedQueue<Priority>()
        override fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String, priority: Priority, maxTokens: Int?): Done<JsonNode> {
            priorities += priority
            return Done(JsonNodeFactory.instance.objectNode(), ModelName("qwen3-4b", null))
        }
        override fun embed(texts: List<String>, priority: Priority): Done<List<FloatArray>> {
            priorities += priority
            embedding(texts)
            return Done(texts.map { floatArrayOf(1f) }, ModelName("qwen3-embedding-0.6b", null))
        }
        override fun status(check: Boolean, start: Boolean) = ModelsStatus(ModelsStatus.RUNNING, "0.4.5", emptyList(), 0)
    }

    private fun await(what: String, test: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!test()) {
            assertTrue(System.currentTimeMillis() < until, what)
            Thread.sleep(10)
        }
    }

    @Test
    fun `jobs run one at a time, in order, at background priority`() {
        val models = FakeModels()
        val done = ConcurrentLinkedQueue<String>()
        ModelWork(models).start().use { work ->
            for (i in 1..5) work.submit("job $i") { m ->
                m.embed(listOf("x"), Priority.INTERACTIVE)
                m.chat(Role.SUMMARY, listOf(Message.user("x")), JsonNodeFactory.instance.objectNode())
                done += "job $i"
            }
            await("all done") { done.size == 5 }
        }
        assertEquals((1..5).map { "job $it" }, done.toList())
        assertTrue(models.priorities.all { it == Priority.BACKGROUND }, "interactive asked inside the queue is lowered")
    }

    @Test
    fun `submit never blocks while a job runs, and the worker is low priority`() {
        val release = CountDownLatch(1)
        val models = FakeModels(embedding = { release.await(10, TimeUnit.SECONDS) })
        ModelWork(models, capacity = 3).start().use { work ->
            work.submit("slow") { it.embed(listOf("x")) }
            await("slow started") { models.priorities.isNotEmpty() }
            val started = System.nanoTime()
            assertTrue(work.submit("a") {})
            assertTrue(work.submit("b") {})
            assertTrue(work.submit("c") {})
            assertFalse(work.submit("d") {}, "full: dropped, not waited for")
            assertTrue((System.nanoTime() - started) / 1_000_000 < 200)
            assertEquals(3, work.waiting)
            val worker = Thread.getAllStackTraces().keys.single { it.name == "model-work" }
            assertEquals(Thread.MIN_PRIORITY, worker.priority)
            assertTrue(worker.isDaemon)
            release.countDown()
            await("drained") { work.waiting == 0 }
        }
    }

    @Test
    fun `with no server a job waits and is tried again once the server is found`() {
        val tries = AtomicInteger()
        val logs = ConcurrentLinkedQueue<String>()
        val models = FakeModels(embedding = { if (tries.incrementAndGet() < 3) throw ModelsException.NoServer() })
        val done = CountDownLatch(1)
        ModelWork(models, log = { logs += it }, retryMillis = 60_000).start().use { work ->
            work.submit("index") { it.embed(listOf("x")); done.countDown() }
            await("first try") { tries.get() == 1 }
            Thread.sleep(100)
            assertEquals(1, tries.get(), "waits rather than trying again at once")
            work.wake()
            await("second try") { tries.get() == 2 }
            work.wake()
            assertTrue(done.await(5, TimeUnit.SECONDS))
        }
        assertTrue(logs.isEmpty(), "waiting for a server is not a failure: $logs")
    }

    @Test
    fun `busy is tried again after a while, and any other failure drops the job, said in the log`() {
        val tries = AtomicInteger()
        val logs = ConcurrentLinkedQueue<String>()
        val models = FakeModels(embedding = { if (tries.incrementAndGet() == 1) throw ModelsException.Busy("memory") })
        val ran = ConcurrentLinkedQueue<String>()
        ModelWork(models, log = { logs += it }, retryMillis = 50).start().use { work ->
            work.submit("busy once") { it.embed(listOf("x")); ran += "busy once" }
            work.submit("broken", dropped = { ran += "broken given up" }) { throw ModelsException.NotAvailable("qwen3-vl-4b") }
            work.submit("a slip of Mail's own", dropped = { error("no matter") }) { error("words of a message") }
            work.submit("after") { ran += "after" }
            await("all through") { ran.size == 3 }
        }
        assertEquals(listOf("busy once", "broken given up", "after"), ran.toList())
        assertEquals(2, logs.size)
        assertTrue(logs.first().contains("broken") && logs.first().contains("qwen3-vl-4b"), logs.first())
        // Another kind of failure is named by its class alone: its message may hold words of the mail.
        assertEquals("Model work: a slip of Mail's own failed: IllegalStateException", logs.last())
    }

    @Test
    fun `busy waits 30 s, then twice as long each time, up to 10 min`() {
        assertEquals(listOf(30_000L, 60_000, 120_000, 240_000, 480_000, 600_000, 600_000, 600_000, 600_000),
            (1..9).map { ModelWork.backoff(30_000, 600_000, it) })
        assertEquals(600_000L, ModelWork.backoff(30_000, 600_000, 200))
    }

    @Test
    fun `a job the server is always busy for is dropped after 10 tries, said by its name and role only`() {
        val tries = AtomicInteger()
        val logs = ConcurrentLinkedQueue<String>()
        val models = FakeModels(embedding = { tries.incrementAndGet(); throw ModelsException.Busy("there isn’t enough memory free for qwen3-embedding-0.6b now.") })
        val ran = ConcurrentLinkedQueue<String>()
        ModelWork(models, log = { logs += it }, retryMillis = 1, maxRetryMillis = 4).start().use { work ->
            work.submit("index", Role.EMBED) { it.embed(listOf("private words")) }
            work.submit("after") { ran += "after" }
            await("after ran") { ran.isNotEmpty() }
        }
        assertEquals(ModelWork.BUSY_TRIES, tries.get())
        assertEquals(listOf("Model work: index (embed) dropped: Fornax4j was busy 10 times"), logs.toList())
    }

    @Test
    fun `a job whose call times out twice is dropped`() {
        val tries = AtomicInteger()
        val logs = ConcurrentLinkedQueue<String>()
        val models = FakeModels(embedding = { tries.incrementAndGet(); throw ModelsException.Busy("qwen3-embedding-0.6b took too long.", timedOut = true) })
        val ran = ConcurrentLinkedQueue<String>()
        ModelWork(models, log = { logs += it }, retryMillis = 1, maxRetryMillis = 4).start().use { work ->
            work.submit("index", Role.EMBED) { it.embed(listOf("x")) }
            work.submit("after") { ran += "after" }
            await("after ran") { ran.isNotEmpty() }
        }
        assertEquals(2, tries.get())
        assertEquals(listOf("Model work: index (embed) dropped: timed out 2 times"), logs.toList())
    }

    @Test
    fun `waiting for a server counts no tries, however long`() {
        val tries = AtomicInteger()
        val logs = ConcurrentLinkedQueue<String>()
        // 25 looks with no server, then busy 9 times: still not dropped.
        val models = FakeModels(embedding = {
            val n = tries.incrementAndGet()
            if (n <= 25) throw ModelsException.NoServer()
            if (n <= 34) throw ModelsException.Busy("memory")
        })
        val done = CountDownLatch(1)
        ModelWork(models, log = { logs += it }, retryMillis = 1, maxRetryMillis = 2).start().use { work ->
            work.submit("index", Role.EMBED) { it.embed(listOf("x")); done.countDown() }
            assertTrue(done.await(5, TimeUnit.SECONDS))
        }
        assertEquals(35, tries.get())
        assertTrue(logs.isEmpty(), logs.toString())
    }

    @Test
    fun `finding the server doesn't cut a busy wait short`() {
        val tries = AtomicInteger()
        val models = FakeModels(embedding = { tries.incrementAndGet(); throw ModelsException.Busy("memory") })
        ModelWork(models, retryMillis = 60_000).start().use { work ->
            work.submit("index") { it.embed(listOf("x")) }
            await("first try") { tries.get() == 1 }
            work.wake()
            Thread.sleep(200)
            assertEquals(1, tries.get())
        }
    }

    @Test
    fun `close stops the worker at once, cancelling the call under way`() {
        val interrupted = CountDownLatch(1)
        val models = FakeModels(embedding = {
            try {
                Thread.sleep(60_000)
            } catch (e: InterruptedException) {
                interrupted.countDown()
                throw e
            }
        })
        val work = ModelWork(models).start()
        work.submit("long") { it.embed(listOf("x")) }
        work.submit("never") { error("ran after close") }
        await("long started") { models.priorities.isNotEmpty() }
        val started = System.nanoTime()
        work.close()
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        assertTrue(interrupted.await(1, TimeUnit.SECONDS))
        assertTrue(work.stopped)
        assertEquals(0, work.waiting)
        assertFalse(work.submit("late") {})
    }

    @Test
    fun `close while waiting for a server stops at once too`() {
        val models = FakeModels(embedding = { throw ModelsException.NoServer() })
        val work = ModelWork(models, retryMillis = 60_000).start()
        work.submit("index") { it.embed(listOf("x")) }
        await("tried") { models.priorities.isNotEmpty() }
        val started = System.nanoTime()
        work.close()
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        assertTrue(work.stopped)
    }
}
