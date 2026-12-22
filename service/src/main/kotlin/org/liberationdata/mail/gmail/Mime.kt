package org.liberationdata.mail.gmail

import com.fasterxml.jackson.databind.JsonNode
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale

/*
 * A message's MIME tree as Gmail's format=full gives it (`payload`: partId, mimeType, filename, headers, body
 * {attachmentId, size, data}, parts), walked into what the reader and the store need: the text and HTML of the body,
 * and every attachment with its name and size.
 *
 * Which part is which, as mail clients read it:
 *  - a multipart's children are walked in order; in a multipart/alternative the text/plain and text/html are the same
 *    body twice, and both are kept (HTML to read, text to search);
 *  - a text/plain or text/html part that is not `Content-Disposition: attachment` and has no file name is body;
 *    several of them (Apple Mail's text, picture, text) are joined in order;
 *  - any other leaf with data (an attachmentId) or a file name is an attachment. One the HTML shows by its Content-ID
 *    (`<img src="cid:…">`) is inline; one with `Content-Disposition: inline` that no HTML points at is listed as a file.
 *
 * File names: Gmail gives `filename` decoded, usually. Where it is empty the headers are read: Content-Disposition's
 * `filename`, RFC 2231's `filename*=UTF-8''…` and its continuations (`filename*0*=`, `filename*1*=`), then
 * Content-Type's `name`; RFC 2047 encoded words (`=?UTF-8?B?…?=`) in any of them are decoded.
 */

/** A file on a message, before it is stored. */
data class MimeAttachment(
    val partId: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    /** Gmail's id to fetch the file by; null when the data came in the message (small parts). */
    val attachmentId: String?,
    /** The data, when Gmail sent it in the message. */
    val data: ByteArray?,
    val contentId: String?,
    /** Shown in the body by its Content-ID, rather than listed. */
    val inline: Boolean,
)

/** A body part whose data Gmail left out (a large one), to fetch by its attachmentId. */
data class PendingText(val partId: String, val html: Boolean, val attachmentId: String, val contentType: String?)

data class MessageContent(
    val text: String?,
    val html: String?,
    val attachments: List<MimeAttachment>,
    val pending: List<PendingText> = emptyList(),
    /** It has HTML, and besides, plain text that is no other form of it (not in a multipart/alternative with HTML): a footer, say. Only in [text]. */
    val textApart: Boolean = false,
)

object Mime {

    /** Walks [payload] (format=full's `payload`). */
    fun walk(payload: JsonNode): MessageContent {
        val texts = mutableListOf<String>()
        val htmls = mutableListOf<String>()
        val files = mutableListOf<MimeAttachment>()
        val pending = mutableListOf<PendingText>()
        var apart = false

        fun visit(part: JsonNode, besideHtml: Boolean) {
            val mime = part.path("mimeType").asText("").lowercase(Locale.ROOT)
            val children = part.path("parts")
            if (mime.startsWith("multipart/") || (children.isArray && children.size() > 0 && part.path("body").path("attachmentId").isMissingNode)) {
                val alternatives = mime == "multipart/alternative" && children.any(::hasHtml)
                for (c in children) visit(c, alternatives)
                return
            }
            val headers = headersOf(part)
            val disposition = headers["content-disposition"]
            val dispositionType = disposition?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            val name = fileName(part.path("filename").asText(""), disposition, headers["content-type"])
            val body = part.path("body")
            val attachmentId = body.path("attachmentId").asText(null)
            val data = body.path("data").asText(null)?.let(::decodeBase64Url)
            val isText = mime == "text/plain" || mime == "text/html"
            if (isText && dispositionType != "attachment" && name == null) {
                if ((data != null || attachmentId != null) && isApart(mime, besideHtml, data)) apart = true
                val contentType = headers["content-type"]
                when {
                    data != null -> (if (mime == "text/html") htmls else texts) += bodyText(data, mime == "text/html", contentType)
                    attachmentId != null -> pending += PendingText(part.path("partId").asText(""), mime == "text/html", attachmentId, contentType)
                }
                return
            }
            if (attachmentId == null && data == null && name == null) return
            val contentId = headers["content-id"]?.trim()?.removePrefix("<")?.removeSuffix(">")?.takeIf { it.isNotBlank() }
            files += MimeAttachment(
                partId = part.path("partId").asText(""),
                name = name ?: defaultName(mime),
                mimeType = mime.ifBlank { "application/octet-stream" },
                size = body.path("size").asLong(data?.size?.toLong() ?: 0),
                attachmentId = attachmentId,
                data = if (attachmentId == null) data else null,
                contentId = contentId,
                inline = false,
            )
        }
        visit(payload, false)
        val html = htmls.takeIf { it.isNotEmpty() }?.joinToString("\n")
        return MessageContent(
            text = texts.takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
            html = html,
            attachments = markInline(files, html),
            pending = pending,
            textApart = apart && (html != null || pending.any { it.html }),
        )
    }

