package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.JsonNode
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.gmail.MessageContent
import org.liberationdata.mail.gmail.Mime
import org.liberationdata.mail.gmail.MimeAttachment
import org.liberationdata.mail.gmail.MimeParts
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.sync.ContentSource
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.Properties

/**
 * Bodies and files from Graph, read-only, in one of two ways. Neither marks a message read.
 *
 * - **Whole**: the message's MIME (`/$value`), walked as an IMAP message's is ([MimeParts]), so its text, its HTML and its
 *   files come as they do there. The files' bytes come down with it, not kept, and again for a file kept ([download]).
 * - **Apart** (#240): where the files Graph lists come to more than [SMALL], its body by itself and each file by its id
 *   when it is wanted, so none comes down twice. Graph's body is the HTML or the text, not both, and leaves out what is
 *   neither body nor file. So it is only for a message whose attachments are all plain files: not one with an invitation, a
 *   message or a signature in it, nor a draft (Compose goes by all its words), nor when anything about it is in doubt.
 *
 * [held]: the files stored of a message already, by its node id. Read again (its HTML gone from the disk), each file is
 * under the part it had, whichever way it is read then, so none is listed twice. Read whole, one may be
 * under another part, as one before it was removed: [MailStore.saveContent] knows it all the same (#600).
 */
class GraphContent(private val graph: GraphClient, private val held: (String) -> List<AttachmentNode> = { emptyList() }) : ContentSource {
    private val session = Session.getInstance(Properties())

    override val filesChange get() = true

    override fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent? {
        val before = held(m.id)
        apart(m, before, urgent)?.let { return it }
        val whole = mime(m, urgent)?.let(MimeParts::walk) ?: return null
        if (before.none { it.partId?.startsWith(APART) == true }) return whole
        // Read apart before, and not now: its files are those Graph lists (one may have been removed or put in, #600), not the
        // same ones again by their parts. Where it won't list them, those it has.
        listed(m, urgent)?.let { now -> return whole.copy(attachments = Mime.markInline(files(now.filterNot(::words), before), whole.html)) }
        return whole.copy(attachments = Mime.markInline(before.map {
            val mime = it.mimeType.orEmpty()
            MimeAttachment(it.partId.orEmpty(), it.name ?: Mime.defaultName(mime), mime, it.size ?: 0, it.providerAttachmentId, null, it.contentId, inline = false)
        }, whole.html))
    }

