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
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.sync.ContentSource
import java.util.Locale
import kotlin.concurrent.withLock

/*
 * A message's MIME tree as Jakarta Mail gives it, walked into what Mime.walk gives for Gmail: the text and HTML of
 * the body, and every file with its name, type and size. The rules for which part is which are Mime.kt's.
 *
 * On an IMAP message the tree is the server's BODYSTRUCTURE, and each part's data is fetched only when it is read:
 * the text parts are read here, the files are left on the server until they are wanted (the 14-day preload, or when
 * opened) and then fetched by their part ([download]). Part ids are Gmail's shape: "" for a message of one part,
 * "0", "1", "1.0"… for the children of multiparts, in order.
 */
object MimeParts {

    fun walk(root: Part): MessageContent {
        val texts = mutableListOf<String>()
        val htmls = mutableListOf<String>()
        val files = mutableListOf<MimeAttachment>()

        fun visit(part: Part, id: String) {
            val mime = baseType(part)
            if (mime.startsWith("multipart/")) {
                val mp = part.content as? Multipart ?: return
                for (i in 0 until mp.count) visit(mp.getBodyPart(i), if (id.isEmpty()) "$i" else "$id.$i")
                return
            }
            val disposition = runCatching { part.disposition }.getOrNull()?.lowercase(Locale.ROOT)
            val name = runCatching { part.fileName }.getOrNull()?.let { Mime.fileName(it, null, null) }
            val isText = mime == "text/plain" || mime == "text/html"
            if (isText && disposition != Part.ATTACHMENT && name == null) {
                val charset = runCatching { ContentType(part.contentType).getParameter("charset") }.getOrNull()
                (if (mime == "text/html") htmls else texts) += Mime.decodeText(bytes(part), charset)
                return
            }
            val contentId = (part as? MimePart)?.let { runCatching { it.contentID }.getOrNull() }
                ?.trim()?.removePrefix("<")?.removeSuffix(">")?.takeIf { it.isNotBlank() }
            files += MimeAttachment(
                partId = id,
                name = name ?: Mime.defaultName(mime),
                mimeType = mime.ifBlank { "application/octet-stream" },
                size = size(part),
                attachmentId = id,
                data = null,
                contentId = contentId,
                inline = false,
            )
        }
        visit(root, "")
        val html = htmls.takeIf { it.isNotEmpty() }?.joinToString("\n")
        return MessageContent(
            text = texts.takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
            html = html,
            attachments = Mime.markInline(files, html),
        )
    }

    /** The part [partId] names in [root]'s tree (as [walk] numbers them), or null. */
    fun find(root: Part, partId: String): Part? {
        var part = root
        if (partId.isEmpty()) return part
        for (step in partId.split('.')) {
            val i = step.toIntOrNull() ?: return null
            if (!baseType(part).startsWith("multipart/")) return null
            val mp = part.content as? Multipart ?: return null
            if (i !in 0 until mp.count) return null
            part = mp.getBodyPart(i)
        }
        return part
    }

    /** A part's data, its transfer encoding undone; the raw data where the encoding is unknown. */
    fun bytes(part: Part): ByteArray = try {
        part.inputStream.use { it.readAllBytes() }
    } catch (e: MessagingException) {
        val raw = when (part) {
            is MimeBodyPart -> runCatching { part.rawInputStream }.getOrNull()
            is MimeMessage -> runCatching { part.rawInputStream }.getOrNull()
            else -> null
        }
        raw?.use { it.readAllBytes() } ?: throw e
    }

    private fun baseType(part: Part): String =
        runCatching { ContentType(part.contentType).baseType }.getOrNull()?.lowercase(Locale.ROOT) ?: "text/plain"

    /**
     * The decoded size, near enough: the server gives the encoded one. Base64 is a third larger, in lines of 76
     * characters and a line break, so each 78 bytes hold 57.
     */
    private fun size(part: Part): Long {
        val raw = runCatching { part.size }.getOrDefault(-1).toLong()
        if (raw < 0) return 0
        val encoding = (part as? MimePart)?.let { runCatching { it.encoding }.getOrNull() }?.lowercase(Locale.ROOT)
        return if (encoding == "base64") raw * 57 / 78 else raw
    }
}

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
        val folder = store.imapFolders(account).firstOrNull { it.role == role.id }?.name ?: return null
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

    override fun fetch(m: MessageNode, urgent: Boolean): MessageContent? = onMessage(m) { MimeParts.walk(it) }

    override fun download(m: MessageNode, a: AttachmentNode, urgent: Boolean): ByteArray? =
        onMessage(m) { msg -> MimeParts.find(msg, a.partId ?: return@onMessage null)?.let(MimeParts::bytes) }
}
