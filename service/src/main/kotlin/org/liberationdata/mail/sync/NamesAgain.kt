package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.MailStore

/** Where [NamesAgain] reads older mail's To and Cc: Gmail ([GmailNames]), an IMAP server, Microsoft Graph. */
interface NamesSource {
    /** How many messages are asked about at once: what a sync round that begins meanwhile may find on its way. */
    val atOnce: Int get() = 1

    /**
     * The To and Cc headers (by lowercased name) of [messages], by provider id, read-only and behind the sync's own
     * requests. One left out is gone, or refused for good.
     */
    fun headers(messages: List<MailStore.Unnamed>): Map<String, Map<String, String>>
}

/** Gmail's: a metadata fetch each. */
class GmailNames(private val gmail: GmailClient) : NamesSource {
    override fun headers(messages: List<MailStore.Unnamed>) = messages.mapNotNull { m ->
        val got = try {
            gmail.recipientHeaders(m.providerId)
        } catch (e: GmailException) {
            // Refused for good, as in SyncEngine.
            if (e.status != 400) throw e
            null
        }
        got?.let { m.providerId to it.headers }
    }.toMap()
}

/**
 * Reads again what mail stored before Mail kept it calls those it went to (#104): the names in its To and Cc
 * ([org.liberationdata.mail.store.MessageNode.toNames]), newest first. On a thread of its own beside the sync, never in
 * its rounds, and only while the sync rests between two: new mail never comes later for it (#376). Once every message
 * has them it ends, at one look at the store a start. What can't be read, or stored, is tried again after [retryMillis], and then
 * passed over until the next start, so one message never keeps the rest waiting.
 */
class NamesAgain(
    private val store: MailStore,
    private val account: String,
    private val source: NamesSource,
    private val log: (String) -> Unit = {},
    private val retryMillis: Long = 120_000,
) {
    /**
     * Reads them all. [rest] comes back once the sync rests, and is waited in before each question; it throws once
     * [stop] says so (signed out of), after which nothing is written.
     */
    fun run(stop: () -> Boolean, rest: () -> Unit) {
        val passed = HashSet<String>()
        fun tried(work: () -> Unit) = triedTwice(stop, rest, retryMillis, { e, again ->
            log("Couldn't read the names in older mail's To and Cc (${(e.cause ?: e).javaClass.simpleName}): ${if (again) "trying again later" else "passed over until Mail next starts"}")
        }, work)
        while (true) {
            rest()
            val unnamed = store.unnamed(account, SLICE + passed.size).filter { it.id !in passed }
            if (unnamed.isEmpty()) return
            // Those that went to nobody have nothing to ask about.
            val (some, none) = unnamed.partition { it.to.isNotEmpty() || it.cc.isNotEmpty() }
            if (none.isNotEmpty() && !tried { save(none.map { Triple(it, emptyList(), emptyList()) }, stop) }) none.mapTo(passed) { it.id }
            for (batch in some.chunked(source.atOnce)) {
                val done = tried {
                    val headers = source.headers(batch)
                    save(batch.map { m ->
                        val h = headers[m.providerId].orEmpty()
                        Triple(m, Mapping.names(m.to, h["to"]), Mapping.names(m.cc, h["cc"]))
                    }, stop)
                }
                if (!done) batch.mapTo(passed) { it.id }
            }
        }
    }

    private fun save(named: List<Triple<MailStore.Unnamed, List<String>, List<String>>>, stop: () -> Boolean) = store.alone {
        if (stop()) throw SyncStoppedException()
        store.saveNames(named)
    }

    private companion object {
        /** How many messages are looked for in the store at once. */
        const val SLICE = 1000
    }
}

/**
 * [work] on older mail, tried again after [retryMillis] if it fails, [rest] waited in before each try; whether it was
 * done. [failed] is told of each failure, and whether it is tried again.
 */
internal fun triedTwice(stop: () -> Boolean, rest: () -> Unit, retryMillis: Long, failed: (Exception, again: Boolean) -> Unit, work: () -> Unit): Boolean {
    for (again in listOf(true, false)) {
        if (!again) Thread.sleep(retryMillis)
        rest()
        try {
            work()
            return true
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            // Whatever stopping it made of what it was at.
            if (stop()) throw SyncStoppedException()
            failed(e, again)
        }
    }
    return false
}