    private fun hasHtml(part: JsonNode): Boolean = part.path("mimeType").asText("").equals("text/html", ignoreCase = true) || part.path("parts").any(::hasHtml)

    /**
     * Whether a text part of type [mime] is words of its own, were there HTML too ([MessageContent.textApart]). [besideHtml]:
     * it is in a multipart/alternative that has HTML, so is another form of that; [data] null: not come yet.
     */
    fun isApart(mime: String, besideHtml: Boolean, data: ByteArray?): Boolean =
        mime == "text/plain" && !besideHtml && data?.toString(Charsets.ISO_8859_1)?.isBlank() != true

    /** An attachment the HTML shows by `cid:` is inline: it is in the body, not a file to list. */
    fun markInline(files: List<MimeAttachment>, html: String?): List<MimeAttachment> {
        if (html == null) return files
        val lower = html.lowercase(Locale.ROOT)
        return files.map { f -> if (f.contentId != null && "cid:${f.contentId.lowercase(Locale.ROOT)}" in lower) f.copy(inline = true) else f }
    }

    private fun headersOf(part: JsonNode): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (h in part.path("headers")) out.putIfAbsent(h.path("name").asText().lowercase(Locale.ROOT), h.path("value").asText())
        return out
    }

    internal fun defaultName(mime: String): String = when {
        mime.startsWith("image/") -> "image." + mime.substringAfter('/').substringBefore('+').ifBlank { "img" }
        mime == "message/rfc822" -> "message.eml"
        mime == "text/calendar" -> "invite.ics"
        else -> "attachment"
    }

    /** The file name: Gmail's, else the headers' (RFC 2231, then Content-Type's name), decoded; null for none. */
    fun fileName(gmail: String, disposition: String?, contentType: String?): String? {
        val raw = gmail.takeIf { it.isNotBlank() } ?: param(disposition, "filename") ?: param(contentType, "name") ?: return null
        return clean(Headers.decodeWords(raw))
    }

    /** No path, no control characters: a name to show, never to build a path from. */
    private fun clean(name: String): String? =
        name.replace(Regex("[\\p{Cntrl}]"), "").substringAfterLast('/').substringAfterLast('\\').trim().ifBlank { null }

    /**
     * A parameter of a structured header (`attachment; filename="a b.pdf"`), with RFC 2231's extended (`name*=`)
     * and continued (`name*0=`, `name*1*=`) forms joined and percent-decoded in their charset.
     */
    fun param(header: String?, name: String): String? {
        if (header == null) return null
        val params = params(header)
        val key = name.lowercase(Locale.ROOT)
        params[key]?.let { return it.value }
        params["$key*"]?.let { return decode2231(it.value, extended = true, charset = null).second }
        // Continuations: name*0, name*1*, … in order; the first may carry the charset.
        val parts = params.filterKeys { it.startsWith("$key*") && it.removePrefix("$key*").removeSuffix("*").toIntOrNull() != null }
            .entries.sortedBy { it.key.removePrefix("$key*").removeSuffix("*").toInt() }
        if (parts.isEmpty()) return null
        var charset: Charset? = null
        val sb = StringBuilder()
        for ((i, e) in parts.withIndex()) {
            val extended = e.key.endsWith("*") && e.key.count { it == '*' } == 2
            val (cs, text) = decode2231(e.value.value, extended, if (i == 0) null else charset ?: StandardCharsets.UTF_8, first = i == 0)
            if (i == 0) charset = cs
            sb.append(text)
        }
        return sb.toString()
    }

    private data class Param(val value: String, val quoted: Boolean)

    /** `type; a=1; b="x;y"` to its parameters, keys lowercased, quotes and backslash escapes taken off. */
    private fun params(header: String): Map<String, Param> {
        val out = LinkedHashMap<String, Param>()
        var i = header.indexOf(';').takeIf { it >= 0 } ?: return out
        while (i < header.length) {
            i++
            while (i < header.length && header[i].isWhitespace()) i++
            val eq = header.indexOf('=', i)
            if (eq < 0) break
            val key = header.substring(i, eq).trim().lowercase(Locale.ROOT)
            i = eq + 1
            while (i < header.length && header[i].isWhitespace()) i++
            val sb = StringBuilder()
            val quoted = i < header.length && header[i] == '"'
            if (quoted) {
                i++
                while (i < header.length && header[i] != '"') {
                    if (header[i] == '\\' && i + 1 < header.length) i++
                    sb.append(header[i]); i++
                }
                i++
                while (i < header.length && header[i] != ';') i++
            } else {
                while (i < header.length && header[i] != ';') { sb.append(header[i]); i++ }
            }
            if (key.isNotEmpty()) out.putIfAbsent(key, Param(if (quoted) sb.toString() else sb.toString().trim(), quoted))
        }
        return out
    }

    /**
     * One RFC 2231 value: an extended one is `charset'language'percent-encoded` (the first of a continuation) or
     * percent-encoded alone (the rest). Returns the charset, and the text.
     */
    private fun decode2231(value: String, extended: Boolean, charset: Charset?, first: Boolean = true): Pair<Charset?, String> {
        if (!extended) return charset to value
        var cs = charset
        var text = value
        if (first) {
            val parts = value.split('\'', limit = 3)
            if (parts.size == 3) {
                cs = runCatching { Charset.forName(parts[0]) }.getOrNull() ?: StandardCharsets.UTF_8
                text = parts[2]
            }
        }
        return cs to percentDecode(text, cs ?: StandardCharsets.UTF_8)
    }

    private fun percentDecode(s: String, cs: Charset): String {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length && s.substring(i + 1, i + 3).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                out.write(s.substring(i + 1, i + 3).toInt(16)); i += 3
            } else {
                out.write(c.toString().toByteArray(cs)); i++
            }
        }
        return String(out.toByteArray(), cs)
    }

    fun decodeBase64Url(s: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(s.replace("=", "").trim()) }
        .recoverCatching { Base64.getMimeDecoder().decode(s) }.getOrNull()

    /**
     * A body part's text, from its bytes and its Content-Type: in its charset, and plain text sent `format=flowed`
     * joined back into its paragraphs (Flowed.kt).
     */
    fun bodyText(bytes: ByteArray, html: Boolean, contentType: String?): String {
        val text = decodeText(bytes, param(contentType, "charset"))
        if (html) return text
        val (flowed, delSp) = Flowed.of(contentType)
        return if (flowed) Flowed.decode(text, delSp) else text
    }

    /** Bytes in the part's charset; an unknown or missing one is UTF-8 (and Latin-1 when that is not valid UTF-8). */
    fun decodeText(bytes: ByteArray, charset: String?): String {
        val cs = charset?.let { runCatching { Charset.forName(it.trim().trim('"')) }.getOrNull() }
        if (cs != null) return String(bytes, cs)
        val decoder = StandardCharsets.UTF_8.newDecoder()
        return runCatching { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrElse { String(bytes, StandardCharsets.ISO_8859_1) }
    }
}
