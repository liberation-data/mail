package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import java.util.concurrent.BlockingQueue

/**
 * Decides again whether mail stored before From was read strictly (#546) passed DMARC for its sender (#551). Until then
 * it counts as not having passed ([MessageNode.provenDomain]), so all mail goes by the same reading. From isn't kept as
 * written, so it is asked for ([headers]).
 */
class SendersAgain(
    store: MailStore,
    account: String,
    /** A message's From and Authentication-Results by its provider id, behind the sync's own requests; null when it is gone. */
    private val headers: (providerId: String) -> GmailMessage?,
    opened: BlockingQueue<String>,
    log: (String) -> Unit = {},
    clock: () -> Long = System::currentTimeMillis,
    retryMillis: Long = 120_000,
) : HeadersAgain<String>(store, account, opened, log, clock, retryMillis) {
    override val what = "check the sender of older mail again"

    override fun waiting(since: Long, limit: Int) = store.sendersToRead(account, since, limit)

    override fun waits(m: MessageNode) = m.senderToRead()

    /** The domain [m] passed for, From read strictly; null for none. */
    override fun read(m: MessageNode): String? {
        val got = try {
            headers(m.providerId)
        } catch (e: GmailException) {
            // Refused for good, as in SyncEngine.
            if (e.status != 400) throw e
            null
        }
        return got?.let { Mapping.dmarcDomain(account, it, m.fromEmail?.let { from -> Address(from, null) }) }
    }

    override fun store(read: Map<String, String?>) = store.saveSenders(read)
}
