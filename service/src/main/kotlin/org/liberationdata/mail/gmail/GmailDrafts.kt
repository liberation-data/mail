package org.liberationdata.mail.gmail

import org.liberationdata.mail.drafts.CopyHandle
import org.liberationdata.mail.drafts.CopyMessage
import org.liberationdata.mail.drafts.CopyState
import org.liberationdata.mail.drafts.CopyTooLarge
import org.liberationdata.mail.drafts.DraftServer
import org.liberationdata.mail.drafts.DraftSignInRefused
import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.Headers
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.sync.SyncProblem

/**
 * A Gmail account's drafts (#43): a draft's copy is a Gmail draft, made with drafts.create, replaced with drafts.update
 * (the same draft id, a new message id) and removed with drafts.delete, only while it holds the message Mail last
 * made (else it is the server's own draft since, and left). Changed elsewhere is another message under
 * the draft id; sent elsewhere is a 404 with a sent message carrying the copy's Message-ID; a 404 alone is missing. A sign-in Google turned down, as a sync round
 * would find it ([SyncProblem.SIGN_IN]: a 401 after a refresh, a withdrawn grant), stops the uploader; anything else is tried again.
 */
class GmailDrafts(private val gmail: GmailClient) : DraftServer {
    override val service get() = "Gmail"
    override val filesLimit get() = GmailOutbox.FILE_LIMIT

    override fun state(h: CopyHandle): CopyState = call {
        when (val now = gmail.draftMessage(h.id ?: return@call CopyState.MISSING)) {
            // Gone: sent only when Gmail's Sent has a message carrying the copy's Message-ID; else nothing says why.
            null -> if (h.messageId.isNotBlank() && gmail.sentWithMessageId(h.messageId)) CopyState.SENT else CopyState.MISSING
            h.message -> CopyState.SAME
            else -> CopyState.CHANGED
        }
    }

    override fun find(messageId: String): CopyHandle? = call {
        if (messageId.isBlank()) null else gmail.findDraft(messageId)?.let { CopyHandle(it.id, it.message, messageId) }
    }

    override fun create(m: CopyMessage, messageId: String): CopyHandle = call {
        sized(m) { gmail.createDraft(m.mail, m.threadId) }.let { CopyHandle(it.id, it.message, messageId) }
    }

    override fun replace(h: CopyHandle, m: CopyMessage): CopyHandle = call {
        sized(m) { gmail.updateDraft(h.id ?: throw java.io.IOException("no draft id"), m.mail, m.threadId) }.let { CopyHandle(it.id, it.message, h.messageId) }
    }

    override fun remove(h: CopyHandle) = call {
        val id = h.id ?: find(h.messageId)?.id ?: return@call
        // Changed elsewhere since (another message under the draft id): the server's own draft now, left as it is.
        if (h.message != null && gmail.draftMessage(id) != h.message) return@call
        gmail.deleteDraft(id)
    }

    override fun adopt(message: MessageNode): CopyHandle? = call {
        val found = message.messageId?.let { gmail.findDraft(it) }?.takeIf { it.message == message.providerId }
            ?: gmail.draftHolding(message.providerId)
            ?: return@call null
        CopyHandle(found.id, found.message, message.messageId ?: Outgoing.draftMessageId(message.account.substringAfter(':')))
    }

    override fun storedAs(h: CopyHandle): String? = h.message

    override fun changedTo(h: CopyHandle): String? = call { h.id?.let { gmail.draftMessage(it) } } ?: super.changedTo(h)

    override fun bcc(message: MessageNode): List<Address>? = call {
        gmail.header(message.providerId, "Bcc")?.let { Headers.addresses(it) }
    }

    /** Its files fit, but not with a text as long as its own: Gmail's 413. */
    private fun <T> sized(m: CopyMessage, block: () -> T): T = try {
        block()
    } catch (e: GmailException) {
        throw if (e.status == 413 && m.mail.hasFiles) CopyTooLarge() else e
    }

    private fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        if (SyncProblem.of(e) == SyncProblem.SIGN_IN) throw DraftSignInRefused("Google turned down the sign-in")
        throw e
    }
}
