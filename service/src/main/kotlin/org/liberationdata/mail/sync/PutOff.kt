package org.liberationdata.mail.sync

/**
 * What couldn't be fetched, by id, and when each is tried again: a minute after it failed, then twice as long each time,
 * [MOST_MILLIS] at most, so the rest go on meanwhile and one that always fails costs little. In memory only: a
 * restart tries each again, which is no harm.
 *
 * Only a failure while the server works counts for the message. While nothing has been heard from it since ([worked],
 * [answered]), having no connection say, each is tried again every round, and all of that counts as one failure however
 * long it lasts. One tried again so that fails again, the server having been heard from in between, has failed by itself:
 * it waits its time with no try before, so an answer that comes just ahead of each try can't keep it from ever waiting. So
 * in an outage, a message let go, the sync answered, then the connection dropped, may sit out its start for up to [MOST_MILLIS].
 *
 * Until something is fetched again, those not tried since the last that was go first, and after them those that failed
 * longest ago ([order]): so those that never come, however many, can't keep the rest from being tried.
 *
 * When [DOWN] in a row fail with nothing working between, it is the server or the connection, not they ([down]): the round
 * ends there, rather than going through the whole mailbox to no use. Once something is fetched again, those count as having
 * failed once, and any that hadn't before is tried at once: one that fails again by itself waits all the same.
 */
internal class PutOff(private val clock: () -> Long) {
    /**
     * [heard]: how often the server had been heard from as it last failed; [order]: the how manieth failure that was;
     * [triedAgain]: [begin] let it go before its wait, nothing having been heard since; [mayTryAgain]: begin may.
     */
    private data class Failed(val times: Int, val at: Long, val until: Long, val heard: Int, val order: Long, val triedAgain: Boolean = false, val mayTryAgain: Boolean = true)

    private val failed = HashMap<String, Failed>()
    /** Those that failed since something was last fetched, and how often each had before. */
    private val lately = HashMap<String, Int>()
    private var inARow = 0
    private var heard = 0
    private var failures = 0L

    /** How many are held, put off or tried again and not yet fetched. */
    val size: Int @Synchronized get() = failed.size

    /** Those held, to ask the store which are still there ([forget]). */
    val ids: Set<String> @Synchronized get() = failed.keys.toSet()

    val down: Boolean @Synchronized get() = inARow >= DOWN

    /** A new round: the server is asked again, also for those that failed with nothing heard from it since. */
    @Synchronized
    fun begin() {
        inARow = 0
        failed.replaceAll { _, f -> if (f.heard == heard && f.mayTryAgain) f.copy(until = 0, triedAgain = true) else f }
    }

    /** [gone] are in the store no more, so nothing will ask for them again. That they failed still tells of an outage. */
    @Synchronized
    fun forget(gone: Collection<String>) {
        failed -= gone.toSet()
    }

    /** Whether [id] is to wait still. Never longer than [MOST_MILLIS], should the clock have been put back meanwhile. */
    @Synchronized
    fun waits(id: String): Boolean = failed[id]?.let { it.until - clock() in 1..MOST_MILLIS } == true

    /** What to try first: the lowest. */
    @Synchronized
    fun order(id: String): Long = failed[id]?.takeIf { id in lately }?.order ?: 0

    /** [id] failed: gives how long it is put off, in milliseconds. */
    @Synchronized
    fun failed(id: String): Long {
        val before = failed[id]
        val times = if (before != null && before.heard == heard) before.times else (before?.times ?: 0) + 1
        lately.putIfAbsent(id, before?.times ?: 0)
        // Tried again for nothing heard, and the server heard from before this: its own failure, so it waits.
        val own = before != null && before.triedAgain && before.heard != heard
        failed[id] = Failed(times, clock(), clock() + wait(times), heard, ++failures, mayTryAgain = !own)
        inARow++
        return wait(times)
    }

    private fun wait(times: Int) = minOf(MOST_MILLIS, FIRST_MILLIS shl minOf(times - 1, 10))

    /** The provider answered for [id], whatever it said. */
    @Synchronized
    fun worked(id: String) {
        heard++
        // Only those that hadn't failed before: several that always fail would end every round otherwise.
        if (lately.size >= DOWN) for ((one, before) in lately) failed[one]?.let { f ->
            failed[one] = f.copy(times = before + 1, until = if (before == 0) 0 else f.at + wait(before + 1))
        }
        lately.clear()
        inARow = 0
        failed -= id
    }

    /** The server answered something else (the sync): one that failed before this and does again fails by itself. */
    @Synchronized
    fun answered() {
        heard++
    }

    /** Someone asks for their mail now: none waits. How often each failed stays known. */
    @Synchronized
    fun retry() {
        failed.replaceAll { _, f -> f.copy(until = 0) }
    }

    companion object {
        const val FIRST_MILLIS = 60_000L
        const val MOST_MILLIS = 3_600_000L
        const val DOWN = 4
    }
}
