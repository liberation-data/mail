package org.liberationdata.mail.gmail

/**
 * A token bucket of Gmail quota units ([GmailCall]), refilled at a rate that adapts: it starts at [unitsPerSecond], is
 * cut by [slowDown] after each rate-limit answer, and creeps back up by [speedUp] after each success, never above
 * [unitsPerSecond] nor below [minimum]. [pause] stops every caller for a while, so the pool backs off together rather
 * than one request at a time. Over any minute no more than [burst] + 60 × [unitsPerSecond] units are taken, unless one
 * call costs more than [burst].
 *
 * An urgent caller (someone waiting on the screen: a thread being opened, a file being shown) goes first: while one
 * waits, the others don't take units. The others also go only while [kept] units are there, whatever their own cost,
 * and one of them may then dip into those: an urgent caller finds the rest there, and doesn't wait behind the
 * background's debt.
 *
 * Of the others, those that come [later] (bodies and files) let the rest (headers) go first, but for a fifth of the
 * units: one goes ahead once the headers since the last of them took four times its cost. So neither waits for long
 * behind the other, and with no header waiting here (all done, or being answered, or waiting to try again) the bodies
 * have every unit. Each kind goes in the order it came, so a dear call isn't passed over for cheap ones.
 *
 * A quota shared with others (Gmail's, by the same account on another computer, #186) is met by [refused], not
 * [slowDown]: the background alone is held to a pace of its own, halved at a refusal, kept there for [HOLD_NANOS]
 * after the last, then won back a little at a time. Whoever waits goes on at the full pace meanwhile.
 */
