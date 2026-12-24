package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import java.util.concurrent.LinkedBlockingQueue

/**
 * Decides again whether mail stored before From was read strictly (#546) passed DMARC for its sender (#551), so that
 * all mail goes by the same reading. From isn't kept as written, so it is asked for ([headers]): for mail of the last
 * [RECENT_MILLIS] in the background, while the sync rests, as [NamesAgain] does. Older mail no longer counts as passed
 * until it is opened ([opened]), and is asked about then ([whenOpened]). What can't be read is passed over: until the
 * next start, or until it is opened again.
 */
class SendersAgain(
    private val store: MailStore,
    private val account: String,
    /** A message's From and Authentication-Results by its provider id, behind the sync's own requests; null when it is gone. */
    private val headers: (providerId: String) -> GmailMessage?,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val retryMillis: Long = 120_000,
) {
    private val waiting = LinkedBlockingQueue<Collection<String>>()

    /** All that is stored. [stop] and [rest] as [NamesAgain.run]'s. */
    fun run(stop: () -> Boolean, rest: () -> Unit) {
        val since = clock() - RECENT_MILLIS
        while (true) {
            val some = store.alone {
                if (stop()) throw SyncStoppedException()
                store.putOffSenders(account, since, SLICE)
            }
            if (some == 0) break
        }
        val passed = HashSet<String>()
        while (true) {
            rest()
            val left = store.sendersToRead(account, SLICE + passed.size).filter { it.id !in passed }
            if (left.isEmpty()) return
            for (m in left) {
                val done = triedTwice(stop, rest, retryMillis, { e, again -> failed(e, if (again) "trying again later" else "passed over until Mail next starts") }) { read(m, stop) }
                if (!done) passed += m.id
            }
        }
    }

    /** Messages (node ids) are shown: those put off are read soon, on the thread [whenOpened] has. */
    fun opened(ids: Collection<String>) {
        if (ids.isNotEmpty()) waiting += ids
    }

    /** Reads what is [opened], until [stop]. */
    fun whenOpened(stop: () -> Boolean) {
        while (!stop()) {
            for (m in store.messages(waiting.take()).filter { it.account == account && it.senderRead == MessageNode.SENDER_LATER }) {
                try {
                    read(m, stop)
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    if (stop()) throw SyncStoppedException()
                    failed(e, "tried when it is next opened")
                    break
                }
            }
        }
    }

    private fun read(m: MessageNode, stop: () -> Boolean) {
        val got = try {
            headers(m.providerId)
        } catch (e: GmailException) {
            // Refused for good, as in SyncEngine.
            if (e.status != 400) throw e
            null
        }
        val domain = got?.let { Mapping.dmarcDomain(account, it, m.fromEmail?.let { from -> Address(from, null) }) }
        store.alone {
            if (stop()) throw SyncStoppedException()
            store.saveSender(m.id, domain)
        }
    }

    private fun failed(e: Exception, then: String) = log("Couldn't check the sender of older mail again (${(e.cause ?: e).javaClass.simpleName}): $then")

    companion object {
        const val RECENT_MILLIS = 90 * 24 * 3600_000L

        /** How many messages are looked for in the store at once. */
        private const val SLICE = 500
    }
}
