package org.liberationdata.mail.gmail

import kotlin.test.Test
import kotlin.test.assertEquals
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
        // messages.send costs 100 units; the client's bucket holds 25. It must not wait forever (and hold up the pool).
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
