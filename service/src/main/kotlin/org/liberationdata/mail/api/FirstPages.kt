package org.liberationdata.mail.api

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The window's first pages first (issue #37). At start the window asks for every place's first page at once, while
 * each account's first sync round, content fetch and the start's other passes would begin too: on a big store they
 * share the CPU and the connection pool with those reads, and the window's lists stayed empty for seconds. The start's
 * background work [await]s this instead, which opens once the first burst of list pages the window asks for has been
 * answered (one served, and none left in flight), or after [fallbackMillis] when no window asks (a service run on its
 * own, or a window that never came). A wait of a second or so for the first sync costs nothing: the mail it brings
 * comes to an open window live.
 *
 * Only list pages count (GET /api/threads?place=…): [ApiServer] calls [begin] and [end] around each.
 */
class FirstPages(private val fallbackMillis: Long = FALLBACK_MILLIS, private val clock: () -> Long = System::currentTimeMillis) {
    private val started = clock()
    private val opened = CountDownLatch(1)
    private val inFlight = AtomicInteger()

    val isOpen: Boolean get() = opened.count == 0L

    /** A list page is being read. */
    fun begin() {
        inFlight.incrementAndGet()
    }

    /** A list page has been answered: with none left in flight, the window's first pages are all out. */
    fun end() {
        if (inFlight.decrementAndGet() <= 0) open()
    }

    /** Lets the waiting work go: the first pages are out, or the service is stopping. */
    fun open() = opened.countDown()

    /**
     * Waits until the window's first pages are out, or [fallbackMillis] after this was made, whichever is first; at
     * once when [stop] says so (checked every [POLL_MILLIS]). Returns whether the first pages were what opened it.
     */
    fun await(stop: () -> Boolean = { false }): Boolean {
        while (!stop()) {
            val left = started + fallbackMillis - clock()
            if (left <= 0) return isOpen.also { if (!it) open() }
            if (opened.await(minOf(left, POLL_MILLIS), TimeUnit.MILLISECONDS)) return true
        }
        return isOpen
    }

    companion object {
        /** Long enough for the app to open its window and ask, on a slow start; short enough that a lone service syncs soon. */
        const val FALLBACK_MILLIS = 20_000L
        const val POLL_MILLIS = 250L

        /** Open from the start: nothing waits (tests, and commands with no window). */
        fun opened(): FirstPages = FirstPages().also { it.open() }
    }
}
