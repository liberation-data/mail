package org.liberationdata.mail.gmail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RateLimiterTest {
    private var now = 0L
    private val slept = mutableListOf<Long>()
    private fun limiter(rate: Double, burst: Double) = RateLimiter(rate, burst = burst, nanoTime = { now }, sleep = { ms -> slept += ms; now += ms * 1_000_000 })

    @Test
    fun `quota units refill at the rate`() {
        val l = limiter(250.0, 250.0)
        repeat(50) { l.acquire(5) } // the burst: 250 units at once
        assertTrue(slept.isEmpty())
        l.acquire(5) // then 5 units take 20 ms
        assertEquals(21L, slept.sum())
    }

    @Test
    fun `a call that costs more than the bucket holds still goes, and the units it overdraws are waited for after`() {
        // messages.send costs 100 units; this bucket holds 25 (a low MAIL_GMAIL_UNITS). It must not wait forever (and hold up the pool).
        val l = limiter(35.0, 25.0)
        l.acquire(100, urgent = true)
        assertTrue(slept.isEmpty())
        l.acquire(5) // 75 overdrawn + 5: 80 units at 35 a second
        assertTrue(slept.sum() in 2280L..2300L, "slept ${slept.sum()}")
    }

    @Test
    fun `a pause after an overdraw keeps the debt`() {
        val l = limiter(35.0, 25.0)
        l.acquire(100, urgent = true) // 75 overdrawn
        l.pause(1000)
        l.acquire(5) // the pause, then 80 units at 35 a second from where the pause began
        assertTrue(slept.sum() in 2280L..2300L, "slept ${slept.sum()}")
    }

    @Test
    fun `a pause holds everyone`() {
        val l = limiter(250.0, 250.0)
        l.pause(2000)
        l.acquire(1)
        assertTrue(slept.sum() >= 2000)
    }
}

class KeptUnitsTest {
    private val time = FakeTime()
    private val l = RateLimiter(50.0, burst = 400.0, kept = 300.0, nanoTime = { time.now }, sleep = time::sleep)

    @Test
    fun `the background stops at what is kept, and an urgent caller finds it there`() {
        var background = 0
        time.start { while (time.millis < 60_000) { l.acquire(60); background++ } }
        val waits = mutableListOf<Long>()
        time.start {
            time.sleep(30_000)
            repeat(5) {
                val from = time.millis
                l.acquire(60, urgent = true)
                waits += time.millis - from
            }
        }
        time.run()
        // 300 kept, one background call of 60 perhaps into them: four at once, the fifth after a second or so.
        assertEquals(listOf(0L, 0L, 0L, 0L), waits.take(4))
        assertTrue(waits.last() <= 1_300, "$waits")
        assertTrue(background > 30, "$background")
    }

    @Test
    fun `a dear call gets its turn among cheap ones`() {
        var cheap = 0
        var waited = -1L
        repeat(4) { time.start { while (time.millis < 60_000) { l.acquire(5); cheap++ } } }
        time.start {
            time.sleep(30_000)
            val from = time.millis
            l.acquire(60)
            waited = time.millis - from
        }
        time.run()
        // Behind the four that were there first: 20 units at 50 a second.
        assertTrue(waited in 0..600, "$waited")
        assertTrue(cheap > 400, "$cheap")
    }

    @Test
    fun `a waiting call that someone comes to want goes ahead`() {
        var wanted = false
        var went = -1L
        time.start { l.acquire(400, urgent = true) }
        repeat(6) { i -> time.start { time.sleep(10L + i); l.acquire(60) { i == 5 && wanted }; if (i == 5) went = time.millis } }
        time.start { time.sleep(2_000); wanted = true }
        time.run()
        // 60 units are there by then: it goes at its next look, with five before it still waiting for 300.
        assertTrue(went in 2_000..2_200, "$went")
    }

