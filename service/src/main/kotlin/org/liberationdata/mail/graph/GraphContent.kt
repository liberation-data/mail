package org.liberationdata.mail.graph

import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.gmail.MessageContent
import org.liberationdata.mail.gmail.MimeParts
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.sync.ContentSource
import java.io.ByteArrayInputStream
import java.util.Properties

/**
 * Bodies and files from Graph, read-only: the message's MIME (`/$value`), walked as an IMAP message's is
 * ([MimeParts]), so its text, its HTML and its files come as they do there. A file is listed with no data and kept
 * when it is wanted ([download]), by its part in the message's MIME again, as Gmail's are by their attachment id. The
 * MIME holds the files, so their bytes come down with the body too (not kept), and again for each file kept.
 * Asking for the MIME doesn't mark a message read.
 */
class GraphContent(private val graph: GraphClient) : ContentSource {
    private val session = Session.getInstance(Properties())

    override fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent? = mime(m, urgent)?.let(MimeParts::walk)

    override fun download(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray? {
        val part = mime(m, urgent)?.let { MimeParts.find(it, a.partId ?: return null) } ?: return null
        return MimeParts.bytes(part)
    }

    override fun pace(): String = "${graph.limiter.rate.toInt()} requests/s"

    private fun mime(m: MessageNode, urgent: () -> Boolean): MimeMessage? =
        graph.mime(m.providerId, urgent)?.let { MimeMessage(session, ByteArrayInputStream(it)) }
}
