package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Something of mail stored before Mail read it rightly, read again from its headers: for mail of the last [RECENT_MILLIS]
 * in the background, while the sync rests, as [NamesAgain] does ([run]); for any older when it is opened ([opened], [whenOpened]).
 */
abstract class HeadersAgain<T : Any>(
    protected val store: MailStore,
    protected val account: String,
    /** Messages (node ids) whose conversation was opened: [whenOpened] takes them. Not this run's own, as mail is opened before it is up. */
    private val opened: BlockingQueue<String>,
    private val log: (String) -> Unit,
    private val clock: () -> Long,
    private val retryMillis: Long,
) {
    /** What couldn't be done, for the log: "check the sender of older mail again". */
    protected abstract val what: String

    /** The newest [limit] messages waiting for it, from [since] on. */
    protected abstract fun waiting(since: Long, limit: Int): List<MessageNode>

    /** Whether [m], opened, waits for it. */
    protected abstract fun waits(m: MessageNode): Boolean

    /** What [m]'s headers say now; null for nothing, or gone. */
    protected abstract fun read(m: MessageNode): T?

    /** Stores what was [read], by node id: inside [MailStore.alone]. */
    protected abstract fun store(read: Map<String, T?>)

    /** [block], which takes the store's lock: once anything [store] would wait for with that lock held is over. */
    protected open fun beside(block: () -> Unit) = block()

    /** Recent mail, newest first. [stop] and [rest] as [NamesAgain.run]'s; one that fails twice is passed over until the next start. */
    fun run(stop: () -> Boolean, rest: () -> Unit) {
        val since = clock() - RECENT_MILLIS
        val passed = HashSet<String>()
        while (true) {
            rest()
            val left = waiting(since, SLICE + passed.size).map { it.id }.filter { it !in passed }
            if (left.isEmpty()) return
            // Some at once: each time some are stored, open windows are told.
            for (some in left.chunked(AT_ONCE)) {
                val failed = readNow(some, stop, rest, "trying again later")
                if (failed.isNotEmpty()) {
                    Thread.sleep(retryMillis)
                    readNow(failed, stop, rest, "passed over until Mail next starts")
                }
                // Those that failed, and one read and no different, aren't asked for again. Not the rest: [waiting] is asked for as many more.
                passed += runCatching { store.messages(some).filter(::waits).map { it.id } }.getOrDefault(some)
            }
        }
    }

    /**
     * Reads what is [opened], until [stop]: at once, and what fails again and again, ever longer after, or as soon as
     * something else opened could be read. What is left then goes back to [opened], for the account's next run.
     */
    fun whenOpened(stop: () -> Boolean) {
        val left = LinkedHashSet<String>()
        var wait = retryMillis
        try {
            while (!stop()) {
                val next = if (left.isEmpty()) opened.take() else opened.poll(wait, TimeUnit.MILLISECONDS)
                val ids = if (next == null) left.toList() else mutableListOf(next).also { opened.drainTo(it) }.distinct()
                left += ids
                var read = false
                // Some at once: a long conversation's first pictures don't wait for its last.
                for (some in ids.chunked(AT_ONCE)) {
                    val failed = readNow(some, stop, {}, "trying again later").toSet()
                    left.removeAll { it in some && it !in failed }
                    if (failed.size < some.size) read = true
                }
                wait = if (next == null) (wait * 2).coerceIn(retryMillis, MOST_WAIT) else if (read) 0 else retryMillis
            }
        } finally {
            opened += left
        }
    }

    /** Reads those of [ids] that wait for it, newest first, and stores them; gives those that failed: all that are left, once there is no answer at all. */
    private fun readNow(ids: Collection<String>, stop: () -> Boolean, rest: () -> Unit, then: String): List<String> = try {
        val asked = store.messages(ids).filter { it.account == account && waits(it) }.sortedByDescending { it.at }
        val read = HashMap<String, T?>()
        for (m in asked) {
            rest()
            try {
                read[m.id] = read(m)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                if (stop()) throw SyncStoppedException()
                failed(e, then)
                if (e !is GmailException) break
            }
        }
        save(read, stop)
        asked.map { it.id }.filter { it !in read }
    } catch (e: InterruptedException) {
        throw e
    } catch (e: SyncStoppedException) {
        throw e
    } catch (e: Exception) {
        // The store's, or the search index's.
        if (stop()) throw SyncStoppedException()
        failed(e, then)
        ids.toList()
    }

    private fun save(read: Map<String, T?>, stop: () -> Boolean) = beside {
        store.alone {
            if (stop()) throw SyncStoppedException()
            if (read.isNotEmpty()) store(read)
        }
    }

    private fun failed(e: Exception, then: String) = log("Couldn't $what (${(e.cause ?: e).javaClass.simpleName}): $then")

    companion object {
        const val RECENT_MILLIS = 90 * 24 * 3600_000L

        /** How many messages are looked for in the store at once. */
        private const val SLICE = 500

        /** How many are read before they are stored. */
        private const val AT_ONCE = 25

        /** The longest [whenOpened] waits before it tries again. */
        private const val MOST_WAIT = 3600_000L
    }
}
