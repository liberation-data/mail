package org.liberationdata.mail.imap

import org.liberationdata.mail.gmail.MimeParts
import org.junit.jupiter.api.Timeout
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Whose turn it is in a folder kept open (#672): with no folder and no server, threads standing in for the reads. Each
 * wait is timed, so a regression fails rather than hangs; a test whose own thread never gets the turn is ended by the
 * timeout (#731).
 */
@Timeout(60)
class FolderTurnsTest {
    /** The clock [FolderTurns] reads how long a read waited by: moved only by a test, so a wait is told as exactly that. */
    private val clock = AtomicLong()
    private val turns = FolderTurns(nanoTime = clock::get, look = 10)
    private val order: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val notUrgent = { false }
    private val urgent = { true }
    /** Latches opened after each test, so that one that fails part way leaves no thread waiting on them. */
    private val gates = ArrayList<CountDownLatch>()
    /** Every read's thread a test starts: one still there after it is stopped, so none is left beside the next (#731). */
    private val started = Collections.synchronizedList(ArrayList<Thread>())

    private fun gate() = CountDownLatch(1).also { gates += it }

    private fun thread(block: () -> Unit): Thread = kotlin.concurrent.thread(block = block).also { started += it }

    @AfterTest
    fun openGates() {
        gates.forEach { it.countDown() }
        started.forEach { it.interrupt(); it.join(10_000) }
    }

    /** Waits for [latch] to open, failing with [what] if it doesn't in time: a regression fails, never hangs. */
    private fun opened(latch: CountDownLatch, what: String) = until(what) { latch.count == 0L }

    /** Waits for each of [threads] to end, failing, with those still running named, if one doesn't in time. */
    private fun ended(threads: List<Thread>) {
        val end = System.nanoTime() + 10_000_000_000
        threads.forEach { it.join(maxOf(1, (end - System.nanoTime()) / 1_000_000)) }
        val still = threads.filter { it.isAlive }
        check(still.isEmpty()) { "still running: ${still.map { it.name }}; order $order" }
    }

    private fun until(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!test()) {
            check(System.nanoTime() < end) { "never: $what" }
            Thread.sleep(2)
        }
    }

    /** A read that holds the turn until [let] goes. */
    private fun holding(let: CountDownLatch, what: String = "file"): Thread {
        val held = CountDownLatch(1)
        return thread {
            turns.run(what, notUrgent) {
                order += "held"
                held.countDown()
                let.await()
            }
        }.also { opened(held, "$what holds the turn") }
    }

    /** A read that comes now and waits, once it is waiting. */
    private fun comes(name: String, urgent: () -> Boolean): Thread {
        val before = turns.waitingCount
        return thread { turns.run(name, urgent) { order += name } }.also { until("$name waits") { turns.waitingCount == before + 1 } }
    }

    @Test
    fun `an urgent read goes before the background reads that came before it`() {
        val let = gate()
        val held = holding(let)
        val waiting = listOf(comes("b1", notUrgent), comes("b2", notUrgent), comes("u", urgent), comes("b3", notUrgent))
        let.countDown()
        ended(waiting + held)
        assertEquals(listOf("held", "u", "b1", "b2", "b3"), order)
    }

    @Test
    fun `an urgent read isn't held behind a run of background reads that keep taking the folder again`() {
        val stop = AtomicBoolean(false)
        val reads = AtomicInteger()
        // Three loops of the background, each taking the folder again as soon as it lets it go.
        val background = List(3) {
            thread {
                while (!stop.get()) turns.run("body", notUrgent) {
                    reads.incrementAndGet()
                    Thread.sleep(5)
                }
            }
        }
        try {
            until("the background runs") { reads.get() > 10 }
            repeat(5) {
                var behind: Map<String, Int>? = null
                turns.run("file", urgent, waited = { _, b -> behind = b }) { }
                // At most the read that held the folder as it came: none taken after it, however slow the machine.
                val first = behind!!.values.sum()
                assertTrue(first <= 1, "$first background reads went first")
            }
        } finally {
            stop.set(true)
            ended(background)
        }
    }

    @Test
    fun `urgent reads go in the order they came, and so do the background's`() {
        val let = gate()
        val held = holding(let)
        val waiting = listOf(comes("b1", notUrgent), comes("u1", urgent), comes("b2", notUrgent), comes("u2", urgent), comes("u3", urgent), comes("b3", notUrgent))
        let.countDown()
        ended(waiting + held)
        assertEquals(listOf("held", "u1", "u2", "u3", "b1", "b2", "b3"), order)
    }

    @Test
    fun `with no urgent read the background makes progress, each loop in its turn`() {
        val done = AtomicInteger()
        val loops = List(4) { n -> thread { repeat(25) { turns.run("body", notUrgent) { order += "b$n" } }; done.incrementAndGet() } }
        ended(loops)
        assertEquals(4, done.get())
        assertEquals(100, order.size)
        assertEquals(0, turns.waitingCount)
    }

    @Test
    fun `a background read that comes to be wanted goes before the background, and says how long it waited and behind what`() {
        val let = gate()
        val held = holding(let)
        val wanted = AtomicBoolean(false)
        val said = AtomicReference<Pair<Long, Map<String, Int>>>()
        val b1 = comes("b1", notUrgent)
        val before = turns.waitingCount
        val askedWanted = AtomicInteger()
        val b2 = thread { turns.run("b2", { wanted.get().also { if (it) askedWanted.incrementAndGet() } }, waited = { ms, behind -> said.set(ms to behind) }) { order += "b2" } }
        until("b2 waits") { turns.waitingCount == before + 1 }
        // A second waited before it was wanted, which isn't counted: the wait is from when it first said so.
        clock.addAndGet(1_000_000_000)
        wanted.set(true)
        // It looks again within [look] milliseconds; asked twice, it has taken in the first answer.
        until("b2 is asked again") { askedWanted.get() >= 2 }
        clock.addAndGet(60_000_000)
        let.countDown()
        ended(listOf(held, b1, b2))
        assertEquals(listOf("held", "b2", "b1"), order)
        val (ms, behind) = said.get()!!
        assertEquals(60, ms)
        assertEquals(mapOf("background file" to 1), behind)
    }

    @Test
    fun `a large background download gives way to an urgent read between parts, each time one comes, then goes on before the background`() {
        val parts = 8
        val stops = mapOf(3 to gate(), 6 to gate())
        val reached = mapOf(3 to CountDownLatch(1), 6 to CountDownLatch(1))
        // A file read a part at a time, as Angus fetches one: it stops at the third and the sixth until let go.
        val file = object : InputStream() {
            var part = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (part == parts) return -1
                part++
                order += "part $part"
                reached[part]?.countDown()
                stops[part]?.await()
                return minOf(len, MimeParts.PIECE)
            }
        }
        val got = AtomicInteger()
        val download = thread { turns.run("file", notUrgent) { got.set(MimeParts.read(file) { turns.giveWay() }.size) } }
        opened(reached.getValue(3), "part 3 is read")
        val first = listOf(comes("background", notUrgent), comes("urgent 1", urgent))
        stops.getValue(3).countDown()
        opened(reached.getValue(6), "part 6 is read")
        val second = comes("urgent 2", urgent)
        stops.getValue(6).countDown()
        ended(first + second + download)
        assertEquals(parts * MimeParts.PIECE, got.get())
        assertEquals(listOf("part 1", "part 2", "part 3", "urgent 1", "part 4", "part 5", "part 6", "urgent 2", "part 7", "part 8", "background"), order)
    }

    @Test
    fun `a download that gave way is back in its place before it asks again, so the background can't slip in (#728)`() {
        val stop = gate()
        val reached = CountDownLatch(1)
        val file = object : InputStream() {
            var part = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (part == 2) return -1
                part++
                order += "part $part"
                if (part == 1) {
                    reached.countDown()
                    stop.await()
                }
                return minOf(len, MimeParts.PIECE)
            }
        }
        // The download is asked whether it is urgent as it first comes (1), as it would give way (2), and as it comes
        // back (3): there it is held until the urgent read has gone and the background has looked at the turn since.
        val downloadAsked = AtomicInteger()
        val backgroundAsked = AtomicInteger()
        val urgentGone = gate()
        val looked = gate()
        val download = thread {
            turns.run("file", {
                if (downloadAsked.incrementAndGet() == 3) {
                    urgentGone.await()
                    looked.await()
                }
                false
            }) { MimeParts.read(file) { turns.giveWay() } }
        }
        opened(reached, "part 1 is read")
        val background = comes("background") { backgroundAsked.incrementAndGet(); false }
        val u = comes("urgent", urgent)
        stop.countDown()
        ended(listOf(u))
        urgentGone.countDown()
        // Asked twice more since the urgent read let go, the first of those looks has seen the turn free and decided; or
        // it has taken the turn already (the slip this guards against), and asks no more.
        val since = backgroundAsked.get()
        until("the background looks again") { backgroundAsked.get() >= since + 2 || "background" in order }
        looked.countDown()
        ended(listOf(download, background))
        assertEquals(listOf("part 1", "urgent", "part 2", "background"), order)
    }

    @Test
    fun `a download interrupted after it gave way gives up its place, and leaves the turn with who has it`() {
        val reached = CountDownLatch(1)
        val stop = gate()
        val download = thread {
            runCatching {
                turns.run("file", notUrgent) {
                    reached.countDown()
                    stop.await()
                    turns.giveWay()
                    order += "went on"
                }
            }
        }
        opened(reached, "the download holds the turn")
        val has = CountDownLatch(1)
        val let = gate()
        val u = thread {
            turns.run("u", urgent) {
                has.countDown()
                let.await()
                order += "urgent"
            }
        }
        until("u waits") { turns.waitingCount == 1 }
        stop.countDown()
        opened(has, "u has the turn")
        val backgroundAsked = AtomicInteger()
        val background = comes("background") { backgroundAsked.incrementAndGet(); false }
        download.interrupt()
        ended(listOf(download))
        val waiting = turns.waitingCount
        // As above: asked twice more, the background has seen the turn since, and was let in if it was free.
        val since = backgroundAsked.get()
        until("the background looks again") { backgroundAsked.get() >= since + 2 || "background" in order }
        let.countDown()
        ended(listOf(u, background))
        assertEquals(listOf("urgent", "background"), order)
        assertEquals(1, waiting)
    }

    @Test
    fun `an urgent read never gives way, nor one inside another`() {
        var other: Thread? = null
        turns.run("file", urgent) {
            other = thread { turns.run("u", urgent) { order += "u" } }
            until("u waits") { turns.waitingCount == 1 }
            assertEquals(false, turns.giveWay())
            order += "after"
        }
        ended(listOf(other!!))
        // Inside another read of the background's, no more.
        val inside = CountDownLatch(1)
        val let = gate()
        val held = thread {
            turns.run("file", notUrgent) {
                turns.run("inner", notUrgent) {
                    inside.countDown()
                    let.await()
                    order += "inner " + turns.giveWay()
                }
            }
        }
        opened(inside, "the inner read runs")
        val u = comes("u2", urgent)
        let.countDown()
        ended(listOf(held, u))
        assertEquals(listOf("after", "u", "inner false", "u2"), order)
    }

    @Test
    fun `a read interrupted while it waits gives up its place, and the rest go on`() {
        val let = gate()
        val held = holding(let)
        val before = turns.waitingCount
        val gone = thread { runCatching { turns.run("gone", urgent) { order += "gone" } } }
        until("gone waits") { turns.waitingCount == before + 1 }
        val b = comes("b", notUrgent)
        gone.interrupt()
        ended(listOf(gone))
        until("its place is given up") { turns.waitingCount == 1 }
        let.countDown()
        ended(listOf(held, b))
        assertEquals(listOf("held", "b"), order)
    }
}
