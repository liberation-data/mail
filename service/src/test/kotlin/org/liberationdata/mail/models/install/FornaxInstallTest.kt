package org.liberationdata.mail.models.install

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.fasterxml.jackson.databind.JsonNode
import org.liberationdata.mail.models.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An installer that installs nothing: the test says how each step goes. */
internal class StandInInstaller : Installer {
    val offers = AtomicInteger()
    val installs = AtomicInteger()
    val cancelled = AtomicInteger()
    @Volatile var offer: () -> Offer = { Offer("0.5.0", 120, 300, "/home/ada/.local/share/fornax") }
    @Volatile var ends = CompletableFuture<Unit>()
    @Volatile lateinit var phase: (Phase) -> Unit
    @Volatile lateinit var bytes: (Long, Long) -> Unit

    override fun offer(): Offer = offer.invoke().also { offers.incrementAndGet() }
    override fun install(offer: Offer, phase: (Phase) -> Unit, bytes: (done: Long, total: Long) -> Unit): Installing {
        installs.incrementAndGet()
        this.phase = phase
        this.bytes = bytes
        val mine = ends
        return object : Installing {
            override fun cancel() {
                cancelled.incrementAndGet()
                mine.completeExceptionally(InstallException(Refusal.FAILED, "cancelled"))
            }
            override fun await() = try {
                mine.get()
            } catch (e: ExecutionException) {
                throw e.cause!!
            }
        }
    }
}

/** The offer to install Fornax4j, and the one install. No network, and nothing installed. */
class FornaxInstallTest {
    private val installer = StandInInstaller()
    @Volatile private var running = false
    @Volatile private var now = 1_000_000L
    private val joined = CountDownLatch(1)
    @Volatile private var withModel: Boolean? = null
    private val log = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val install = FornaxInstall(installer, running = { running }, installed = { model -> withModel = model; joined.countDown() }, clock = { now }, log = { log += it })

    private fun until(state: String): InstallView {
        val end = System.nanoTime() + 10_000_000_000
        while (install.now().state != state && System.nanoTime() < end) Thread.sleep(2)
        return install.now().also { assertEquals(state, it.state) }
    }

    @Test
    fun `nothing is offered, or asked for, with a server running or no installer`() {
        assertEquals("none", FornaxInstall(null, running = { false }).look().state)
        assertFalse(FornaxInstall(null, running = { false }).start("0.5.0"))
        running = true
        assertEquals("none", install.look().state)
        assertEquals(0, installer.offers.get())
        assertFalse(install.start("0.5.0"), "never offered")
    }

    @Test
    fun `an offer is asked for once, and again when it is old`() {
        assertEquals("none", install.now().state)
        repeat(3) { assertEquals(InstallView("offered", Offer("0.5.0", 120, 300, "/home/ada/.local/share/fornax")), install.look()) }
        assertEquals(1, installer.offers.get())
        now += 3_600_000
        install.look()
        assertEquals(2, installer.offers.get())
        assertEquals(0, installer.installs.get(), "looking downloads nothing")
    }

    @Test
    fun `one that can't be offered says why, and is asked for again a little later`() {
        installer.offer = { throw InstallException(Refusal.NETWORK, "no answer from https://example.org/manifest.json") }
        assertEquals(InstallView("refused", refusal = "network"), install.look())
        installer.offer = { Offer("0.5.0", 1, 2, "/f") }
        assertEquals("refused", install.look().state)
        now += 5_000
        assertEquals("offered", install.look().state)
        assertEquals(listOf("Fornax4j's offer failed: network"), log.toList())
    }

    @Test
    fun `an install says how far it is, and then joins the server`() {
        install.look()
        assertFalse(install.start("0.4.0"), "not what was offered")
        assertTrue(install.start("0.5.0"))
        assertEquals("downloading" to 120L, install.now().let { it.phase to it.total })
        installer.bytes(60, 130)
        assertEquals(60L to 130L, install.now().let { it.done to it.total })
        installer.phase(Phase.VERIFYING)
        assertEquals("verifying", install.look().phase)
        assertTrue(install.start("0.5.0"), "the one under way")
        assertEquals(1, installer.installs.get())
        assertEquals(1L, joined.count)
        installer.ends.complete(Unit)
        until("installed")
        assertTrue(joined.await(10, TimeUnit.SECONDS))
        assertEquals(false, withModel)
        running = true
        assertEquals("installed" to "0.5.0", install.look().let { it.state to it.offer?.version })
        assertFalse(install.start("0.5.0"))
    }

