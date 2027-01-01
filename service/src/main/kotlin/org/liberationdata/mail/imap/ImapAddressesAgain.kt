package org.liberationdata.mail.imap

import org.liberationdata.mail.gmail.Misread
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.search.beside
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.sync.HeadersAgain
import org.liberationdata.mail.sync.NamesSource
import java.util.concurrent.BlockingQueue

/**
 * The addresses, names and subjects of mail stored before a header's UTF-8 was read as that over IMAP (#595), read again
 * (#599). They can't be put right from what is stored, as an address is made lower case. Asked for are only those that
 * look so ([Misread]) or have no sender: in recent mail, in any from or to such an address the suggestions have, and in what is opened.
 */
class ImapAddressesAgain(
    store: MailStore,
    account: String,
    private val source: NamesSource,
    opened: BlockingQueue<String>,
    log: (String) -> Unit = {},
    clock: () -> Long = System::currentTimeMillis,
    retryMillis: Long = 120_000,
    /** The bodies whose sender or subject changed: the search index has them by those ([org.liberationdata.mail.sync.ContentFetcher.searchedBy]). */
    private val searched: (List<BodyNode>) -> Unit = {},
    /** The index [searched] writes: an erase of it is waited for before the store's lock is taken (#815). */
    private val index: SearchIndex? = null,
) : HeadersAgain<Map<String, String>>(store, account, opened, log, clock, retryMillis) {
    override val what = "read the addresses of older mail again"

    override fun waiting(since: Long, limit: Int) = store.misread(account, since).take(limit)

    override fun waits(m: MessageNode) = m.misread()

    override fun read(m: MessageNode) = source.headers(listOf(MailStore.Unnamed(m.id, m.providerId, m.toEmails.orEmpty(), m.ccEmails.orEmpty())))[m.providerId]

    override fun beside(block: () -> Unit) = index.beside(store, block)

    override fun store(read: Map<String, Map<String, String>?>) = store.saveAddresses(account, read.mapNotNull { (id, h) -> h?.takeIf { it.isNotEmpty() }?.let { id to it } }.toMap(), searched)
}
