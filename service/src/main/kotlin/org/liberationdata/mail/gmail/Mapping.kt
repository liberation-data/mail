package org.liberationdata.mail.gmail

import org.liberationdata.mail.html.Snippets
import org.liberationdata.mail.pictures.AuthResults
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.Subjects

/** Ids in the store: the provider's own, namespaced by account, as docs/ARCHITECTURE.md says. */
object Ids {
    /** The providers an account id can name: Gmail's API, an IMAP server (Zoho Mail, iCloud Mail, any other), or Microsoft Graph. */
    val PROVIDERS = setOf("gmail", "imap", "microsoft")

    /** An account's id: `<provider>:<address>`, so `gmail:ada@example.org`, `imap:ada@example.org` or `microsoft:ada@example.org`. */
    fun account(email: String, provider: String = "gmail"): String {
        require(provider in PROVIDERS) { "Unknown provider" }
        return "$provider:${email.lowercase()}"
    }
    /** The address of an account id ([account]'s reverse). */
    fun emailOf(account: String) = account.substringAfter(':')
    /** The provider of an account id: `gmail`, `imap` or `microsoft`. */
    fun providerOf(account: String) = account.substringBefore(':')
    /** The account a message, thread or file id belongs to: everything before its `:m:`, `:t:` or `:l:`. */
    fun accountOf(id: String): String? = Regex("^((?:gmail|imap|microsoft):[^:]+):[mtl]:").find(id)?.groupValues?.get(1)
    fun message(account: String, providerId: String) = "$account:m:$providerId"
    fun thread(account: String, providerId: String) = "$account:t:$providerId"
    fun label(account: String, providerId: String) = "$account:l:$providerId"
    fun person(email: String) = email.lowercase()
}

/** A fetched message as the store takes it: the node, and the people at each end. */
data class ParsedMessage(
    val node: MessageNode,
    val from: Address?,
    val to: List<Address>,
    val cc: List<Address>,
) {
    val people: List<Address> get() = listOfNotNull(from) + to + cc
}

object Mapping {
    /** What [header] (a To or Cc) calls each of [emails], in their order: empty for one it gives no name, or doesn't hold. */
    fun names(emails: List<String>, header: String?): List<String> {
        val given = Headers.addresses(header).associate { it.email to it.name.orEmpty() }
        return emails.map { given[it].orEmpty() }
    }

    /**
     * The From domain [m] passed DMARC for, by Gmail's own Authentication-Results ([AuthResults]); null for mail the
     * user sent or drafted (Gmail adds none to those, so the topmost would be one that came with the message) and for
     * IMAP accounts, whose providers' authserv-ids Mail doesn't know yet. Null too unless its one From header can be read
     * one way only ([Headers.soleAddress]), as [from], the sender shown.
     */
    internal fun dmarcDomain(account: String, m: GmailMessage, from: Address?): String? {
        if (Ids.providerOf(account) != "gmail" || !m.oneFrom || m.labelIds.any { it == "SENT" || it == "DRAFT" }) return null
        return AuthResults.dmarcPass(m.authResults, AuthResults.GMAIL, Headers.soleAddress(m.headers["from"])?.takeIf { it == from?.email })
    }

    fun parse(account: String, m: GmailMessage): ParsedMessage {
        val from = Headers.addresses(m.headers["from"]).firstOrNull()
        val to = Headers.addresses(m.headers["to"])
        val cc = Headers.addresses(m.headers["cc"])
        val replyTo = Headers.addresses(m.headers["reply-to"])
        val passed = dmarcDomain(account, m, from)
        val node = MessageNode(
            id = Ids.message(account, m.id),
            account = account,
            providerId = m.id,
            threadId = Ids.thread(account, m.threadId),
            fetched = true,
            at = m.internalDate ?: Headers.date(m.headers["date"]),
            dateHeader = m.headers["date"],
            sentAt = Headers.date(m.headers["date"]),
            subject = m.headers["subject"]?.let(Headers::decodeWords)?.trim(),
            snippet = m.snippet?.let { Snippets.ofProvider(it) },
            sizeEstimate = m.sizeEstimate,
            labelIds = m.labelIds,
            fromEmail = from?.email,
            fromName = from?.name,
            toEmails = to.map { it.email },
            ccEmails = cc.map { it.email },
            toNames = to.map { it.name.orEmpty() },
            ccNames = cc.map { it.name.orEmpty() },
            replyToEmails = replyTo.map { it.email }.ifEmpty { null },
            mimeType = m.mimeType,
            hasAttachments = m.mimeType.equals("multipart/mixed", ignoreCase = true),
            dmarcDomain = passed,
            senderRead = passed?.let { MessageNode.SENDER_STRICTLY },
        ).withThreading(m.headers)
        return ParsedMessage(node, from, to, cc)
    }
}

/** The most References kept of a message: the first (the conversation's start) and the latest after it. */
const val MAX_REFERENCES = 50

/**
 * [this] with its threading headers read from [headers] (lowercased names): see [MessageNode.messageId]. A long
 * References keeps its first id and the latest ones, [MAX_REFERENCES] in all (as RFC 5322 suggests trimming it).
 */
fun MessageNode.withThreading(headers: Map<String, String>): MessageNode {
    val all = Headers.messageIds(headers["references"])
    val references = if (all.size > MAX_REFERENCES) listOf(all.first()) + all.takeLast(MAX_REFERENCES - 1) else all
    val answers = Headers.messageIds(headers["in-reply-to"])
    return copy(
        messageId = Headers.messageIds(headers["message-id"]).firstOrNull(),
        inReplyTo = answers.firstOrNull() ?: all.lastOrNull(),
        answersId = answers.singleOrNull().orEmpty(),
        references = references.ifEmpty { null },
        idsRead = true,
        subjectKey = Subjects.key(subject),
    )
}
