package org.liberationdata.mail.gmail

import jakarta.mail.MessagingException
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.internet.ContentType
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimePart
import java.util.Locale

/*
 * A message's MIME tree as Jakarta Mail gives it, walked into what Mime.walk gives for Gmail: the text and HTML of
 * the body, and every file with its name, type and size. The rules for which part is which are Mime.kt's.
 *
 * Shared by IMAP (ImapContent) and Microsoft Graph (GraphContent, where it reads the message's MIME). On an IMAP message the
 * tree is the server's BODYSTRUCTURE, and each part's data is fetched only when it is read:
 * the text parts are read here, the files are left on the server until they are wanted (the 14-day preload, or when
 * opened) and then fetched by their part ([download]). Part ids are Gmail's shape: "" for a message of one part,
 * "0", "1", "1.0"… for the children of multiparts, in order.
 */
object MimeParts {

    fun walk(root: Part): MessageContent {
        val texts = mutableListOf<String>()
        val htmls = mutableListOf<String>()
        val files = mutableListOf<MimeAttachment>()

        var apart = false

        fun visit(part: Part, id: String, besideHtml: Boolean) {
            val mime = baseType(part)
            if (mime.startsWith("multipart/")) {
                val mp = part.content as? Multipart ?: return
                val alternatives = mime == "multipart/alternative" && hasHtml(part)
                for (i in 0 until mp.count) visit(mp.getBodyPart(i), if (id.isEmpty()) "$i" else "$id.$i", alternatives)
                return
            }
            val disposition = runCatching { part.disposition }.getOrNull()?.lowercase(Locale.ROOT)
            val name = runCatching { part.fileName }.getOrNull()?.let { Mime.fileName(it, null, null) }
            val isText = mime == "text/plain" || mime == "text/html"
            if (isText && disposition != Part.ATTACHMENT && name == null) {
                val data = bytes(part)
                if (Mime.isApart(mime, besideHtml, data)) apart = true
                (if (mime == "text/html") htmls else texts) += Mime.bodyText(data, mime == "text/html", runCatching { part.contentType }.getOrNull())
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
        visit(root, "", false)
        val html = htmls.takeIf { it.isNotEmpty() }?.joinToString("\n")
        return MessageContent(
            text = texts.takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
            html = html,
            attachments = Mime.markInline(files, html),
            textApart = apart && html != null,
        )
    }

    private fun hasHtml(part: Part): Boolean {
        val mime = baseType(part)
        val mp = (if (mime.startsWith("multipart/")) part.content as? Multipart else null) ?: return mime == "text/html"
        return (0 until mp.count).any { hasHtml(mp.getBodyPart(it)) }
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

    /**
     * A part's data, its transfer encoding undone; the raw data where the encoding is unknown. Read [PIECE] bytes at a time,
     * [between] run after each: what it throws ends the read.
     */
    fun bytes(part: Part, between: () -> Unit = {}): ByteArray {
        val input = try {
            part.inputStream
        } catch (e: MessagingException) {
            when (part) {
                is MimeBodyPart -> runCatching { part.rawInputStream }.getOrNull()
                is MimeMessage -> runCatching { part.rawInputStream }.getOrNull()
                else -> null
            } ?: throw e
        }
        return input.use { read(it, between) }
    }

    /** All of [input], [PIECE] bytes at a time, [between] run after each. */
    internal fun read(input: java.io.InputStream, between: () -> Unit): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val piece = ByteArray(PIECE)
        while (true) {
            val n = input.readNBytes(piece, 0, PIECE)
            if (n > 0) out.write(piece, 0, n)
            if (n < PIECE) return out.toByteArray()
            between()
        }
    }

    /** As much as Angus fetches of a part at once (mail.imap.fetchsize's default). */
    const val PIECE = 16 * 1024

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
