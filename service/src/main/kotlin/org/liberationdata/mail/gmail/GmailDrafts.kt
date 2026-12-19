package org.liberationdata.mail.gmail

import org.liberationdata.mail.drafts.CopyHandle
import org.liberationdata.mail.drafts.CopyMessage
import org.liberationdata.mail.drafts.CopyState
import org.liberationdata.mail.drafts.DraftServer
import org.liberationdata.mail.drafts.DraftSignInRefused
import org.liberationdata.mail.store.MessageNode
import java.util.Base64

/**
 * A Gmail account's drafts (#43): a draft's copy is a Gmail draft, made with drafts.create, replaced with drafts.update
 * (the same draft id, a new message id) and removed with drafts.delete, only while it holds the message Mail last
 * made (else it is the server's own draft since, and left). Changed elsewhere is another message under
 * the draft id; sent elsewhere is a 404 with a sent message carrying the copy's Message-ID; a 404 alone is missing. A sign-in Google turned down (a 401 after a refresh, a 403 that isn't the rate limit, a withdrawn grant) stops
 * the uploader.
 */
class GmailDrafts(private val gmail: GmailClient) : DraftServer {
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
        gmail.createDraft(raw(m), m.threadId).let { CopyHandle(it.id, it.message, messageId) }
    }

    override fun replace(h: CopyHandle, m: CopyMessage): CopyHandle = call {
        gmail.updateDraft(h.id ?: throw java.io.IOException("no draft id"), raw(m), m.threadId).let { CopyHandle(it.id, it.message, h.messageId) }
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
        // A Bcc isn't stored, so Mail's copy would drop it: not adopted (both are kept).
        if (gmail.hasHeader(found.message, "Bcc") != false) return@call null
        CopyHandle(found.id, found.message, message.messageId ?: Outgoing.draftMessageId(message.account.substringAfter(':')))
    }

    override fun storedAs(h: CopyHandle): String? = h.message

    private fun raw(m: CopyMessage) = Base64.getUrlEncoder().withoutPadding().encodeToString(m.rfc5322)

    private fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: GmailException) {
        if (e.status == 401 || (e.status == 403 && !e.rateLimited)) throw DraftSignInRefused("Gmail HTTP ${e.status}")
        throw e
    } catch (e: IllegalStateException) {
        // Google's sign-in server busy or failing: tried again later.
        if (e is TokenRefreshException && (e.status >= 500 || e.status == 429)) throw java.io.IOException("Google's sign-in is busy", e)
        // OAuthToken's refresh, turned down by Google: the grant was withdrawn.
        throw DraftSignInRefused("Google turned down the sign-in")
    }
}
