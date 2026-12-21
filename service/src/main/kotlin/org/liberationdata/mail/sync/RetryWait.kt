package org.liberationdata.mail.sync

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A provider client's waits before trying again (Gmail's, Graph's): each can be ended early by [nudge] (Get new mail,
 * once the network is back) or by someone coming to wait for what it fetches.
 */
class RetryWait {
    private val lock = ReentrantLock()
    private val nudged = lock.newCondition()

    /** How many nudges there have been: a try takes it as it begins, so a nudge after that ends its wait. */
    @Volatile var nudges = 0
        private set

    /** Ends every wait begun before now that a nudge may end. */
    fun nudge() = lock.withLock {
        nudges++
        nudged.signalAll()
    }

    /**
     * Waits [millis]. With [nudge] ([nudges] as the try began), a [nudge] since ends it; [urgent] coming to say that
     * someone waits ends it too, and gives true.
     */
    fun await(millis: Long, nudge: Int?, urgent: () -> Boolean): Boolean {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        lock.withLock {
            while (nudge == null || nudges == nudge) {
                if (urgent()) return true
                val left = until - System.nanoTime()
                if (left <= 0) break
                nudged.awaitNanos(minOf(left, LOOK_NANOS))
            }
        }
        return false
    }

    private companion object {
        /** How often a wait looks whether someone waits by now. */
        const val LOOK_NANOS = 100_000_000L
    }
}
