package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.MailStore

/**
 * Reads again what mail stored before Mail kept it calls those it went to (#104): the names in its To and Cc
 * ([org.liberationdata.mail.store.MessageNode.toNames]). At the end of a sync's round, once the new mail is in, newest
 * first and [perRound] at most, so new mail never waits long behind it; the rest in later rounds. Once every message
 * has them, a round costs nothing.
 */
class NamesAgain(private val store: MailStore, private val perRound: Int, private val batchSize: Int) {
    @Volatile private var done = false

    /**
     * One round's of [account], the same each time. [ask] gives the To and Cc headers (by lowercased name) of the messages it is given, by provider id;
     * one it leaves out is gone, or refused for good: stored as giving no names, so it isn't asked for again. [write]
     * runs what writes to the store, or throws once the sync is stopped.
     */
    fun read(account: String, write: (() -> Unit) -> Unit, ask: (List<MailStore.Unnamed>) -> Map<String, Map<String, String>>) {
        if (done || perRound <= 0) return
        val unnamed = store.unnamed(account, perRound)
        if (unnamed.isEmpty()) {
            done = true
            return
        }
        for (batch in unnamed.chunked(batchSize)) {
            val headers = batch.filter { it.to.isNotEmpty() || it.cc.isNotEmpty() }.let { if (it.isEmpty()) emptyMap() else ask(it) }
            val named = batch.map { m ->
                val h = headers[m.providerId].orEmpty()
                Triple(m, Mapping.names(m.to, h["to"]), Mapping.names(m.cc, h["cc"]))
            }
            write { store.saveNames(named) }
        }
    }
}
