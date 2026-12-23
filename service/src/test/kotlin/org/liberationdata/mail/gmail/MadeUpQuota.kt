package org.liberationdata.mail.gmail

import java.util.PriorityQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore

/**
 * A clock that only goes forward when every thread started on it ([start]) sleeps, and then straight to the next one
 * due; one of them runs at a time, so hours of syncing take seconds and come out the same each time.
 */
class FakeTime {
    private class Waiter(val at: Long, val order: Long) {
        val due = Semaphore(0)
    }

    private val waiters = PriorityQueue(compareBy<Waiter>({ it.at }, { it.order }))
    private var order = 0L
    private var alive = 0
    private val over = CountDownLatch(1)
    @Volatile private var failed: Throwable? = null

    /** Nanoseconds since it began. */
    @Volatile var now = 0L
        private set

    val millis: Long get() = now / 1_000_000

    fun start(block: () -> Unit) {
        val w = synchronized(this) { alive++; waiter(0) }
        Thread {
            w.due.acquire()
            try {
                block()
            } catch (e: Throwable) {
                failed = e
            }
            synchronized(this) { if (--alive == 0) over.countDown() else next() }
        }.apply { isDaemon = true }.start()
    }

    fun sleep(millis: Long) {
        val w = synchronized(this) { waiter(millis).also { next() } }
        w.due.acquire()
    }

    /** Lets what was started go, until all of it has ended. */
    fun run() {
        synchronized(this) { next() }
        check(over.await(120, java.util.concurrent.TimeUnit.SECONDS)) { "still going" }
        failed?.let { throw it }
    }

    private fun waiter(millis: Long) = Waiter(now + millis * 1_000_000, order++).also(waiters::add)

    private fun next() {
        val w = waiters.poll() ?: return
        now = w.at
        w.due.release()
    }
}

/** Gmail's quota as Google says it: no more than 6,000 units in any minute, a refused call counted as well. */
class MadeUpQuota(private val time: FakeTime, private val countsRefused: Boolean = true, private val aMinute: Int = GmailCall.UNITS_A_MINUTE) {
    private val taken = ArrayDeque<Pair<Long, Int>>()
    private var sum = 0
    var refused = 0
        private set
    var answered = 0
        private set
    /** The most units in any minute so far. */
    var most = 0
        private set

    /** Whether [call] is answered; else it is Gmail's 403 (userRateLimitExceeded). */
    fun answers(call: GmailCall): Boolean {
        while (taken.isNotEmpty() && taken.first().first <= time.now - 60_000_000_000) sum -= taken.removeFirst().second
        val ok = sum + call.units <= aMinute
        if (ok || countsRefused) {
            taken += time.now to call.units
            sum += call.units
        }
        most = maxOf(most, sum)
        if (ok) answered++ else refused++
        return ok
    }
}

/**
 * [GmailClient]'s calls in [time], against [quota]: what it asks of [limiter], and what it does when it is refused. Not
 * [shared]: as before #186, every caller slowed and paused alike, the pace won back call by call (and Mail before #181,
 * with its [cost]s).
 */
class MadeUpCalls(val time: FakeTime, val limiter: RateLimiter, val quota: MadeUpQuota, private val shared: Boolean = true, private val cost: (GmailCall) -> Int = { it.units }) {
    private val random = java.util.Random(159)
    /** Calls given up after every try was refused, or out of time. */
    var givenUp = 0
        private set
    /** Tries refused and tried again; of them, those someone waited for. */
    var retries = 0
        private set
    var waitingRetries = 0
        private set

    /**
     * One call, [LATENCY] long once it goes; false when it was given up. [later]: as the limiter has it. [until]: its
     * deadline (a [FakeTime.now]), as a send's.
     */
    fun call(call: GmailCall, tries: Int = GmailClient.MAX_ATTEMPTS, later: Boolean = false, until: Long? = null, urgent: () -> Boolean = { true }): Boolean {
        var attempt = 0
        while (true) {
            val went = if (until == null) { limiter.acquire(cost(call), later = later, urgent = urgent); true } else limiter.acquire(cost(call), until, later, urgent)
            if (!went) {
                givenUp++
                return false
            }
            val ok = quota.answers(call)
            time.sleep(LATENCY)
            if (ok) {
                limiter.speedUp(urgent())
                return true
            }
            if (++attempt > tries) {
                givenUp++
                return false
            }
            retries++
            if (urgent()) waitingRetries++
            if (shared) limiter.refused() else limiter.slowDown()
            var wait = minOf(64_000L, 1000L shl (attempt - 1)) + random.nextInt(1000)
            if (until != null) wait = minOf(wait, maxOf(1L, (until - time.now) / 1_000_000))
            limiter.pause(1000, everyone = !shared)
            time.sleep(wait)
        }
    }

    /**
     * The background's way through [n] messages: [batch] at a time, 4 requests at once, the next batch once this one is
     * all in. A batch with a call given up stops it a minute, as the sync does.
     */
    fun background(call: GmailCall, n: Int, batch: Int, later: Boolean = false, done: () -> Unit = {}) {
        var left = n
        var todo = minOf(batch, left)
        var out = 0
        var stopped = false
        var ended = false
        repeat(4) {
            time.start {
                while (!ended) {
                    if (todo == 0) {
                        time.sleep(5)
                        continue
                    }
                    todo--
                    out++
                    if (call(call, later = later) { false }) left-- else stopped = true
                    out--
                    if (todo == 0 && out == 0) {
                        if (stopped) time.sleep(60_000)
                        stopped = false
                        if (left == 0) {
                            ended = true
                            done()
                        } else todo = minOf(batch, left)
                    }
                }
            }
        }
    }

    companion object {
        /** How long Gmail takes to answer, made up. */
        const val LATENCY = 150L
    }
}
