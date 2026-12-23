package org.liberationdata.mail.invites

import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.MailStore
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Counts guests' replies to events organised here as they arrive (#244), whatever the provider: a message's calendar
 * parts are stored with its body by the content fetch (Gmail's, IMAP's and Microsoft's alike), which tells the store's
 * listeners ([Changes.Kind.CONTENT]); the new parts of those threads' accounts are read then ([Organised.countReplies]),
 * on a thread of its own at low priority, [open] fetching a file that isn't on disk. [soon] at the start, for each
 * account: the pass over the parts an older Mail kept unread. A message whose file couldn't be had is tried again
 * [retryMillis] later, not sooner, then twice as long each time it fails again, [MOST_DOUBLINGS] doublings at most (160
 * minutes), never given up (in memory: a restart tries each again), a pass that passes it over asking for one when its
 * wait is up. [DOWN] failing in a row, nothing opened between (no
 * connection, the provider down), end the pass: the rest wait for the next, not a try each.
 */
class GuestReplies(
    store: MailStore,
    private val organised: Organised,
    private val open: (AttachmentNode) -> Path?,
    private val retryMillis: Long = RETRY_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = ::println,
    /** How long [close] waits for a pass under way. */
    private val closingMillis: Long = CLOSING,
) : AutoCloseable {
    @Volatile private var closed = false
    /** Accounts with a pass to come: one each, however many changes ask meanwhile. */
    private val due: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** A message whose files couldn't be had: when it may be tried again, and how many times it has failed. */
    private class Wait(val until: Long, val times: Int)
    /** Messages whose files couldn't be had. */
    private val waits = ConcurrentHashMap<String, Wait>()
    private val mostWait = retryMillis shl MOST_DOUBLINGS
    /** How many messages are remembered as waiting, or as having waited not long ago: for tests. */
    internal val waiting: Int get() = waits.size
    private val ended = AtomicInteger()
    /** How many passes have ended, their waits written down: for tests, to move their clock on only between passes. */
    internal val passes: Int get() = ended.get()
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "guest-replies").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    private val listening = store.changes.listen { kind, threads ->
        if (kind == Changes.Kind.CONTENT) threads.mapNotNullTo(HashSet(), Ids::accountOf).forEach(::soon)
    }

    /** A pass over [account]'s parts not read yet, on the worker: now, or after the one under way. */
    fun soon(account: String) {
        if (closed || !due.add(account)) return
        try {
            worker.execute { pass(account) }
        } catch (_: RejectedExecutionException) {
            due -= account
        }
    }

    private fun pass(account: String) {
        // Taken off first: a change while it runs asks for another.
        due -= account
        var retry = Long.MAX_VALUE
        var inARow = 0
        try {
            organised.countReplies(
                account,
                open = { a -> open(a).also { if (it != null) inARow = 0 } },
                // Passed over: a pass when its wait is up, as the one that would have tried it may be this one.
                wait = { id -> waits[id]?.until?.minus(clock())?.takeIf { it > 0 }?.also { retry = minOf(retry, it) } != null },
                failed = { id ->
                    val times = (waits[id]?.times ?: 0) + 1
                    val after = retryMillis shl minOf(times - 1, MOST_DOUBLINGS)
                    waits[id] = Wait(clock() + after, times)
                    retry = minOf(retry, after)
                    inARow++
                },
                stop = { closed || inARow >= DOWN },
            )
        } catch (e: Exception) {
            if (!closed) log("Guests' replies couldn't be read (${e.javaClass.simpleName}): read again with the next mail")
        }
        // Ended for failing in a row: those not tried yet go in the next pass, not after the longest wait; one passed over
        // that is due sooner still has its pass then.
        if (inARow >= DOWN) retry = minOf(retry, retryMillis)
        if (retry != Long.MAX_VALUE && !closed) runCatching { worker.schedule({ soon(account) }, retry, TimeUnit.MILLISECONDS) }
        // Forgotten once a whole longest wait has gone by since it was due, with no failure since: read, or gone.
        val now = clock()
        waits.values.removeIf { it.until + mostWait <= now }
        ended.incrementAndGet()
    }

    /**
     * Ends its passes; one under way is waited for ([closingMillis] at most), so nothing reads the store after this
     * returns. One still going then (a file fetch that doesn't heed the interrupt) is logged, and left to end by itself.
     */
    override fun close() {
        closed = true
        listening.close()
        worker.shutdownNow()
        try {
            if (!worker.awaitTermination(closingMillis, TimeUnit.MILLISECONDS)) log("Guests' replies: a pass still under way after ${closingMillis / 1000.0} s, not waited for")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        /** How long a message whose calendar file couldn't be fetched waits before it is tried again. */
        const val RETRY_MILLIS = 10 * 60_000L
        /** How often the wait doubles for one that fails again: 10, 20, 40, 80, then 160 minutes. */
        const val MOST_DOUBLINGS = 4
        /** Failures in a row, nothing opened between, that end a pass. */
        const val DOWN = 4
        /** How long [close] waits for a pass under way: a file being fetched for it is interrupted, the store's reads are short. */
        const val CLOSING = 10_000L
    }
}
