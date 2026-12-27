package org.liberationdata.mail.api

import org.liberationdata.mail.gmail.SendRequest

/**
 * A send's life in the log (#664): one line as the service begins on it, one as it answers, so a message that waited
 * long in the app's Outbox can be told apart from one the service took long over. The app's own lines for the same
 * message (src/outboxLog.ts) carry the same [ref].
 *
 * Numbers and the service's own words only: never an address, a subject or what the message says, nor an answer's
 * words, which can name who it goes to. The account by its kind and its place among those shown ("IMAP account 2").
 */
internal object SendLog {
    /** A message's name in the log: an FNV-1a hash of its send id, 8 hex digits, as logRef in the app. Never the id itself, which is in its Message-ID. */
    fun ref(sendId: String): String {
        var h = 0x811c9dc5.toInt()
        for (c in sendId) {
            h = h xor c.code
            h *= 0x01000193
        }
        return "%08x".format(h)
    }

    /** What kind of message [asked] is. The service can't tell a forward from a new message: both are a message. */
    fun kind(asked: SendRequest): String = when {
        asked.invite != null -> "invitation answer"
        asked.cancel != null -> "cancellation"
        asked.event != null -> if (asked.change != null) "invitation change" else "invitation"
        asked.inReplyTo != null -> "reply"
        else -> "message"
    }

    /** [provider] ("gmail", "imap", "microsoft") and [place] among the accounts shown, counted from 1; 0: not among them. */
    fun account(provider: String?, place: Int): String =
        if (place <= 0) "an account not signed in to" else "${PROVIDERS[provider] ?: "Gmail"} account $place"

    /** The account a change or cancellation of an invitation goes from: the invitation's own, which only the store knows. */
    const val INVITATION_ACCOUNT = "the invitation's account"

    private val PROVIDERS = mapOf("gmail" to "Gmail", "imap" to "IMAP", "microsoft" to "Outlook")

    /** The line as the service begins on [asked], from [account] (as [account] names it). */
    fun begun(asked: SendRequest, account: String): String {
        val files = asked.attachments.size
        return "Send ${ref(asked.sendId.orEmpty())}: started, ${kind(asked).let { if (it.first() in "aeiou") "an $it" else "a $it" }} from $account with ${if (files == 0) "no files" else if (files == 1) "1 file" else "$files files"}" +
            (if (asked.retry) "; a retry" else "") + if (asked.anyway) ", to send whether or not an earlier try went" else ""
    }

    /** The line as the service answers [asked] with [status] and [body], [millis] after it began. */
    fun ended(asked: SendRequest, status: Int, body: Any?, millis: Long): String {
        val said = body as? Map<*, *> ?: emptyMap<String, Any?>()
        val what = when {
            status == 200 && said["already"] == true -> "found sent by an earlier try"
            status == 200 -> "sent"
            said["locked"] == true -> "held for the keyring (${if (said["keyring"] == "locked") "locked" else "not answering"}), nothing tried"
            said["uncertain"] == true -> "may have been sent (HTTP $status${if (said["looked"] == true) ", looked for in Sent and not found" else ""})"
            else -> "not sent (HTTP $status)"
        }
        return "Send ${ref(asked.sendId.orEmpty())}: $what, in ${if (millis < 10_000) "$millis ms" else "${millis / 1000} s"}"
    }
}
