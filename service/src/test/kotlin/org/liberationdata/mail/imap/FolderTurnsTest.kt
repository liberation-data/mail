package org.liberationdata.mail.imap

import org.liberationdata.mail.gmail.MimeParts
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Whose turn it is in a folder kept open (#672): with no folder and no server, threads standing in for the reads. */
class FolderTurnsTest {
    private val turns = FolderTurns(look = 10)
    private val order: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val notUrgent = { false }
    private val urgent = { true }
    /** Latches opened after each test, so that one that fails part way leaves no thread waiting on them. */
    private val gates = ArrayList<CountDownLatch>()

    private fun gate() = CountDownLatch(1).also { gates += it }

    @AfterTest
    fun openGates() = gates.forEach { it.countDown() }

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
        }.also { held.await() }
    }

    /** A read that comes now and waits, once it is waiting. */
    private fun comes(name: String, urgent: () -> Boolean): Thread {
        val before = turns.waitingCount
        return thread { turns.run(name, urgent) { order += name } }.also { until("$name waits") { turns.waitingCount == before + 1 } }
    }

    @Test
    fun `an urgent read goes before the background reads that came before it`() {
        val let = CountDownLatch(1)
        val held = holding(let)
        val waiting = listOf(comes("b1", notUrgent), comes("b2", notUrgent), comes("u", urgent), comes("b3", notUrgent))
        let.countDown()
        (waiting + held).forEach { it.join(10_000) }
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
            background.forEach { it.join(10_000) }
        }
    }

    @Test
    fun `urgent reads go in the order they came, and so do the background's`() {
        val let = CountDownLatch(1)
        val held = holding(let)
        val waiting = listOf(comes("b1", notUrgent), comes("u1", urgent), comes("b2", notUrgent), comes("u2", urgent), comes("u3", urgent), comes("b3", notUrgent))
        let.countDown()
        (waiting + held).forEach { it.join(10_000) }
        assertEquals(listOf("held", "u1", "u2", "u3", "b1", "b2", "b3"), order)
    }

    @Test
    fun `with no urgent read the background makes progress, each loop in its turn`() {
        val done = AtomicInteger()
        val loops = List(4) { n -> thread { repeat(25) { turns.run("body", notUrgent) { order += "b$n" } }; done.incrementAndGet() } }
        loops.forEach { it.join(10_000) }
        assertEquals(4, done.get())
        assertEquals(100, order.size)
        assertEquals(0, turns.waitingCount)
    }

    @Test
    fun `a background read that comes to be wanted goes before the background, and says how long it waited and behind what`() {
        val let = CountDownLatch(1)
        val held = holding(let)
        val wanted = AtomicBoolean(false)
        var said: Pair<Long, Map<String, Int>>? = null
        val b1 = comes("b1", notUrgent)
        val before = turns.waitingCount
        val askedWanted = AtomicInteger()
        val b2 = thread { turns.run("b2", { wanted.get().also { if (it) askedWanted.incrementAndGet() } }, waited = { ms, behind -> said = ms to behind }) { order += "b2" } }
        until("b2 waits") { turns.waitingCount == before + 1 }
        wanted.set(true)
        // It looks again within [look] milliseconds; asked twice, it has taken in the first answer.
        until("b2 is asked again") { askedWanted.get() >= 2 }
        Thread.sleep(60)
        let.countDown()
        listOf(held, b1, b2).forEach { it.join(10_000) }
        assertEquals(listOf("held", "b2", "b1"), order)
        val (ms, behind) = said!!
        // From when it first said so, a look after it came to be.
        assertTrue(ms >= 50, "$ms ms")
        assertEquals(mapOf("background file" to 1), behind)
    }

    @Test
    fun `a large background download gives way to an urgent read between parts, each time one comes, then goes on before the background`() {
        val parts = 8
        val stops = mapOf(3 to CountDownLatch(1), 6 to CountDownLatch(1))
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
        var got = 0
        val download = thread { turns.run("file", notUrgent) { got = MimeParts.read(file) { turns.giveWay() }.size } }
        reached.getValue(3).await()
        val first = listOf(comes("background", notUrgent), comes("urgent 1", urgent))
        stops.getValue(3).countDown()
        reached.getValue(6).await()
        val second = comes("urgent 2", urgent)
        stops.getValue(6).countDown()
        (first + second + download).forEach { it.join(10_000) }
        assertEquals(parts * MimeParts.PIECE, got)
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
        reached.await()
        val background = comes("background") { backgroundAsked.incrementAndGet(); false }
        val u = comes("urgent", urgent)
        stop.countDown()
        u.join(10_000)
        urgentGone.countDown()
        // Asked twice more since the urgent read let go, the first of those looks has seen the turn free and decided; or
        // it has taken the turn already (the slip this guards against), and asks no more.
        val since = backgroundAsked.get()
        until("the background looks again") { backgroundAsked.get() >= since + 2 || "background" in order }
        looked.countDown()
        listOf(download, background).forEach { it.join(10_000) }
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
        reached.await()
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
        has.await()
        val backgroundAsked = AtomicInteger()
        val background = comes("background") { backgroundAsked.incrementAndGet(); false }
        download.interrupt()
        download.join(10_000)
        val waiting = turns.waitingCount
        // As above: asked twice more, the background has seen the turn since, and was let in if it was free.
        val since = backgroundAsked.get()
        until("the background looks again") { backgroundAsked.get() >= since + 2 || "background" in order }
        let.countDown()
        listOf(u, background).forEach { it.join(10_000) }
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
        other!!.join(10_000)
        // Inside another read of the background's, no more.
        val inside = CountDownLatch(1)
        val let = CountDownLatch(1)
        val held = thread {
            turns.run("file", notUrgent) {
                turns.run("inner", notUrgent) {
                    inside.countDown()
                    let.await()
                    order += "inner " + turns.giveWay()
                }
            }
        }
        inside.await()
        val u = comes("u2", urgent)
        let.countDown()
        listOf(held, u).forEach { it.join(10_000) }
        assertEquals(listOf("after", "u", "inner false", "u2"), order)
    }

    @Test
    fun `a read interrupted while it waits gives up its place, and the rest go on`() {
        val let = CountDownLatch(1)
        val held = holding(let)
        val before = turns.waitingCount
        val gone = thread { runCatching { turns.run("gone", urgent) { order += "gone" } } }
        until("gone waits") { turns.waitingCount == before + 1 }
        val b = comes("b", notUrgent)
        gone.interrupt()
        gone.join(10_000)
        until("its place is given up") { turns.waitingCount == 1 }
        let.countDown()
        listOf(held, b).forEach { it.join(10_000) }
        assertEquals(listOf("held", "b"), order)
    }
}
