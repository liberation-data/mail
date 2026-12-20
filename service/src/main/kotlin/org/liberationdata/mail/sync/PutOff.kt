package org.liberationdata.mail.sync

/**
 * What couldn't be fetched, by id, and when each is tried again: a minute after it failed, then twice as long each time,
 * [MOST_MILLIS] at most, so the rest go on meanwhile and one that always fails costs little. In memory only: a
 * restart tries each again, which is no harm.
 *
 * When [DOWN] in a row fail with nothing working between, it is the server or the connection, not they ([down]): the round
 * ends there, rather than going through the whole mailbox to no use. Once something works again, those of them that had
 * failed only once are tried at once: one that fails again by itself waits all the same.
 */
internal class PutOff(private val clock: () -> Long) {
    private class Failed(val times: Int, val until: Long)

    private val failed = HashMap<String, Failed>()
    /** Those that failed since something last worked. */
    private val lately = HashSet<String>()
    private var inARow = 0

    /** How many are held, put off or tried again and not yet fetched. */
    val size: Int @Synchronized get() = failed.size

    val down: Boolean @Synchronized get() = inARow >= DOWN

    /** A new round: the server is asked again. */
    @Synchronized
    fun begin() {
        inARow = 0
    }

    /** Whether [id] is to wait still. */
    @Synchronized
    fun waits(id: String): Boolean = failed[id]?.let { it.until > clock() } == true

    /** [id] failed: gives how long it is put off, in milliseconds. */
    @Synchronized
    fun failed(id: String): Long {
        val times = (failed[id]?.times ?: 0) + 1
        val wait = minOf(MOST_MILLIS, FIRST_MILLIS shl minOf(times - 1, 10))
        failed[id] = Failed(times, clock() + wait)
        lately += id
        inARow++
        return wait
    }

    /** The provider answered for [id], whatever it said. */
    @Synchronized
    fun worked(id: String) {
        // How often each failed stays known. Only once each: several that always fail would end every round otherwise.
        if (lately.size >= DOWN) for (one in lately) failed[one]?.let { f -> if (f.times == 1) failed[one] = Failed(1, 0) }
        lately.clear()
        inARow = 0
        failed -= id
    }

    companion object {
        const val FIRST_MILLIS = 60_000L
        const val MOST_MILLIS = 3_600_000L
        const val DOWN = 4
    }
}
