package org.liberationdata.mail.imap

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Whose turn it is in one folder kept open ([ImapConnection.withFolder]): one read at a time, as the folder's connection
 * answers one command at a time. A read someone waits for (urgent: a message or file opened, a forward's text and files)
 * goes before the background's (bodies and files fetched ahead, names read again); each kind in the order it came, as
 * on Gmail's quota ([org.liberationdata.mail.gmail.RateLimiter]). A JVM monitor, which this takes the place of, is
 * neither: a background loop that took the folder again straight after letting it go could go first time after time (#672).
 *
 * A waiting read asks every [look] milliseconds whether it has become urgent, since someone may come to want what it
 * fetches. A background read that holds the turn for long (a large file, read in parts) gives it up between parts to an
 * urgent one that waits ([giveWay]), and takes it back before any other background read.
 *
 * Its own lock is held only to look and change who waits and holds, never while a read runs, and nothing else is taken
 * under it: [urgent][run]'s questions are asked outside it.
 */
internal class FolderTurns(
    private val nanoTime: () -> Long = System::nanoTime,
    private val look: Long = LOOK_MILLIS,
) {
    /** A read that waits for the turn or holds it. [order]: when it first came, kept when it gives way and comes back. */
    private class Place(val order: Long, val what: String, val urgent: () -> Boolean) {
        /** As it last said. */
        var ahead = false
        /** When it first said it was urgent (a [nanoTime]); null while it hasn't. */
        var urgentSince: Long? = null
        /** What held the turn while it waited urgent, by [kind]: for the log. */
        val behind = LinkedHashMap<String, Int>()
        /** How deep its thread is in [run]s while it holds the turn: a read inside a read runs at once. Only its thread reads or changes it. */
        var depth = 0
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    /** Who waits, in the order they first came. */
    private val waiting = ArrayList<Place>()
    private var holder: Place? = null
    private var owner: Thread? = null
    private var arrivals = 0L

    /**
     * [block] in its turn: an [urgent] read before any other that isn't. [waited]: once the turn is had by a read that was
     * urgent while it waited, how many milliseconds it waited since it was, and behind what ([kind]: "background file"…).
     */
    fun <T> run(what: String, urgent: () -> Boolean, waited: (Long, Map<String, Int>) -> Unit = { _, _ -> }, block: () -> T): T {
        lock.withLock { holder.takeIf { owner === Thread.currentThread() } }?.let { mine ->
            mine.depth++
            try {
                return block()
            } finally {
                mine.depth--
            }
        }
        val place = lock.withLock { Place(arrivals++, what, urgent) }
        take(place)
        try {
            place.urgentSince?.let { waited((nanoTime() - it) / 1_000_000, place.behind.toMap()) }
            place.depth = 1
            return block()
        } finally {
            place.depth = 0
            release()
        }
    }

    /**
     * Inside [run]'s block: when that read isn't urgent and an urgent one waits, lets it go, and those urgent behind it, and
     * comes back before the rest of the background. True when it gave way (what the read had open may have changed meanwhile).
     * A read inside a read never gives way.
     */
    fun giveWay(): Boolean {
        val me = lock.withLock { holder?.takeIf { owner === Thread.currentThread() && it.depth == 1 } } ?: return false
        val ahead = me.urgent()
        lock.withLock {
            me.ahead = ahead
            if (ahead || waiting.none { it.ahead }) return false
            holder = null
            owner = null
            // Back in its place as it lets go, under the same lock: were it to come back only in [take], the urgent read
            // could run and let go meanwhile and a background read take the turn before it was waiting again (#728).
            queue(me)
            changed.signalAll()
        }
        // Interrupted meanwhile, it holds no turn, and [run] lets go of none ([release]).
        take(me)
        return true
    }

    /** How many wait, for tests. */
    internal val waitingCount: Int get() = lock.withLock { waiting.size }

    private fun take(place: Place) {
        try {
            while (true) {
                val ahead = place.urgent()
                lock.withLock {
                    place.ahead = ahead
                    if (ahead && place.urgentSince == null) {
                        place.urgentSince = nanoTime()
                        holder?.let { place.behind.merge(kind(it), 1, Int::plus) }
                    }
                    queue(place)
                    if (holder == null && next() === place) {
                        waiting.remove(place)
                        holder = place
                        owner = Thread.currentThread()
                        for (w in waiting) if (w.urgentSince != null) w.behind.merge(kind(place), 1, Int::plus)
                        return
                    }
                    changed.await(look, TimeUnit.MILLISECONDS)
                }
            }
        } catch (e: Throwable) {
            lock.withLock {
                if (waiting.remove(place)) changed.signalAll()
            }
            throw e
        }
    }

    /** [place] among those who wait, in the order it first came, unless it is there already. Under [lock]. */
    private fun queue(place: Place) {
        if (place !in waiting) waiting.add(waiting.indexOfFirst { it.order > place.order }.takeIf { it >= 0 } ?: waiting.size, place)
    }

    private fun release() {
        lock.withLock {
            if (owner !== Thread.currentThread()) return
            holder = null
            owner = null
            changed.signalAll()
        }
    }

    /** Whose turn is next: the first urgent read to come, else the first of all. */
    private fun next(): Place? = waiting.firstOrNull { it.ahead } ?: waiting.firstOrNull()

    private fun kind(p: Place) = "${if (p.ahead) "urgent" else "background"} ${p.what}"

    companion object {
        /** How often a waiting read asks whether it has become urgent, as on Gmail's quota. */
        const val LOOK_MILLIS = 100L
    }
}
