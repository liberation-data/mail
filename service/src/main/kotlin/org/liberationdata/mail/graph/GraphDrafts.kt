package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.JsonNode
import jakarta.mail.Message
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.drafts.CopyHandle
import org.liberationdata.mail.drafts.CopyMessage
import org.liberationdata.mail.drafts.CopyState
import org.liberationdata.mail.drafts.DraftServer
import org.liberationdata.mail.drafts.DraftSignInRefused
import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.Headers
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.gmail.SignInEndedException
import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.sync.SyncProblem
import java.io.ByteArrayInputStream
import java.util.Properties

/**
 * A Microsoft account's Drafts (#43, #217): a draft's copy is a message in the account's Drafts folder, made from the
 * fields of the message the uploader writes ([CopyMessage]): subject, the HTML body, To, Cc and Bcc, and the
 * `internetMessageId` Mail gives it (which Graph lets a draft be given), so a copy whose making's answer was lost is
 * found by it. A reply's copy carries In-Reply-To and References as the MAPI properties they are kept in
 * (PidTagInReplyToId, PidTagInternetReferences), so Outlook sends it in its conversation.
 *
 * Why fields and not the MIME: a message made from MIME in Drafts isn't a draft Outlook lets one edit or send.
 *
 * - **Made** with `POST /me/mailFolders/drafts/messages`, not safe to repeat blind ([GraphClient.Write.ONCE]): a lost
 *   answer is an IOException, and the uploader's next try finds the copy by its Message-ID before it makes another.
 * - **Replaced** in place with a PATCH of the same fields (the same id; Graph gives it a new `changeKey`): safe to repeat.
 * - **Removed** with `permanentDelete` (not to Deleted Items), only while it is the version Mail last made (its `changeKey`):
 *   one changed elsewhere since is the server's own draft, and left. One gone already is done.
 * - **What it is now** ([state]): the same `changeKey` in Drafts, the same; another, changed elsewhere; gone, or in Sent
 *   Items, sent when Sent Items holds its Message-ID; anything else (deleted, moved to another folder) missing.
 *
 * A copy changed elsewhere keeps its id, so the sync, which passes Mail's copies over, has passed it over too: it is
 * read and stored as it stops being Mail's ([changed]).
 *
 * [CopyHandle.id] is the immutable id (what the sync stores it under), [CopyHandle.message] its `changeKey`. A sign-in
 * Microsoft turned down stops the uploader ([DraftSignInRefused]); anything else is tried again.
 */
