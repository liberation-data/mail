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

/**
 * Counts guests' replies to events organised here as they arrive (#244), whatever the provider: a message's calendar
 * parts are stored with its body by the content fetch (Gmail's, IMAP's and Microsoft's alike), which tells the store's
 * listeners ([Changes.Kind.CONTENT]); the new parts of those threads' accounts are read then ([Organised.countReplies]),
 * on a thread of its own at low priority, [open] fetching a file that isn't on disk. [soon] at the start, for each
 * account: the pass over the parts an older Mail kept unread. A message whose file couldn't be had is tried again
 * [retryMillis] later, not sooner.
 */
class GuestReplies(
    store: MailStore,
    private val organised: Organised,
    private val open: (AttachmentNode) -> Path?,
    private val retryMillis: Long = RETRY_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = ::println,
) : AutoCloseable {
    @Volatile private var closed = false
    /** Accounts with a pass to come: one each, however many changes ask meanwhile. */
    private val due: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Messages whose files couldn't be had, and when each may be tried again. */
    private val waits = ConcurrentHashMap<String, Long>()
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
        var failed = false
        try {
            organised.countReplies(
                account,
                open = open,
                wait = { id -> waits[id]?.let { it > clock() } == true },
                failed = { id -> waits[id] = clock() + retryMillis; failed = true },
                stop = { closed },
            )
        } catch (e: Exception) {
            if (!closed) log("Guests' replies couldn't be read (${e.javaClass.simpleName}): read again with the next mail")
        }
        if (failed && !closed) runCatching { worker.schedule({ soon(account) }, retryMillis, TimeUnit.MILLISECONDS) }
        val now = clock()
        waits.values.removeIf { it <= now }
    }

    override fun close() {
        closed = true
        listening.close()
        worker.shutdownNow()
    }

    companion object {
        /** How long a message whose calendar file couldn't be fetched waits before it is tried again. */
        const val RETRY_MILLIS = 10 * 60_000L
    }
}
