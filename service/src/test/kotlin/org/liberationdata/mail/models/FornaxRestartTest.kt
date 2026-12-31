package org.liberationdata.mail.models

import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * FornaxRestart's steps (#752), each as GET /api/models/restart says it, with models that say what a test wants and a
 * data directory of the test's own with no server in it: the stop finds none and is Gone, and nothing real is stopped.
 */
class FornaxRestartTest {
    private val dir = Files.createTempDirectory("fornax-restart")
    private val discovery = ServerDiscovery(dataDir = dir, mayStart = false)
    private var time = 0L

    /** What a look (Start.NEVER) and Mail's start (Start.ALLOWED) give; [started] throws for a start that fails so. */
    @Volatile private var looked = status(ModelsStatus.NOT_RUNNING, "0.4.10", restart = true)
    @Volatile private var started: () -> ModelsStatus = { status(ModelsStatus.RUNNING, "0.4.12") }
    private val starts = mutableListOf<Long>()

    private val models = object : Models {
        override fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String, priority: Priority, maxTokens: Int?): Done<JsonNode> = error("not here")
        override fun embed(texts: List<String>, priority: Priority): Done<List<FloatArray>> = error("not here")
        override fun status(check: Boolean, start: Start): ModelsStatus =
            if (start == Start.ALLOWED) started().also { synchronized(starts) { starts += time } } else looked
    }

    private fun status(state: String, version: String?, restart: Boolean = false) =
        ModelsStatus(state, version, emptyList(), checked = 0, installed = "0.4.12", restart = restart)

    private val restart = FornaxRestart(models, discovery, stopWithin = Duration.ofSeconds(5), holds = Duration.ofMinutes(2), clock = { time })

    @AfterTest
    fun clean() {
        dir.toFile().deleteRecursively()
    }

    private fun ended(): RestartView {
        val until = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (restart.now().state in setOf(RestartView.STOPPING, RestartView.STARTING) && System.nanoTime() < until) Thread.sleep(20)
        return restart.now()
    }

    @Test
    fun `a start that fails after the stop says the start failed, not the stop`() {
        started = { throw IllegalStateException("no launcher") }
        assertTrue(restart.start())
        assertEquals(RestartView(RestartView.FAILED, "0.4.10", "0.4.12", failed = RestartView.START), ended())
    }

    @Test
    fun `none started is a failed start, said for a while, and Try again starts it`() {
        started = { status(ModelsStatus.NOT_RUNNING, null) }
        assertTrue(restart.start())
        val failed = RestartView(RestartView.FAILED, "0.4.10", "0.4.12", failed = RestartView.START)
        assertEquals(failed, ended())
        // A look says how it ended, for a while; asked afresh, what is offered now (none runs: none is offered).
        looked = status(ModelsStatus.NOT_RUNNING, null)
        assertEquals(failed, restart.look())
        assertEquals(RestartView(RestartView.NONE, null, "0.4.12"), restart.look(offer = true))
        time += Duration.ofMinutes(3).toMillis()
        assertEquals(RestartView.NONE, restart.look().state)
        // Try again: none runs, the one installed is known, so it is started.
        started = { status(ModelsStatus.RUNNING, "0.4.12") }
        assertTrue(restart.start())
        assertEquals(RestartView(RestartView.RESTARTED, null, "0.4.12"), ended())
        assertEquals(2, starts.size)
    }

    @Test
    fun `started again but still older is said as that, with the version now running`() {
        started = { status(ModelsStatus.RUNNING, "0.4.11", restart = true) }
        assertTrue(restart.start())
        assertEquals(RestartView(RestartView.FAILED, "0.4.11", "0.4.12", failed = RestartView.OLD_AGAIN), ended())
    }

    @Test
    fun `while it starts, a look says so and asks nothing, and a second yes joins it`() {
        val asked = CountDownLatch(1)
        val go = CountDownLatch(1)
        started = { asked.countDown(); go.await(10, TimeUnit.SECONDS); status(ModelsStatus.RUNNING, "0.4.12") }
        assertTrue(restart.start())
        assertTrue(asked.await(10, TimeUnit.SECONDS))
        looked = status(ModelsStatus.NOT_RUNNING, null)
        assertEquals(RestartView(RestartView.STARTING, "0.4.10", "0.4.12"), restart.look(offer = true))
        assertTrue(restart.start())
        go.countDown()
        assertEquals(RestartView(RestartView.RESTARTED, "0.4.10", "0.4.12"), ended())
        assertEquals(1, starts.size)
    }

    @Test
    fun `none offered is refused, and nothing is stopped or started`() {
        looked = status(ModelsStatus.RUNNING, "0.4.12")
        assertFalse(restart.start())
        assertEquals(RestartView(RestartView.NONE, "0.4.12", "0.4.12"), restart.look())
        assertEquals(emptyList(), starts)
    }
}
