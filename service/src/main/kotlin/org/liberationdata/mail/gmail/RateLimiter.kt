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
 * Of the others, those that come [later] (bodies and files) let the rest (headers) go first, but for a tenth of the
 * units: one goes ahead once the headers since the last of them took nine times its cost. So neither waits for long
 * behind the other, and with no header waiting here (all done, or being answered, or waiting to try again) the bodies
 * have every unit. Each kind goes in the order it came, so a dear call isn't passed over for cheap ones.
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
    @Volatile var rate = unitsPerSecond
        private set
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
        units = minOf(burst, units + (now - last) / 1e9 * rate)
        last = now
        // It may have become urgent, or be so no longer.
        place.urgent = urgent
        if (place !in waiting) waiting += place
        val first = place === next()
        if (first && now >= pausedUntil && units >= need) {
            units -= cost
            if (!urgent) sinceLater = if (place.later) 0 else sinceLater + cost
            waiting.remove(place)
            return 0L
        }
        val forUnits = if (units >= need) 0L else ((need - units) / rate * 1000).toLong() + 1
        val forPause = if (now < pausedUntil) (pausedUntil - now) / 1_000_000 + 1 else 0L
        return maxOf(forUnits, forPause).let { if (first) it else minOf(maxOf(it, 1L), TURN_MILLIS) }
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
        // Nothing in hand for the background, but what is kept for urgent callers stays, and so does a debt.
        units = minOf(units, kept)
    }

    private companion object {
        /** Those that come later have one unit in this many while others wait. */
        const val LATER_PART = 10

        /** How often a caller behind another looks whether its turn has come. */
        const val TURN_MILLIS = 20L

        /** How often a waiting caller looks whether it has become urgent. */
        const val LOOK_MILLIS = 100L
    }
}