    override fun download(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray? {
        val part = a.partId ?: return null
        if (part.startsWith(APART)) {
            var error: GraphException? = null
            a.providerAttachmentId?.let { id -> orWhole({ error = it }) { graph.attachment(m.providerId, id, urgent) } }?.let { return it }
            // Graph won't give it by the id it gave: from the MIME, where one there is sure to be it.
            fromMime(m, a, urgent)?.let { return it }
            // With none, an error of Graph's own (500) is one to try again after, not the file gone.
            error?.let { if (it.status >= 500) throw it }
            return null
        }
        // One of a message read whole: by its id all the same where it is large, and Graph's list says which it is.
        if ((a.size ?: 0) > SMALL) listed(m, urgent)?.let { which(it, a) }?.let { orWhole { graph.attachment(m.providerId, it, urgent) } }?.let { return it }
        return fromMime(m, a, urgent)
    }

    /** The bytes of the file in [m]'s MIME that is [a]; null unless one is sure to be. */
    private fun fromMime(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray? {
        val whole = mime(m, urgent) ?: return null
        val files = MimeParts.walk(whole).attachments
        // Read from the MIME, it is at its part, if what is there is still it: Outlook can remove a file from a message,
        // whose id stays, and those after it move up (#594). Size and Content-ID only tell apart those of one name: nothing
        // says the MIME is written the same each time (an invitation's calendar part, say).
        val alone = held(m.id).none { it.id != a.id && it.name == a.name }
        val file = files.firstOrNull { it.partId == a.partId && it.name == a.name && it.mimeType == a.mimeType && (alone || (it.size == a.size && it.contentId == a.contentId)) }
            // Else by what it is called. One named as those with no name are may be another, which Graph lists by a name of its own.
            ?: files.singleOrNull { f -> called(a, f.contentId, f.name.takeIf { it != Mime.defaultName(f.mimeType) }) }?.takeUnless { twin(a) }
        return file?.let { MimeParts.find(whole, it.partId) }?.let(MimeParts::bytes)
    }

    override fun pace(): String = "${graph.limiter.rate.toInt()} requests/s"

    private fun mime(m: MessageNode, urgent: () -> Boolean): MimeMessage? =
        graph.mime(m.providerId, urgent)?.let { MimeMessage(session, ByteArrayInputStream(it)) }

    /** [m] read apart; null where it is to be read whole. */
    private fun apart(m: MessageNode, before: List<AttachmentNode>, urgent: () -> Boolean): MessageContent? {
        if (m.hasAttachments != true) return null
        if (before.any { it.partId?.startsWith(APART) != true }) return null
        val listed = listed(m, urgent) ?: return null
        if (listed.sumOf { it.path("size").asLong() } <= SMALL || !listed.all(::plainFile)) return null
        val n = orWhole { graph.body(m.providerId, urgent) } ?: return null
        // A meeting request, or an answer to one: its calendar part is only in the MIME.
        if (n.path("isDraft").asBoolean() || "eventMessage" in n.path("@odata.type").asText()) return null
        if (!n.path("body").path("content").isTextual) return null
        // Nothing but files: no body, as its MIME would have none.
        val body = n.path("body").path("content").asText().ifBlank { null }
        val html = body?.takeIf { n.path("body").path("contentType").asText().equals("html", ignoreCase = true) }
        val files = Mime.markInline(files(listed, before), html)
        // A picture in the words that no file is said to be: the MIME may know.
        if (html != null && CID.findAll(html).any { c -> files.none { it.contentId.equals(c.groupValues[1], ignoreCase = true) } }) return null
        return MessageContent(text = body.takeIf { html == null }, html = html, attachments = files)
    }

    /** Those [listed] as a message read apart has them: one of [before] under the part it had, another under a new one. */
    private fun files(listed: List<JsonNode>, before: List<AttachmentNode>): List<MimeAttachment> {
        val parts = before.associate { it.providerAttachmentId to it.partId!! }
        var next = parts.values.maxOfOrNull { it.removePrefix(APART).toIntOrNull() ?: 0 }?.plus(1) ?: 0
        return listed.map { f ->
            val id = f.path("id").asText()
            val mime = type(f)
            MimeAttachment(
                partId = parts[id] ?: "$APART${next++}",
                name = Mime.fileName(f.path("name").asText(""), null, null) ?: Mime.defaultName(mime),
                mimeType = mime.ifEmpty { "application/octet-stream" },
                size = f.path("size").asLong(),
                attachmentId = id,
                data = null,
                contentId = contentId(f),
                inline = false,
            )
        }
    }

    private fun listed(m: MessageNode, urgent: () -> Boolean): List<JsonNode>? = orWhole { graph.attachments(m.providerId, urgent) }

    /** [ask]'s answer; null, for the message to be read whole, when Graph won't have the question, or fails at it ([refused] is told how): not when it won't have any now. */
    private fun <T> orWhole(refused: (GraphException) -> Unit = {}, ask: () -> T?): T? = try {
        ask()
    } catch (e: GraphException) {
        if (e.status in setOf(401, 408, 429, 502, 503, 504)) throw e
        refused(e)
        null
    }

    /** A file Graph gives as it is, that Mail needs nothing of the message's MIME for. */
    private fun plainFile(f: JsonNode): Boolean {
        val mime = type(f)
        val name = f.path("name").asText("").lowercase(Locale.ROOT)
        return f.path("@odata.type").asText().endsWith("fileAttachment") && f.path("id").asText("").isNotEmpty() &&
            !mime.startsWith("multipart/") && !mime.startsWith("message/") && "pkcs7" !in mime && "pgp" !in mime && "calendar" !in mime && mime != "application/ics" && mime != "application/x-ics" &&
            !name.endsWith(".ics") && !name.endsWith(".p7m") && !name.endsWith(".p7s") && !words(f)
    }

    /** Words beside the body (a list's footer, what follows a picture), which Exchange makes a file of. */
    private fun words(f: JsonNode): Boolean =
        type(f).let { it == "text/plain" || it == "text/html" } && f.path("name").asText("").lowercase(Locale.ROOT).let { it.isBlank() || WORDS.matches(it) }

    /** The id of the one in [listed] that is [a], read from the MIME; null unless it is sure to be. */
    private fun which(listed: List<JsonNode>, a: AttachmentNode): String? {
        if (twin(a)) return null
        return listed.singleOrNull { called(a, contentId(it), Mime.fileName(it.path("name").asText(""), null, null)) }?.takeIf(::plainFile)?.path("id")?.asText()
    }

    /** Whether another of the message's files is called as [a] is (two with no name, say): one side may list only one so. */
    private fun twin(a: AttachmentNode): Boolean = held(a.messageId).any { it.id != a.id && called(a, it.contentId, it.name) }

    /** Whether a file with [contentId] and [name] is called as [a] is: by its Content-ID where [a] has one, else by its name. */
    private fun called(a: AttachmentNode, contentId: String?, name: String?): Boolean =
        if (a.contentId != null) a.contentId.equals(contentId, ignoreCase = true) else a.name != null && a.name == name

    private fun type(f: JsonNode) = f.path("contentType").asText("").substringBefore(';').trim().lowercase(Locale.ROOT)

    private fun contentId(f: JsonNode) = f.path("contentId").asText("").trim().removePrefix("<").removeSuffix(">").ifBlank { null }

    companion object {
        /** Files of a message coming to no more than this (bytes) come down with it as cheaply as by themselves. */
        const val SMALL = 256L * 1024

        /** How the part of a file known by Graph's id begins, a number after it: no part of a MIME tree is called so. */
        private const val APART = "f."

        private val CID = Regex("""\bcid:([^"')\s>]+)""", RegexOption.IGNORE_CASE)

        /** What Exchange or Outlook calls a part of words with no name of its own (`ATT00001.txt`, `ATT00001..txt`, `Untitled attachment 00001.txt`), in lower case. */
        private val WORDS = Regex("""(att|untitled attachment )\d+\.{1,2}(txt|html?)""")
    }
}
