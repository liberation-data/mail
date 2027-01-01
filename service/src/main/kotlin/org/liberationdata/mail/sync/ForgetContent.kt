package org.liberationdata.mail.sync

import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.search.beside
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore

/** Deleted messages' kept files and search entries gone too, for every account's sync and drafts. */
class ForgetContent(private val store: MailStore, private val files: ContentFiles, private val index: SearchIndex?) : ForgetMessages {
    override fun invoke(messageIds: Collection<String>, files: List<String>) {
        this.files.delete(files)
        index?.removeMessages(messageIds)
    }

    override fun <T> beside(block: () -> T): T = index.beside(store, block)
}