    @Test
    fun `installed, Fornax4j is started, and downloads the model only when that was asked for and it isn't here`() {
        install.look()
        install.start("0.5.0", model = true)
        installer.ends.complete(Unit)
        assertTrue(joined.await(10, TimeUnit.SECONDS))
        assertEquals(true, withModel)

        fun after(model: Boolean, state: String = ModelsStatus.RUNNING, available: Boolean? = false, runsAt: Int = 0): List<String> {
            val did = mutableListOf<String>()
            joinInstalled(object : Models {
                override fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String, priority: Priority, maxTokens: Int?): Done<JsonNode> = error("not here")
                override fun embed(texts: List<String>, priority: Priority): Done<List<FloatArray>> = error("not here")
                override fun status(check: Boolean, start: Start): ModelsStatus {
                    did += "$start"
                    val runs = did.size > runsAt
                    return ModelsStatus(if (runs) state else ModelsStatus.NOT_RUNNING, null, listOf(RoleStatus("summary", "qwen3-4b", null, available.takeIf { runs }, false)), 0)
                }
                override fun download(role: Role, cancel: Boolean): ModelsStatus { did += "$role"; return ModelsStatus(state, null, emptyList(), 0) }
            }, model, within = java.time.Duration.ofMillis(if (runsAt > 0) 10_000 else 0), everyMs = 1)
            return did
        }
        assertEquals(listOf("ALLOWED", "SUMMARY"), after(model = true))
        assertEquals(listOf("ALLOWED"), after(model = false))
        assertEquals(listOf("ALLOWED"), after(model = true, available = true))
        assertEquals(listOf("ALLOWED"), after(model = true, state = ModelsStatus.NOT_RUNNING, available = null))
        assertEquals(listOf("ALLOWED"), after(model = true, state = ModelsStatus.NEEDS_UPDATE, available = null))
        assertEquals(listOf("ALLOWED", "NEVER", "NEVER", "SUMMARY"), after(model = true, runsAt = 2), "slow to start: waited for, and started once")
    }

    @Test
    fun `one that fails keeps the offer, to try again`() {
        install.look()
        install.start("0.5.0")
        installer.ends.completeExceptionally(InstallException(Refusal.NOT_GENUINE, "bad signature"))
        assertEquals("not-genuine", until("refused").refusal)
        now += 60_000
        assertEquals("not-genuine", install.look().refusal, "said until it is tried again")
        installer.ends = CompletableFuture()
        assertTrue(install.start("0.5.0"))
        assertEquals(null, install.now().refusal)
        assertEquals(1L, joined.count)
    }

    @Test
    fun `cancelled, the offer stands again, and what the old one still says is let go`() {
        install.look()
        install.start("0.5.0")
        val old = installer.bytes
        install.cancel()
        assertEquals(1, installer.cancelled.get())
        assertEquals("offered", install.now().state)
        installer.ends = CompletableFuture()
        assertTrue(install.start("0.5.0"))
        old(99, 120)
        assertEquals(0L, install.now().done)
        installer.ends.complete(Unit)
        until("installed")
        install.cancel()
        assertEquals("installed", install.now().state)
    }

    @Test
    fun `whether the model comes with it is said to every window, and once it failed too`() {
        install.look()
        assertEquals(null, install.now().model)
        install.start("0.5.0", model = false)
        assertTrue(install.start("0.5.0", model = true), "the one under way, as it was begun")
        assertEquals(false, install.now().model)
        installer.ends.completeExceptionally(InstallException(Refusal.NETWORK, "gone"))
        assertEquals(false, until("refused").model)
    }

    @Test
    fun `one that failed is said for a while, then what is on offer is asked for again`() {
        install.look()
        now += 3_600_000
        install.start("0.5.0")
        installer.ends.completeExceptionally(InstallException(Refusal.NETWORK, "gone"))
        until("refused")
        assertEquals("refused", install.look().state, "an old offer, and only now failed")
        installer.offer = { Offer("0.5.1", 1, 2, "/f") }
        now += 3_600_000
        assertEquals("offered" to "0.5.1", install.look().let { it.state to it.offer?.version })
    }

    @Test
    fun `installed another way since it was offered, it is left alone`() {
        install.look()
        running = true
        assertFalse(install.start("0.5.0"))
        assertEquals(0, installer.installs.get())
    }

    @Test
    fun `cancelled as it ended, it is installed all the same`() {
        val done = CountDownLatch(1)
        val late = object : Installer by installer {
            override fun install(offer: Offer, phase: (Phase) -> Unit, bytes: (Long, Long) -> Unit) = object : Installing {
                override fun cancel() = done.countDown()
                override fun await() = done.await()
            }
        }
        val install = FornaxInstall(late, running = { false })
        install.look()
        install.start("0.5.0", model = true)
        install.cancel()
        val end = System.nanoTime() + 10_000_000_000
        while (install.now().state != "installed" && System.nanoTime() < end) Thread.sleep(2)
        assertEquals("installed" to false, install.now().let { it.state to it.model })
        assertFalse(install.start("0.5.0"), "not installed twice")
    }
}