class GraphDrafts(
    private val graph: GraphClient,
    private val store: MailStore,
    private val account: String,
) : DraftServer {
    private val session = Session.getInstance(Properties())

    override fun state(h: CopyHandle): CopyState = call {
        val id = h.id ?: return@call CopyState.MISSING
        val n = graph.fields(id, "id,changeKey,parentFolderId,isDraft,internetMessageId")
        when {
            n == null -> if (sentHas(h.messageId)) CopyState.SENT else CopyState.MISSING
            n.path("parentFolderId").asText() == folderId(FolderRole.DRAFTS) && n.path("isDraft").asBoolean(true) ->
                if (n.path("changeKey").asText() == h.message) CopyState.SAME else CopyState.CHANGED
            n.path("parentFolderId").asText() == folderId(FolderRole.SENT) || sentHas(h.messageId) -> CopyState.SENT
            else -> CopyState.MISSING
        }
    }

    override fun find(messageId: String): CopyHandle? = call {
        if (messageId.isBlank()) return@call null
        graph.withMessageId(FolderRole.DRAFTS.graph, messageId, select = "id,changeKey,internetMessageId").firstOrNull()?.let { handle(it, messageId) }
    }

    override fun create(m: CopyMessage, messageId: String): CopyHandle = call {
        handle(graph.createDraft(fields(m) + ("internetMessageId" to messageId)), messageId)
    }

    override fun replace(h: CopyHandle, m: CopyMessage): CopyHandle = call {
        val id = h.id ?: throw java.io.IOException("no copy id")
        val now = graph.update(id, fields(m)) ?: throw java.io.IOException("the copy is gone")
        handle(now, h.messageId)
    }

    override fun remove(h: CopyHandle) = call {
        val id = h.id ?: find(h.messageId)?.id ?: return@call
        // Changed elsewhere since: the server's own draft now, left as it is.
        if (h.message != null) {
            val now = graph.fields(id, "id,changeKey") ?: return@call
            if (now.path("changeKey").asText() != h.message) return@call
        }
        graph.deleteForGood(id)
    }

    override fun adopt(message: MessageNode): CopyHandle? = call {
        val n = graph.fields(message.providerId, "id,changeKey,isDraft,parentFolderId,internetMessageId") ?: return@call null
        if (!n.path("isDraft").asBoolean(false) || n.path("parentFolderId").asText() != folderId(FolderRole.DRAFTS)) return@call null
        // Changed in Outlook since the version stored, which the draft here was opened from: taken, it would lose that. Not by a flag of Mail's (#379).
        if (!store.isDraftVersion(message.id, GraphSync.draftId(account, n))) return@call null
        val messageId = n.path("internetMessageId").asText("").ifBlank { null } ?: message.messageId?.let { "<${it.removePrefix("<").removeSuffix(">")}>" }
            ?: Outgoing.draftMessageId(Ids.emailOf(account))
        handle(n, messageId)
    }

    override fun storedAs(h: CopyHandle): String? = h.id

    override fun changed(h: CopyHandle): ParsedMessage? = call {
        val n = h.id?.let { graph.fields(it, GraphClient.SELECT) } ?: return@call null
        // In another folder, the sync has stored it there: only in Drafts is it passed over.
        if (n.path("changeKey").asText() == h.message || n.path("parentFolderId").asText() != folderId(FolderRole.DRAFTS)) null
        else GraphSync.parse(account, n, FolderRole.DRAFTS)
    }

    override fun bcc(message: MessageNode): List<Address>? = call {
        val n = graph.fields(message.providerId, "id,isDraft,parentFolderId,bccRecipients") ?: return@call null
        if (!n.path("isDraft").asBoolean(false) || n.path("parentFolderId").asText() != folderId(FolderRole.DRAFTS)) return@call null
        n.path("bccRecipients").mapNotNull { r ->
            val a = r.path("emailAddress")
            a.path("address").asText("").trim().takeIf { it.isNotEmpty() }?.let { Address(it.lowercase(), a.path("name").asText("").trim().ifEmpty { null }) }
        }
    }

    private fun handle(n: JsonNode, messageId: String) = CopyHandle(n.path("id").asText().ifEmpty { throw java.io.IOException("Graph gave no id") }, n.path("changeKey").asText(null), messageId)

    /** Whether Sent Items holds a message carrying [messageId]. */
    private fun sentHas(messageId: String): Boolean =
        messageId.isNotBlank() && graph.withMessageId(FolderRole.SENT.graph, messageId, select = "id,internetMessageId").isNotEmpty()

    /** The id Graph gives the account's folder for [role]: as the sync found it, else asked now. */
    private fun folderId(role: FolderRole): String? =
        store.folders(account).firstOrNull { it.role == role.id }?.name ?: graph.folder(role)?.id

    /** [m]'s fields as Graph's message resource has them: subject, HTML body, To, Cc, Bcc, and a reply's threading. */
    internal fun fields(m: CopyMessage): Map<String, Any?> {
        val mime = MimeMessage(session, ByteArrayInputStream(m.rfc5322))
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

    /** The HTML part of [p], as the uploader writes it (multipart/alternative of text and HTML); else its text, escaped. */
    private fun html(p: Part): String? = part(p, "text/html")
        ?: part(p, "text/plain")?.let { "<p>${it.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</p>" }

    private fun part(p: Part, type: String): String? = when {
        p.isMimeType(type) -> p.content as? String
        p.isMimeType("multipart/*") -> (p.content as Multipart).let { mp -> (0 until mp.count).firstNotNullOfOrNull { part(mp.getBodyPart(it), type) } }
        else -> null
    }

    private fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: SignInEndedException) {
        throw DraftSignInRefused("Microsoft turned down the sign-in")
    } catch (e: GraphException) {
        if (SyncProblem.of(e) == SyncProblem.SIGN_IN) throw DraftSignInRefused("Microsoft turned down the sign-in")
        throw e
    }

    private companion object {
        /** PidTagInReplyToId and PidTagInternetReferences, as Graph names a MAPI string property. */
        const val IN_REPLY_TO = "String 0x1042"
        const val REFERENCES = "String 0x1039"
    }
}
