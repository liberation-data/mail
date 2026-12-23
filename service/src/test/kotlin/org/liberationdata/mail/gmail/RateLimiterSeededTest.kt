package org.liberationdata.mail.gmail

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The limiter driven by chance on a clock of its own, against what it promises: every caller ends, the order (headers
 * before bodies, but for a fifth), the units in any minute. MAIL_SEEDS runs more.
 */
class RateLimiterSeededTest {
    @Test
    fun `whatever comes when, every caller ends, the urgent ones first, and no minute takes too much`() {
        for (seed in 1L..(System.getenv("MAIL_SEEDS")?.toLong() ?: 40)) try {
            Run(seed).check()
        } catch (e: Throwable) {
            throw AssertionError("seed $seed: ${e.message}", e)
        }
    }

    /** One caller's wait: [later] or not, urgent or not as it last said (null before it first asks), and its place in the order they came. */
    private class Waiting(val cost: Int, val until: Long?, val later: Boolean) {
        var urgent: Boolean? = null
        var since = 0
    }

    private class Stopped : RuntimeException()

    private class Run(seed: Long) {
        private val random = Random(seed)
        private val time = FakeTime()
        private val pace = listOf(1.0, 10.0, 85.0, 85.0, 85.0, 200.0)[random.nextInt(6)]
        /** One in five with a bucket smaller than a send, which then overdraws it. */
        private val small = random.nextInt(5) == 0
        private val limiter = if (small) RateLimiter(pace, burst = 25.0, kept = 10.0, nanoTime = { time.now }, sleep = ::sleep) else GmailClient.newLimiter(pace, { time.now }, ::sleep)
        private val burst = if (small) 25.0 else maxOf(pace * 8, 260.0) + 100
        private val least = minOf(25.0, pace)
        private val waiting = mutableListOf<Waiting>()
        private val taken = mutableListOf<Pair<Long, Int>>()
        private var comings = 0
        private var begun = 0
        private var ended = 0
        private var units = 0L
        /** What the background's others took since one that comes later did. */
        private var sinceLater = 0L
        private var lastUrgent = 0L
        private var lastEvent = 0L
        private var pausedUntil = 0L
        /** Until when a Retry-After ([RateLimiter.refused]) holds the background; and how many refusals there were. */
        private var heldUntil = 0L
        private var refusals = 0
        private val stopping = mutableSetOf<Thread>()

        /** The wait, cut short as closing the pool does for one in [stopping]. */
        private fun sleep(millis: Long) {
            check(millis > 0) { "waits for nothing, for ever" }
            check(time.now < 200_000_000_000_000) { "still waiting after two days" }
            time.sleep(millis)
            if (Thread.currentThread() in stopping) throw Stopped()
        }

        private fun one(cost: Int, until: Long?, fixed: Boolean, later: Boolean, urgent: () -> Boolean) {
            val w = Waiting(cost, until, later)
            begun++
            units += cost
            waiting += w
            val look = {
                val now = urgent()
                if (w.urgent == null) w.since = comings++
                w.urgent = now
                if (now) lastUrgent = time.now
                now
            }
            try {
                val went = if (fixed) { limiter.acquire(cost, urgent = look(), later = later); true } else limiter.acquire(cost, until, later, look)
                if (went) {
                    check(until == null || time.now < until) { "went after its deadline" }
                    check(time.now >= pausedUntil) { "went in a pause" }
                    check(w.urgent!! || time.now >= heldUntil) { "the background went while Gmail asked it to wait" }
                    val others = waiting.filter { it !== w && it.urgent != null && (until == null || it.until == null || it.until > time.now) }
                    others.forEach {
                        check(w.urgent!! || !it.urgent!!) { "the background went before someone waiting" }
                        check(w.urgent != it.urgent || (!w.urgent!! && w.later != it.later) || w.since < it.since) { "one went before another that came first" }
                    }
                    if (!w.urgent!!) {
                        val other = others.filter { it.later != later }.minByOrNull { it.since }
                        if (other != null && later) check(sinceLater >= 4L * cost) { "a body went after $sinceLater units of headers, for $cost" }
                        // One whose time is nearly out may be gone by now.
                        if (other != null && !later) check(sinceLater < 4L * other.cost) { "a body for ${other.cost} still waits after $sinceLater units of headers" }
                        sinceLater = if (later) 0 else sinceLater + cost
                    }
                    taken += time.now to cost
                } else check(until != null && time.now in until..until + 2_000_000) { "gave up at ${time.now}, its deadline $until" }
            } catch (_: Stopped) {
            } finally {
                waiting -= w
                ended++
            }
        }