class RateLimiter(
    private val unitsPerSecond: Double,
    minimum: Double = 25.0,
    private val burst: Double = unitsPerSecond,
    private val kept: Double = 0.0,
    private val nanoTime: () -> Long = System::nanoTime,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    init {
        require(kept <= burst) { "the bucket holds $burst units, so $kept can't be kept" }
    }

    /** Never above the most: a project held below 25 units a second (MAIL_GMAIL_UNITS) stays there. */
    private val minimum = minOf(minimum, unitsPerSecond)
    /** The bucket's own pace, which [slowDown] and [speedUp] change. */
    private var pace = unitsPerSecond
    /** Units in hand, as of the last call; below 0 is a debt. */
    internal var units = burst
        @Synchronized get
        private set
    private var last = nanoTime()
    private var pausedUntil = 0L
    /** Who waits, in the order they came. */
    private val waiting = mutableListOf<Place>()
    /** The units the background's others took since one that comes later last did. */
    private var sinceLater = 0L

    /** The background's pace as the last [refused] left it; held there, then won back ([backgroundRate]). */
    private var cutTo = unitsPerSecond
    /** When the last refusal came ([refused]), and the last cut; null when none has, or the pace is all won back. */
    private var lastRefusal: Long? = null
    private var lastCut = 0L
    /** The background's own units, in a bucket of its own, while it is held to its pace; below 0 is a debt. */
    private var backgroundUnits = 0.0
    private val backgroundBurst = maxOf(burst - kept, 1.0)
    /** Nobody of the background goes before this ([refused]). */
    private var backgroundUntil = 0L
    /** The refusals in a row since the background's last success ([speedUp]), or since its pace was all won back. */
    private var inARow = 0
    /** The units taken in the last minute, as (when, how many): Gmail counts its quota by the minute. */
    private val minute = ArrayDeque<Pair<Long, Int>>()
    private var minuteSum = 0

    /** A caller that waits for [cost] units, [urgent] or not as it last said. */
    private class Place(val cost: Int, val later: Boolean, var urgent: Boolean = false)

    /** Waits until [cost] units are there, and takes them; an [urgent] caller ahead of any other, one that comes [later] behind. */
    fun acquire(cost: Int, urgent: Boolean = false, later: Boolean = false) {
        take(cost, later, Long.MAX_VALUE) { urgent }
    }

    /**
     * As above, for a caller that can become [urgent] while it waits: someone may come to want what it fetches. False,
     * nothing taken and its place given up, once it is [until] (a [nanoTime]).
     */
    fun acquire(cost: Int, until: Long? = null, later: Boolean = false, urgent: () -> Boolean): Boolean = take(cost, later, LOOK_MILLIS, until, urgent)

    private fun take(cost: Int, later: Boolean, look: Long, until: Long? = null, urgent: () -> Boolean): Boolean {
        val place = Place(cost, later)
        try {
            while (true) {
                val left = until?.let { it - nanoTime() } ?: Long.MAX_VALUE
                if (left <= 0) return false
                val ahead = urgent()
                val wait = tryTake(ahead, place)
                if (wait == 0L) return true
                sleep(minOf(if (ahead) wait else minOf(wait, look), left / 1_000_000 + 1))
            }
        } finally {
            synchronized(this) { waiting.remove(place) }
        }
    }

    /** Whose turn it is: the rule above. */
    private fun next(): Place {
        waiting.firstOrNull { it.urgent }?.let { return it }
        val later = waiting.firstOrNull { it.later } ?: return waiting.first()
        val before = waiting.firstOrNull { !it.later } ?: return later
        return if (sinceLater >= later.cost * (LATER_PART - 1L)) later else before
    }

    /** Takes the units [place] is for if it may now (0), else keeps it and gives the milliseconds to wait before asking again. */
    @Synchronized
    private fun tryTake(urgent: Boolean, place: Place): Long {
        val cost = place.cost
        // A call that costs more than the bucket holds waits for a full bucket and overdraws it, so the units it took
        // are still waited for by whoever comes next; waiting for [cost] would wait forever.
        val own = minOf(cost.toDouble(), burst)
        val need = if (urgent) own else maxOf(own, kept)
        val now = nanoTime()
        refill(now)
        // It may have become urgent, or be so no longer.
        place.urgent = urgent
        if (place !in waiting) waiting += place
        val first = place === next()
        // The background, while it is held to its own pace, waits for its own units as well.
        val held = !urgent && lastRefusal != null
        val needOwn = minOf(cost.toDouble(), backgroundBurst)
        val until = if (urgent) pausedUntil else maxOf(pausedUntil, backgroundUntil)
        if (first && now >= until && units >= need && (!held || backgroundUnits >= needOwn)) {
            units -= cost
            if (held) backgroundUnits -= cost
            if (!urgent) sinceLater = if (place.later) 0 else sinceLater + cost
            minute.addLast(now to cost)
            minuteSum += cost
            waiting.remove(place)
            return 0L
        }
        val forUnits = if (units >= need) 0L else ((need - units) / pace * 1000).toLong() + 1
        val forOwn = if (!held || backgroundUnits >= needOwn) 0L else ((needOwn - backgroundUnits) / backgroundRate(now) * 1000).toLong() + 1
        val forPause = if (now < until) (until - now) / 1_000_000 + 1 else 0L
        return maxOf(forUnits, forOwn, forPause).let { if (first) it else minOf(maxOf(it, 1L), TURN_MILLIS) }
    }

    /** Brings both buckets up to [now], and lets go of what the last minute no longer holds. */
    private fun refill(now: Long) {
        val seconds = (now - last) / 1e9
        units = minOf(burst, units + seconds * pace)
        if (lastRefusal != null) {
            // At the pace as it was when last looked at: it only rises between refusals, so this errs slow.
            backgroundUnits = minOf(backgroundBurst, backgroundUnits + seconds * backgroundRate(last))
            // Minutes with no refusal: whatever comes next starts a run of its own.
            if (backgroundRate(now) >= unitsPerSecond) { lastRefusal = null; inARow = 0 }
        }
        last = now
        while (minute.isNotEmpty() && minute.first().first <= now - MINUTE_NANOS) minuteSum -= minute.removeFirst().second
    }

    /** The background's pace at [now]: [cutTo] until [HOLD_NANOS] after the last refusal, then won back in [RECOVER_NANOS] for each half of the most. */
    private fun backgroundRate(now: Long): Double {
        val since = lastRefusal?.let { now - it } ?: return unitsPerSecond
        val past = since - HOLD_NANOS
        if (past <= 0) return cutTo
        return minOf(unitsPerSecond, cutTo + unitsPerSecond / 2 * past / RECOVER_NANOS)
    }

    /** The background's pace now, units a second: the bucket's, or lower while [refused] holds it. */
    val rate: Double
        @Synchronized get() = minOf(pace, backgroundRate(nanoTime()))

    /** The units taken in the last minute. */
    val lastMinute: Int
        @Synchronized get() {
            refill(nanoTime())
            return minuteSum
        }

    /**
     * A refusal for a quota shared with others: the background's pace is halved (at most once in [CUT_GAP_NANOS], as the
     * calls already on their way when the first came are refused too) down to [BACKGROUND_LEAST], and held there until
     * [HOLD_NANOS] after the last refusal; the background's units in hand are given up. None of the background goes
     * then for [BACKGROUND_WAIT_FIRST], twice that … [BACKGROUND_WAIT_MOST] by the refusals in a row (the calls
     * already on their way, refused at once, each count: that errs long), or [holdMillis] (Gmail's Retry-After)
     * if longer: so while another has the whole quota, the background tries about once a minute, not each of its calls
     * on its own. Those someone waits for go on at the full pace. True when it cut.
     */
    @Synchronized
    fun refused(holdMillis: Long = 0): Boolean {
        val now = nanoTime()
        refill(now)
        val pace = backgroundRate(now)
        val cut = lastRefusal == null || now - lastCut >= CUT_GAP_NANOS
        cutTo = if (cut) maxOf(minOf(BACKGROUND_LEAST, unitsPerSecond), pace * DECREASE) else pace
        if (cut) {
            lastCut = now
            backgroundUnits = minOf(backgroundUnits, 0.0)
        }
        lastRefusal = now
        val wait = maxOf(holdMillis, minOf(BACKGROUND_WAIT_MOST, BACKGROUND_WAIT_FIRST shl minOf(inARow, 16)))
        inARow++
        backgroundUntil = maxOf(backgroundUntil, now + wait * 1_000_000)
        return cut
    }

    /** A rate-limit answer: three quarters of the rate. */
    @Synchronized
    fun slowDown() {
        pace = maxOf(minimum, pace * 0.75)
    }

    /**
     * A success: a little more rate, back toward the most; and, for the background's own ([urgent] false), the refusals
     * in a row ([refused]) end. Someone waiting's few units may get through where the background's wouldn't (the sync
     * round's small calls, say), so theirs don't.
     */
    @Synchronized
    fun speedUp(urgent: Boolean = false) {
        pace = minOf(unitsPerSecond, pace + 0.25)
        if (!urgent) inARow = 0
    }

    /** Lets nobody through for [millis]; not [everyone]: only those nobody waits for. */
    @Synchronized
    fun pause(millis: Long, everyone: Boolean = true) {
        val until = nanoTime() + millis * 1_000_000
        if (everyone) pausedUntil = maxOf(pausedUntil, until) else backgroundUntil = maxOf(backgroundUntil, until)
        // Nothing in hand for the background, but what is kept for urgent callers stays, and so does a debt.
        units = minOf(units, kept)
    }

    internal companion object {
        /**
         * What a refusal leaves of the background's pace: half. Two Mails on one account that both halve when refused
         * and win back alike come to share the quota evenly (AIMD, as TCP shares a link), and half of 85 with another's
         * first download at its own 85 is 7,650 a minute: refused still, so it halves again.
         */
        const val DECREASE = 0.5

        /**
         * Cut no more often than this: the calls on their way when a refusal comes, and their tries again 1 and 2 s
         * later, are refused for the same cause. Half Gmail's minute, as a cut shows in full only once the minute before it has passed.
         */
        const val CUT_GAP_NANOS = 30_000_000_000L

        /**
         * How long the background stays at its cut pace after the last refusal: some minutes, long enough to outlast a
         * burst of another computer's (whose own backoff runs to a minute and more) rather than run into it again.
         */
        const val HOLD_NANOS = 300_000_000_000L

        /** Then half the most comes back in this, a little at a time: 85 from 42.5 in four minutes, from the least in eight. */
        const val RECOVER_NANOS = 240_000_000_000L

        /**
         * The least a refusal leaves the background, in units a second: 300 of the account's 6,000 a minute, one header
         * every 4 s or a body every 12 s, so that while another computer has nearly all of it the tries that are refused
         * are few, and the background still goes on.
         */
        const val BACKGROUND_LEAST = 5.0

        /**
         * The background stops this long at a refusal: Gmail's minute, filled by someone else's burst, then lets go of
         * the units taken a minute before (some 85 a second, say) with this Mail's background taking none, so that a
         * send's tries again, 1 s and 2 s on (100 units), find room. A second, as before, was too short for that.
         */
        const val BACKGROUND_WAIT_FIRST = 10_000L

        /** The longest the background waits after a refusal, by those in a row: as long as a request's own backoff at its longest. */
        const val BACKGROUND_WAIT_MOST = 64_000L

        private const val MINUTE_NANOS = 60_000_000_000L

        /** Those that come later have one unit in this many while others wait. */
        private const val LATER_PART = 5

        /** How often a caller behind another looks whether its turn has come. */
        private const val TURN_MILLIS = 20L

        /** How often a waiting caller looks whether it has become urgent. */
        private const val LOOK_MILLIS = 100L
    }
}
