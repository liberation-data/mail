package org.liberationdata.mail.imap

import jakarta.mail.MessagingException
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.internet.ContentType
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimePart
import org.eclipse.angus.mail.imap.IMAPMessage
import org.liberationdata.mail.gmail.MessageContent
import org.liberationdata.mail.gmail.Mime
import org.liberationdata.mail.gmail.MimeAttachment
import org.liberationdata.mail.gmail.MimeParts
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.sync.ContentSource
import java.util.Locale
import kotlin.concurrent.withLock

/**
 * Bodies and files from an IMAP server, read-only: the message by its UID in its folder (opened with EXAMINE, read
 * with PEEK, so nothing is marked read), its text parts read, its files fetched when wanted. A message whose folder
 * has changed its UIDVALIDITY, or that is gone (and not moved by Mail meanwhile), gives nothing; the next sync drops it.
 */
class ImapContent(
    private val connection: ImapConnection,
    private val store: MailStore,
    private val account: String,
) : ContentSource {

    /**
     * [block] on [m] where the server has it. Not found where [m] says, it may have been moved by a change
     * ([ImapChanges]) since it was read from the store: read again once the change is stored (under its lock), and
     * tried at its new place, so a moved message is never marked bodyless for good.
     */
    private fun <T> onMessage(m: MessageNode, block: (IMAPMessage) -> T): T? =
        at(m, block) ?: connection.changing.withLock { store.messages(listOf(m.id)).firstOrNull() }
            ?.takeIf { it.providerId != m.providerId }?.let { at(it, block) }

    private fun <T> at(m: MessageNode, block: (IMAPMessage) -> T): T? {
        val (role, uidValidity, uid) = ImapFolders.parse(m.providerId) ?: return null
        val folder = store.folders(account).firstOrNull { it.role == role.id }?.name ?: return null
        fun look(): T? = connection.withFolder(folder) { f ->
            if (f.uidValidity != uidValidity) return@withFolder null
            val msg = f.getMessageByUID(uid) as? IMAPMessage ?: return@withFolder null
            if (msg.isExpunged) null else block(msg)
        }
        // A folder kept open may not know mail that came since it was opened (a server need not say until asked, and
        // Zoho doesn't; asking with a NOOP is skipped by Angus right after another command). Not found, the folder is
        // opened afresh, which reads what it holds now, and the message looked for once more.
        return look() ?: run {
            connection.reopen(folder)
            look()
        }
    }

    override fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent? = onMessage(m) { MimeParts.walk(it) }

    override fun download(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray? =
        onMessage(m) { msg -> MimeParts.find(msg, a.partId ?: return@onMessage null)?.let(MimeParts::bytes) }
}