        private fun cost() = GmailCall.entries[random.nextInt(GmailCall.entries.size)].units

        fun check() {
            val span = 1 + random.nextInt(120_000)
            repeat(1 + random.nextInt(5)) {
                val calls = List(random.nextInt(25)) { cost() to random.nextInt(400).toLong() }
                val later = random.nextBoolean()
                time.start { for ((cost, rest) in calls) { one(cost, null, fixed = random.nextBoolean(), later) { false }; time.sleep(rest) } }
            }
            repeat(random.nextInt(25)) {
                val at = random.nextInt(span).toLong()
                val cost = cost()
                val until = if (random.nextBoolean()) (at + 1 + random.nextInt(45_000)) * 1_000_000 else null
                // Urgent from the first, or from a moment on, or until one, or both, or now and then.
                val from = if (random.nextBoolean()) 0L else (at + random.nextInt(20_000)) * 1_000_000
                val to = if (random.nextInt(3) > 0) Long.MAX_VALUE else from + random.nextInt(5_000) * 1_000_000L
                val fixed = until == null && random.nextInt(4) == 0
                val later = random.nextBoolean()
                val stopAt = if (random.nextInt(6) == 0) random.nextInt(10_000).toLong() else null
                time.start {
                    time.sleep(at)
                    val me = Thread.currentThread()
                    if (stopAt != null) time.start { time.sleep(stopAt); stopping += me }
                    one(cost, until, fixed, later) { if (fixed) true else time.now in from until to }
                }
            }
            // After a rest, more than a minute's units asked for at once.
            if (pace >= 85 && random.nextInt(4) == 0) repeat(80) { time.start { time.sleep(span + 60_000L); one(100, null, fixed = true, later = false) { true } } }
            repeat(random.nextInt(8)) {
                val at = random.nextInt(span).toLong()
                val what = random.nextInt(4)
                time.start {
                    time.sleep(at)
                    when (what) {
                        0 -> limiter.slowDown()
                        1 -> limiter.speedUp()
                        2 -> random.nextInt(3_000).toLong().let { limiter.refused(it); refusals++; heldUntil = maxOf(heldUntil, time.now + it * 1_000_000) }
                        else -> random.nextInt(3_000).toLong().let { limiter.pause(it); pausedUntil = maxOf(pausedUntil, time.now + it * 1_000_000) }
                    }
                    lastEvent = time.now
                }
            }
            time.run()
            check(ended == begun && waiting.isEmpty()) { "$ended of $begun callers ended" }
            // Once nobody urgent is left, the rest go at the slowest pace at least, each wait to fill the bucket once.
            val last = taken.lastOrNull()?.first ?: 0
            // A refusal leaves the background its least pace, and a wait of a minute at most.
            val slowest = if (refusals > 0) minOf(least, RateLimiter.BACKGROUND_LEAST) else least
            val most = maxOf(lastUrgent, lastEvent, (span + 60_000) * 1_000_000L) + ((units + burst) / slowest * 1e9).toLong() + begun * 600_000_000L + 3_000_000_000 +
                refusals * RateLimiter.BACKGROUND_WAIT_MOST * 1_000_000
            check(last <= most) { "the last went at $last, not by $most" }
            val overdraw = taken.maxOfOrNull { maxOf(0.0, it.second - burst) } ?: 0.0
            for ((i, t) in taken.withIndex()) {
                val sum = taken.drop(i).takeWhile { it.first < t.first + 60_000_000_000 }.sumOf { it.second }
                check(sum <= burst + 60 * pace + overdraw) { "$sum units in a minute" }
                if (!small && pace == 85.0) assertTrue(sum <= 5_880, "$sum units in a minute")
            }
        }
    }
}
