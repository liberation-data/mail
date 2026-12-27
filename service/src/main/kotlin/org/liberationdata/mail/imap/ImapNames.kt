package org.liberationdata.mail.imap

import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.sync.NamesSource
import kotlin.concurrent.withLock

/** Older mail's To and Cc from an IMAP server ([org.liberationdata.mail.sync.NamesAgain]), in the folders kept open for bodies ([ImapConnection.withFolder]). */
class ImapNames(private val connection: ImapConnection, private val store: MailStore, private val account: String) : NamesSource {
    /** One FETCH's: opening a message in the same folder waits for no more. */
    override val atOnce = 25

    override fun headers(messages: List<MailStore.Unnamed>): Map<String, Map<String, String>> {
        val folders = store.folders(account).associate { it.role to it.name }
        val got = messages.mapNotNull { ImapFolders.parse(it.providerId) }.groupBy({ it.first to it.second }, { it.third }).flatMap { (at, uids) ->
            val (role, uidValidity) = at
            val name = folders[role.id] ?: return@flatMap emptyList()
            fun look(uids: List<Long>) = connection.withFolder(name, uids.size, what = "names", role = role) { f -> if (f.uidValidity == uidValidity) ImapSync.fetchHeaders(f, role, uidValidity, uids) else emptyList() }
            val found = look(uids)
            val ids = found.mapTo(HashSet()) { it.id }
            val missing = uids.filter { ImapFolders.providerId(role, uidValidity, it) !in ids }
            if (missing.isEmpty()) return@flatMap found
            // A folder kept open may not know mail moved to it since: opened afresh, as ImapContent does.
            connection.reopen(name)
            found + look(missing)
        }.associate { it.id to it.headers }
        // One not there may have been moved by a change that isn't stored yet: once it is, it goes by another provider
        // id, and isn't taken for gone ([MailStore.saveNames]).
        if (messages.any { it.providerId !in got }) connection.changing.withLock {}
        return got
    }
}
