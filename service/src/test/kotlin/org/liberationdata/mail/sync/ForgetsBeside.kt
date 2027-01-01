package org.liberationdata.mail.sync

import org.liberationdata.mail.store.MailStore

/**
 * What a sync and the drafts' uploader hand deleted messages to, as Accounts' does: one handed any with the store's lock
 * held must have waited for an erase of the search index before it took that ([ForgetMessages.beside]), or the window's
 * writes wait for the erase too (#815). An error, not an exception: none of them takes it for a server's.
 */
class ForgetsBeside(private val store: MailStore, private val forget: ForgetMessages = ForgetMessages { _, _ -> }) : ForgetMessages {
    private val beside = ThreadLocal.withInitial { false }

    override fun invoke(messageIds: Collection<String>, files: List<String>) {
        if (store.holdsLock() && !beside.get()) throw AssertionError("messages are deleted with the store's lock held, which would wait for an erase of the search index")
        forget(messageIds, files)
    }

    override fun <T> beside(block: () -> T): T {
        if (store.holdsLock() || beside.get()) return block()
        beside.set(true)
        try {
            return block()
        } finally {
            beside.set(false)
        }
    }
}
