package org.liberationdata.mail.gmail

/**
 * A token bucket of Gmail quota units, refilled at a rate that adapts: Gmail allows 250 units a second per user
 * (messages.get costs 5, messages.list 5, history.list 2, labels.list 1), but turns a pool away well below that when
 * it is bursty. So the rate starts at [unitsPerSecond], is cut by [slowDown] after each rate-limit answer, and creeps
 * back up by [speedUp] after each success, never above [unitsPerSecond] nor below [minimum]. [pause] stops every
 * caller for a while, so the pool backs off together rather than one request at a time.
 *
 * An [urgent] caller (someone waiting on the screen: a thread being opened, a file being shown) goes first: while one
 * waits, the others don't take units, so it waits for the quota alone, not behind the background's queue.
 */
class RateLimiter(
    private val unitsPerSecond: Double,
    minimum: Double = 25.0,
    private val burst: Double = unitsPerSecond,
    private val nanoTime: () -> Long = System::nanoTime,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    /** Never above the most: a project held below 25 units a second (MAIL_GMAIL_UNITS) stays there. */
    private val minimum = minOf(minimum, unitsPerSecond)
    @Volatile var rate = unitsPerSecond
        private set
    private var units = burst
    private var last = nanoTime()
    private var pausedUntil = 0L
    private val urgentWaiting = java.util.concurrent.atomic.AtomicInteger()

    /** Waits until [cost] units are there, and takes them; an [urgent] caller ahead of any other. */
    fun acquire(cost: Int, urgent: Boolean = false) {
        if (urgent) urgentWaiting.incrementAndGet()
        try {
            take(cost, urgent)
        } finally {
            if (urgent) urgentWaiting.decrementAndGet()
        }
    }

    private fun take(cost: Int, urgent: Boolean) {
        // A call that costs more than the bucket holds (messages.send's 100) waits for a full bucket and overdraws it,
        // so the units it took are still waited for by whoever comes next; waiting for [cost] would wait forever.
        val need = minOf(cost.toDouble(), burst)
        while (true) {
            val wait: Long
            synchronized(this) {
                val now = nanoTime()
                units = minOf(burst, units + (now - last) / 1e9 * rate)
                last = now
                val yielding = !urgent && urgentWaiting.get() > 0
                if (now >= pausedUntil && units >= need && !yielding) {
                    units -= cost
                    return
                }
                val forUnits = if (units >= need) 0L else ((need - units) / rate * 1000).toLong() + 1
                val forPause = if (now < pausedUntil) (pausedUntil - now) / 1_000_000 + 1 else 0L
                wait = maxOf(forUnits, forPause, if (yielding) 20L else 0L)
            }
            sleep(wait)
        }
    }

    /** A rate-limit answer: three quarters of the rate. */
    @Synchronized
    fun slowDown() {
        rate = maxOf(minimum, rate * 0.75)
    }

    /** A success: a little more rate, back toward the most. */
    @Synchronized
    fun speedUp() {
        rate = minOf(unitsPerSecond, rate + 0.25)
    }

    /** Lets nobody through for [millis]. */
    @Synchronized
    fun pause(millis: Long) {
        pausedUntil = maxOf(pausedUntil, nanoTime() + millis * 1_000_000)
        // Empty, but a debt (a send's overdraw) stays owed.
        units = minOf(units, 0.0)
    }
}
