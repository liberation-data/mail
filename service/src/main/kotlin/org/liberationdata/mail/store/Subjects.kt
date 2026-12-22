package org.liberationdata.mail.store

import java.text.Normalizer
import java.util.Locale

/**
 * Subjects for the one fallback of threads from headers (README, "Threads from headers"): a reply written by a mail
 * app that sends no In-Reply-To or References joins, as in JWZ's threading, the conversation of the latest earlier
 * message with the same subject once its Re:/Fwd: (and their other languages') prefixes and a list's `[tag]` are
 * stripped. Never for an empty or a too-common subject, which would join strangers' mail.
 */
object Subjects {
    /** How long after the message it answers a reply may come and still be joined by its subject alone. */
    const val WINDOW_MS = 30L * 24 * 60 * 60 * 1000

    // Re, Fw, Fwd; AW, WG (German); SV, VS (Nordic); Antw (Dutch); TR (French); RV (Spanish); Res (Portuguese);
    // Odp (Polish); 回复, 回覆, 答复, 转发, 轉寄, 轉發 (Chinese); 返信, 転送 (Japanese); 회신, 전달 (Korean); each perhaps
    // counted (`Re[2]:`, `Re(2):`), with a colon of either width (and full-width RE/FW), which NFKC makes plain.
    private val PREFIX = Regex("^(?:re|fw|fwd|aw|wg|sv|vs|antw|tr|rv|res|odp|回复|回覆|答复|转发|轉寄|轉發|返信|転送|회신|전달)\\s*(?:\\[\\d+]|\\(\\d+\\))?\\s*[:：]\\s*", RegexOption.IGNORE_CASE)
    private val TAG = Regex("^\\[[^\\]]{1,40}]\\s*")
    private val SPACE = Regex("\\s+")

    /** Subjects too common to say two messages belong together. */
    private val GENERIC = setOf(
        "no subject", "(no subject)", "untitled", "hi", "hello", "hey", "hi there", "hello there", "test", "testing",
        "question", "questions", "quick question", "thanks", "thank you", "thanks!", "thank you!", "fyi", "info",
        "update", "updates", "meeting", "call", "help", "urgent", "important", "invoice", "receipt", "reminder",
        "photos", "pictures", "documents", "files", "message", "news", "newsletter",
    )

    /**
     * The subject as it is matched: prefixes and leading `[tags]` stripped, spaces collapsed, lower case; null when
     * nothing is left, or it is too short or too common ([GENERIC]) to join messages by.
     */
    fun key(subject: String?): String? {
        if (subject.isNullOrBlank()) return null
        var s = Normalizer.normalize(subject, Normalizer.Form.NFKC).replace(SPACE, " ").trim()
        while (true) {
            val next = PREFIX.replace(TAG.replace(s, ""), "").trim()
            if (next == s) break
            s = next
        }
        val k = s.lowercase(Locale.ROOT)
        if (k.count(Char::isLetterOrDigit) < 4 || k in GENERIC) return null
        return k
    }

    /** Whether [subject] says it answers or passes on another message: a Re:/Fwd: prefix, after any `[tags]`. */
    fun isReply(subject: String?): Boolean {
        if (subject.isNullOrBlank()) return false
        var s = Normalizer.normalize(subject, Normalizer.Form.NFKC).trim()
        while (true) {
            val next = TAG.replace(s, "")
            if (next == s) break
            s = next
        }
        return PREFIX.containsMatchIn(s)
    }

    /**
     * Whether [m] may be joined by its subject: its threading headers are read and link nothing (no In-Reply-To, no
     * References), yet its subject says it is a reply.
     */
    fun headerless(m: MessageNode): Boolean =
        m.idsRead == true && m.inReplyTo == null && m.references.isNullOrEmpty() && m.subjectKey != null && isReply(m.subject)

    /** Whether [m] is in Spam or the Trash (Gmail's labels; an IMAP Junk or Trash folder's are the same): never joined by its subject. */
    fun binned(m: MessageNode): Boolean = m.labelIds.orEmpty().any { it == Gmail.SPAM || it == Gmail.TRASH }

    /**
     * Whether [reply] could answer [earlier] by who they are between: someone besides the accounts' own addresses
     * ([own], their aliases among them, lowercased) is on both (sender, To or Cc). Keeps a stranger's "Re: Weekly digest" out of a newsletter's,
     * and Ada's reply out of the same subject sent to Bob apart: the account itself is on every message it holds.
     */
    fun between(earlier: MessageNode, reply: MessageNode, own: Set<String>): Boolean {
        fun people(m: MessageNode) = (listOfNotNull(m.fromEmail) + m.toEmails.orEmpty() + m.ccEmails.orEmpty()).filter { it !in own }
        val before = people(earlier).toSet()
        return people(reply).any { it in before }
    }
}
