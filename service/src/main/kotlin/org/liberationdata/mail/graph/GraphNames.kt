package org.liberationdata.mail.graph

import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.sync.NamesSource

/** Older mail's To and Cc from Graph ([org.liberationdata.mail.sync.NamesAgain]), each message asked for by itself. */
class GraphNames(private val graph: GraphClient) : NamesSource {
    override fun headers(messages: List<MailStore.Unnamed>) = messages.mapNotNull { m ->
        val n = try {
            graph.recipients(m.providerId)
        } catch (e: GraphException) {
            // Refused for good, as Gmail's 400 is.
            if (e.status != 400) throw e
            null
        }
        n?.let { m.providerId to GraphSync.recipients(it) }
    }.toMap()
}
