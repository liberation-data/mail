package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.MailStore

/**
 * Reads again what mail stored before Mail kept it calls those it went to (#104): the names in its To and Cc
 * ([org.liberationdata.mail.store.MessageNode.toNames]). At the end of a sync's round, once the new mail is in, newest
 * first and [perRound] at most, so new mail never waits long behind it; the rest in later rounds. Once every message
 * has them, a round costs nothing. The round's mail is in by then, so what goes wrong here is only logged, and tried
 * again in a later round: the round worked.
 */
class NamesAgain(private val store: MailStore, private val perRound: Int, private val batchSize: Int, private val log: (String) -> Unit = {}) {
    @Volatile private var done = false

    /**
     * One round's of [account], the same each time. [ask] gives the To and Cc headers (by lowercased name) of the messages it is given, by provider id;
     * one it leaves out is gone, or refused for good: stored as giving no names, so it isn't asked for again. [write]
     * runs what writes to the store, or throws once the sync is stopped. [looks] are told that the round worked before anything is asked for, so
     * Get new mail doesn't wait for the names; once they say another is due it ends after the batch it is at.
     */
    fun read(account: String, write: (() -> Unit) -> Unit, looks: Looks = Looks.NONE, ask: (List<MailStore.Unnamed>) -> Map<String, Map<String, String>>) {
        if (done || perRound <= 0) return
        val unnamed = store.unnamed(account, perRound)
        if (unnamed.isEmpty()) {
            done = true
            return
        }
        looks.worked()
        for (batch in unnamed.chunked(batchSize)) {
            val headers = try {
                batch.filter { it.to.isNotEmpty() || it.cc.isNotEmpty() }.let { if (it.isEmpty()) emptyMap() else ask(it) }
            } catch (e: SyncStoppedException) {
                throw e
            } catch (e: Exception) {
                // Stopped meanwhile, whatever that made of what it was at: this throws.
                write {}
                log("Couldn't read the names in older mail's To and Cc (${(e.cause ?: e).javaClass.simpleName}): trying again in a later round")
                return
            }
            val named = batch.map { m ->
                val h = headers[m.providerId].orEmpty()
                Triple(m, Mapping.names(m.to, h["to"]), Mapping.names(m.cc, h["cc"]))
            }
            write { store.saveNames(named) }
            if (looks.due()) return
        }
    }
}