    @Test
    fun `a waiting call that nobody wants any more holds up nobody`() {
        var wanted = true
        var went = -1L
        time.start { l.acquire(400, urgent = true) }
        time.start { time.sleep(10); l.acquire(60) { wanted } }
        // The file's first fetch ends, and with it the wish for this one; someone then opens a message.
        time.start { time.sleep(500); wanted = false }
        time.start {
            time.sleep(1_300)
            if (l.acquire(60, until = time.now + 45_000_000_000) { true }) went = time.millis
        }
        time.run()
        assertTrue(went in 1_300..2_500, "$went")
    }

    @Test
    fun `a pause leaves what is kept`() {
        val waits = mutableListOf<Long>()
        time.start {
            l.pause(1000)
            l.acquire(200, urgent = true)
            waits += time.millis
            l.acquire(60)
            waits += time.millis
        }
        time.run()
        assertTrue(waits[0] in 1_000..1_010, "$waits")
        assertTrue(waits[1] in 3_950..4_200, "$waits") // 350 there by then, 150 left and 150 to come back at 50 a second
    }
}

class DeadlineTest {
    private val time = FakeTime()

    @Test
    fun `a caller out of time gives up its place and takes nothing`() {
        val l = RateLimiter(1.0, burst = 100.0, nanoTime = { time.now }, sleep = time::sleep)
        var gaveUp = -1L
        var went = -1L
        time.start {
            l.acquire(100, urgent = true)
            assertFalse(l.acquire(100, until = time.now + 45_000_000_000) { true })
            gaveUp = time.millis
        }
        time.start {
            time.sleep(10)
            l.acquire(50) // behind it, and in the order they came
            went = time.millis
        }
        time.run()
        assertTrue(gaveUp in 45_000..45_010, "$gaveUp")
        assertTrue(went in 50_000..50_100, "$went")
    }

    @Test
    fun `at a very low pace a reply still goes in its 45 s while bodies are fetched`() {
        val l = GmailClient.newLimiter(1.0, { time.now }, time::sleep)
        var over = false
        // A whole conversation at a time: the dearest call the background makes.
        time.start { while (!over) l.acquire(GmailCall.THREADS_GET_FULL.units) }
        time.start {
            // Just after one of them, when the least is left.
            time.sleep(621_000)
            val until = time.now + 45_000_000_000
            // The draft's copy and the message answered are read first.
            val went = listOf(20, 20, 100).all { l.acquire(it, until) { true } }
            over = true
            assertTrue(went)
        }
        time.run()
    }

    @Test
    fun `a pace that makes no sense is the default one`() {
        for (s in listOf(null, "", "fast", "0", "-35", "NaN", "Infinity", "1e-300", "1e300")) assertEquals(85.0, GmailClient.paceOf(s), s)
        assertEquals(200.0, GmailClient.paceOf("200"))
        assertEquals(1.0, GmailClient.paceOf("1"))
    }
}

class AdaptiveRateTest {
    @Test
    fun `rate-limit answers cut the rate, successes win it back`() {
        val l = RateLimiter(200.0, minimum = 25.0, burst = 25.0)
        repeat(3) { l.slowDown() }
        assertEquals(200.0 * 0.75 * 0.75 * 0.75, l.rate)
        repeat(20) { l.slowDown() }
        assertEquals(25.0, l.rate)
        repeat(10_000) { l.speedUp() }
        assertEquals(200.0, l.rate)
    }
}

class UrgentRateTest {
    @Test
    fun `someone waiting goes ahead of the background`() {
        // 50 units a second, none in hand: four background callers want 20 units each (1.6 s of quota between them).
        val l = RateLimiter(50.0, minimum = 50.0, burst = 5.0)
        l.acquire(5)
        val done = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val background = (1..4).map { i -> Thread { repeat(4) { l.acquire(5) }; done += "b$i" }.apply { start() } }
        Thread.sleep(50)
        l.acquire(5, urgent = true)
        done += "urgent"
        background.forEach { it.join() }
        // The urgent one waited for 5 units of quota (~0.1 s), not behind the 80 queued.
        assertEquals("urgent", done.first())
    }
}

class SlowProjectRateTest {
    @Test
    fun `a most below the least is the least too`() {
        val l = RateLimiter(10.0, minimum = 25.0, burst = 10.0)
        l.slowDown()
        assertEquals(10.0, l.rate)
    }
}
