package org.liberationdata.mail.sync

/**
 * What couldn't be fetched, by id, and when each is tried again: a minute after it failed, then twice as long each time,
 * [MOST_MILLIS] at most, so the rest go on meanwhile and one that always fails costs little. In memory only: a
 * restart tries each again, which is no harm.
 *
 * Only a failure while the server works counts for the message. While nothing has been heard from it since ([worked],
 * [answered]), having no connection say, each is tried again every round, and all of that counts as one failure however
 * long it lasts. Those not tried yet go first then, and after them those that failed longest ago ([order]), so a few that
 * never come can't keep the rest from being tried.
 *
 * When [DOWN] in a row fail with nothing working between, it is the server or the connection, not they ([down]): the round
 * ends there, rather than going through the whole mailbox to no use. Once something is fetched again, those count as having
 * failed once, and any that hadn't before is tried at once: one that fails again by itself waits all the same.
 */
internal class PutOff(private val clock: () -> Long) {
    /** [heard]: how often the server had been heard from; [round] and [order]: in which round, and how manieth, it last failed. */
    private class Failed(val times: Int, val at: Long, val until: Long, val heard: Int, val round: Int, val order: Long)

    private val failed = HashMap<String, Failed>()
    /** Those that failed since something was last fetched, and how often each had before. */
    private val lately = HashMap<String, Int>()
    private var inARow = 0
    private var heard = 0
    private var round = 0
    private var failures = 0L

    /** How many are held, put off or tried again and not yet fetched. */
    val size: Int @Synchronized get() = failed.size

    val down: Boolean @Synchronized get() = inARow >= DOWN

    /** A new round: the server is asked again. */
    @Synchronized
    fun begin() {
        inARow = 0
        round++
    }

    /** Whether [id] is to wait still: its time, or for the next round when the server hasn't been heard from since. */
    @Synchronized
    fun waits(id: String): Boolean = failed[id]?.let { if (it.heard == heard) it.round == round else it.until > clock() } == true

    /** What to try first: the lowest. */
    @Synchronized
    fun order(id: String): Long = failed[id]?.takeIf { it.heard == heard }?.order ?: 0

    /** [id] failed: gives how long it is put off, in milliseconds. */
    @Synchronized
    fun failed(id: String): Long {
        val before = failed[id]
        val times = if (before != null && before.heard == heard) before.times else (before?.times ?: 0) + 1
        lately.putIfAbsent(id, before?.times ?: 0)
        failed[id] = Failed(times, clock(), clock() + wait(times), heard, round, ++failures)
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
            failed[one] = Failed(before + 1, f.at, if (before == 0) 0 else f.at + wait(before + 1), f.heard, f.round, f.order)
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
        failed.replaceAll { _, f -> Failed(f.times, f.at, 0, f.heard, -1, f.order) }
    }

    companion object {
        const val FIRST_MILLIS = 60_000L
        const val MOST_MILLIS = 3_600_000L
        const val DOWN = 4
    }
}
