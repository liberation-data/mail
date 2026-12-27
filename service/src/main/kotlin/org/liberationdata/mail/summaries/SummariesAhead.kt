package org.liberationdata.mail.summaries

import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.PageCursor
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.ThreadNode
import org.liberationdata.mail.store.conversationOf

/**
 * Has long conversations summarised before they are opened (#659): the newest first, one at a time, of the last [DAYS]
 * days, and only while [Summaries.idle]. A conversation is looked at once, and again when it has changed. Nothing in the
 * first minutes after Mail starts. Fornax4j doesn't say yet whether something else uses the GPU, or that the computer
 * runs on its battery (fornax4j#975): until it does, there is only the priority these go at, and a pause after each.
 */
class SummariesAhead(
    private val store: MailStore,
    private val summaries: Summaries,
    /** The accounts shown, and the reader's own addresses in them. */
    private val shown: () -> Set<String>,
    private val mine: (Set<String>) -> Set<String>,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val startMillis: Long = 300_000,
    /** Between one written and the next. */
    private val restMillis: Long = 10_000,
    /** Between looks with nothing to do, or no server for it. */
    private val idleMillis: Long = 300_000,
) : AutoCloseable {
    /** Conversations that need nothing, as they were then. */
    private val seen = HashMap<String, Any>()
    @Volatile private var stopping = false
    private val thread = Thread.ofPlatform().daemon().name("summaries-ahead").priority(Thread.MIN_PRIORITY).unstarted {
        try {
            Thread.sleep(startMillis)
            while (!stopping) {
                val begun = runCatching { next() }.onFailure {
                    if (it is InterruptedException) throw it
                    log("Preparing summaries stopped for now: ${it.javaClass.simpleName}")
                }.getOrDefault(false)
                while (begun && !summaries.idle() && !summaries.refused && !stopping) Thread.sleep(minOf(1_000, restMillis))
                Thread.sleep(if (begun && !summaries.refused) restMillis else idleMillis)
            }
        } catch (_: InterruptedException) {
        }
    }

    fun start(): SummariesAhead = apply { thread.start() }

    /** Has the newest conversation that needs a summary given one; false when none does, or none can be written now. */
    internal fun next(): Boolean {
        if (!summaries.idle()) return false
        val shown = shown()
        val mine = mine(shown)
        val found = conversations(shown)
        seen.keys.retainAll(found.mapTo(HashSet()) { it.conversationOf })
        for (t in found) {
            if (stopping) return false
            val now = listOf(t.id, t.lastAt, t.messageCount, shown)
            if (seen[t.conversationOf] == now) continue
            when (summaries.prepare(t, shown, mine)) {
                Summaries.Prepared.BEGUN -> return true
                Summaries.Prepared.NOTHING -> seen[t.conversationOf] = now
                Summaries.Prepared.LATER -> if (!summaries.idle()) return false
            }
        }
        return false
    }

    /** One thread, its newest, of each conversation that may be long, newest first. */
    private fun conversations(shown: Set<String>): List<ThreadNode> {
        val since = clock() - DAYS * 86_400_000L
        return shown.flatMap { account -> PLACES.flatMap { recent(account, it, since) } }
            .filter { it.quiet == null && ((it.messageCount ?: 0) >= Summaries.MESSAGES || it.inConversation == true) }
            .sortedWith(compareByDescending<ThreadNode> { it.lastAt ?: 0 }.thenBy { it.id })
            .distinctBy { it.conversationOf }
    }

    private fun recent(account: String, place: Place, since: Long): List<ThreadNode> {
        val out = ArrayList<ThreadNode>()
        var after: PageCursor? = null
        while (!stopping) {
            val page = store.threads(account, place, PAGE, after)
            out += page.takeWhile { (it.lastAt ?: 0) >= since }
            val last = page.lastOrNull() ?: break
            if (page.size < PAGE || (last.lastAt ?: 0) < since) break
            after = PageCursor(last.lastAt ?: 0, last.id)
        }
        return out
    }

    override fun close() {
        stopping = true
        thread.interrupt()
        if (thread.isAlive) thread.join(2_000)
    }

    companion object {
        /** How far back conversations are prepared: older ones have their summary written when they are opened. */
        const val DAYS = 90
        private const val PAGE = 200
        private val PLACES = listOf(Place.INBOX, Place.ARCHIVE, Place.SENT)
    }
}
