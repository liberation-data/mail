package org.liberationdata.mail.graph

import jakarta.mail.Message
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.gmail.Headers
import java.io.ByteArrayInputStream
import java.util.Properties

/** A message Mail wrote, as the fields of Graph's message resource: for a draft's copy ([GraphDrafts]) and one sent with Bcc ([GraphOutbox]). */
internal object GraphFields {
    /** PidTagInReplyToId and PidTagInternetReferences, as Graph names a MAPI string property. */
    private const val IN_REPLY_TO = "String 0x1042"
    private const val REFERENCES = "String 0x1039"

    /** Reads a message's addresses as Mail wrote them: in UTF-8, and any that Mail takes (`a..b@example.com`), not only RFC 5322's. */
    private val AS_WRITTEN = Session.getInstance(Properties().apply {
        put("mail.mime.allowutf8", "true")
        put("mail.mime.address.strict", "false")
    })

    /** [written], a message Mail wrote, read back for [of]. */
    fun read(written: ByteArray) = MimeMessage(AS_WRITTEN, ByteArrayInputStream(written))

    /** [mime]'s subject, HTML body, To, Cc, Bcc, and a reply's threading; not its files. */
    fun of(mime: MimeMessage): Map<String, Any?> {
        fun people(type: Message.RecipientType) = mime.getRecipients(type).orEmpty().filterIsInstance<InternetAddress>().map { a ->
            mapOf("emailAddress" to buildMap { put("address", a.address); a.personal?.takeIf { it.isNotBlank() }?.let { put("name", it) } })
        }
        val inReplyTo = Headers.messageIds(mime.getHeader("In-Reply-To", null)).firstOrNull()
        val references = Headers.messageIds(mime.getHeader("References", " ")).joinToString(" ") { "<$it>" }
        return buildMap {
            put("subject", mime.subject.orEmpty())
            put("body", mapOf("contentType" to "HTML", "content" to html(mime).orEmpty()))
            put("toRecipients", people(Message.RecipientType.TO))
            put("ccRecipients", people(Message.RecipientType.CC))
            put("bccRecipients", people(MimeMessage.RecipientType.BCC))
            if (inReplyTo != null) put(
                "singleValueExtendedProperties",
                listOfNotNull(
                    mapOf("id" to IN_REPLY_TO, "value" to "<$inReplyTo>"),
                    references.takeIf { it.isNotEmpty() }?.let { mapOf("id" to REFERENCES, "value" to it) },
                ),
            )
        }
    }

    /** The HTML part of [p], as Mail writes it (multipart/alternative of text and HTML); else its text, escaped. */
    private fun html(p: Part): String? = part(p, "text/html")
        ?: part(p, "text/plain")?.let { "<p>${it.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</p>" }

    private fun part(p: Part, type: String): String? = when {
        p.isMimeType(type) -> p.content as? String
        p.isMimeType("multipart/*") -> (p.content as Multipart).let { mp -> (0 until mp.count).firstNotNullOfOrNull { part(mp.getBodyPart(it), type) } }
        else -> null
    }
}
