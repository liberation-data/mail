package org.liberationdata.mail.gmail

import org.liberationdata.mail.store.MessageNode

/** Ids in the store: the provider's own, namespaced by account, as docs/ARCHITECTURE.md says. */
object Ids {
    /** The providers an account id can name: Gmail's API, or an IMAP server (Zoho Mail, iCloud Mail, any other). */
    val PROVIDERS = setOf("gmail", "imap")

    /** An account's id: `<provider>:<address>`, so `gmail:ada@example.org` or `imap:ada@example.org`. */
    fun account(email: String, provider: String = "gmail"): String {
        require(provider in PROVIDERS) { "Unknown provider" }
        return "$provider:${email.lowercase()}"
    }
    /** The address of an account id ([account]'s reverse). */
    fun emailOf(account: String) = account.substringAfter(':')
    /** The provider of an account id: `gmail` or `imap`. */
    fun providerOf(account: String) = account.substringBefore(':')
    /** The account a message, thread or file id belongs to: everything before its `:m:`, `:t:` or `:l:`. */
    fun accountOf(id: String): String? = Regex("^((?:gmail|imap):[^:]+):[mtl]:").find(id)?.groupValues?.get(1)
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
    fun parse(account: String, m: GmailMessage): ParsedMessage {
        val from = Headers.addresses(m.headers["from"]).firstOrNull()
        val to = Headers.addresses(m.headers["to"])
        val cc = Headers.addresses(m.headers["cc"])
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
            snippet = m.snippet?.let(::unescapeHtml),
            sizeEstimate = m.sizeEstimate,
            labelIds = m.labelIds,
            fromEmail = from?.email,
            fromName = from?.name,
            toEmails = to.map { it.email },
            ccEmails = cc.map { it.email },
            mimeType = m.mimeType,
            hasAttachments = m.mimeType.equals("multipart/mixed", ignoreCase = true),
        ).withThreading(m.headers)
        return ParsedMessage(node, from, to, cc)
    }

    private val entity = Regex("&(#\\d+|#x[0-9a-fA-F]+|amp|lt|gt|quot|apos|nbsp);")

    /** Gmail's snippets are HTML-escaped (`&#39;`, `&amp;`). */
    fun unescapeHtml(s: String): String = entity.replace(s) { m ->
        when (val e = m.groupValues[1]) {
            "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; "nbsp" -> " "
            else -> {
                val code = if (e.startsWith("#x")) e.substring(2).toIntOrNull(16) else e.substring(1).toIntOrNull()
                code?.takeIf { Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) } ?: m.value
            }
        }
    }
}

/** [this] with its threading headers read from [headers] (lowercased names): see [MessageNode.messageId]. */
fun MessageNode.withThreading(headers: Map<String, String>): MessageNode {
    val references = Headers.messageIds(headers["references"])
    val inReplyTo = Headers.messageIds(headers["in-reply-to"]).firstOrNull() ?: references.lastOrNull()
    return copy(
        messageId = Headers.messageIds(headers["message-id"]).firstOrNull(),
        inReplyTo = inReplyTo,
        references = references.ifEmpty { null },
        idsRead = true,
    )
}
