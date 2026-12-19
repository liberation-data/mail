package org.liberationdata.mail.gmail

import java.nio.charset.StandardCharsets
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID

/*
 * A message to send, written as RFC 5322 for Gmail's messages.send (`raw`). The body goes as both forms, as Apple
 * Mail sends it: multipart/alternative with the text first and the HTML last, the one a reader prefers. A reply
 * carries In-Reply-To and References, so other people's mail apps keep it in the conversation; Gmail keeps it there
 * by the threadId it is sent with.
 *
 * Every header value is made safe here, not by the caller: line breaks are taken out (a value can't add a header),
 * and words outside ASCII are RFC 2047 encoded words. Lists and encoded words are folded, one item a line, so no line
 * passes RFC 5322's 998 characters however long the thread or the subject. Both bodies go base64, so no line of them can be read as a
 * MIME boundary, whatever was typed.
 */

data class OutgoingMessage(
    val from: Address,
    val to: List<Address>,
    val cc: List<Address> = emptyList(),
    val subject: String,
    val text: String,
    val html: String,
    /** The Message-ID of the message replied to, and its References: for a reply, so it stays in its conversation. */
    val inReplyTo: String? = null,
    val references: List<String> = emptyList(),
    /** This message's own Message-ID ([Outgoing.messageIdFor]): how a send whose answer was lost is found again. */
    val messageId: String? = null,
    /** Only a draft's copy in the account's Drafts (#43) carries Bcc: a message sent never shows it. */
    val bcc: List<Address> = emptyList(),
    /** A draft's copy (#43): it may have no one to go to yet. */
    val draft: Boolean = false,
)

/** The To and Cc fields as typed, read with [Headers]' parser, each address checked before anything is sent. */
object Addresses {
    private val EMAIL = Regex("""^[^\s@<>(),;:"\[\]\\]+@[^\s@<>(),;:"\[\]\\]+\.[^\s@<>(),;:"\[\]\\]+$""")

    fun valid(email: String): Boolean = email.length <= 254 && EMAIL.matches(email)

    /**
     * `someone@example.com` or `Some One <someone@example.com>`, split by commas or semicolons (a quoted name may
     * hold a comma); each address once. Throws [IllegalArgumentException] naming the first entry that isn't an
     * address, so the person can be told which.
     */
    fun parse(field: String): List<Address> {
        val seen = LinkedHashMap<String, Address>()
        for (part in Headers.splitList(field.replace(';', ',')).map { it.trim() }.filter { it.isNotEmpty() }) {
            val a = Headers.mailbox(part)?.takeIf { valid(it.email) } ?: throw IllegalArgumentException("not an email address: $part")
            seen.putIfAbsent(a.email, a)
        }
        return seen.values.toList()
    }

    /**
     * A draft's field as typed, for its copy in the account's Drafts (#43): the entries that are addresses, each once;
     * one half typed is left out of the copy (the draft keeps it as typed).
     */
    fun lenient(field: String): List<Address> {
        val seen = LinkedHashMap<String, Address>()
        for (part in Headers.splitList(field.replace(';', ',')).map { it.trim() }.filter { it.isNotEmpty() }) {
            val a = Headers.mailbox(part)?.takeIf { valid(it.email) } ?: continue
            seen.putIfAbsent(a.email, a)
        }
        return seen.values.toList()
    }
}

object Outgoing {
    /** The Message-ID a message sent with [sendId] carries, at the sender's own domain. */
    fun messageIdFor(sendId: String, from: String): String = "<$sendId.mail@${from.substringAfter('@')}>"
    private val RFC_1123 = DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.ROOT)

    /**
     * The Message-ID of a draft's copy in [from]'s Drafts (#43): new for each copy made, kept through its replacements,
     * so a copy whose answer was lost is found by it, and the sync knows the copy for Mail's own.
     */
    fun draftMessageId(from: String): String = "<d-${UUID.randomUUID()}.mail@${from.substringAfter('@')}>"

    /** The message as RFC 5322 text, CRLF line ends. [boundary] and [date] are fixed by tests; made up otherwise. */
    fun rfc5322(m: OutgoingMessage, date: ZonedDateTime = ZonedDateTime.now(), boundary: String = "mail-" + UUID.randomUUID()): String {
        require(m.draft || m.to.isNotEmpty() || m.cc.isNotEmpty()) { "a message needs someone to go to" }
        require(m.draft || m.bcc.isEmpty()) { "only a draft keeps Bcc" }
        // Checked here too, so no caller can put a line break or a second address into From, To, Cc or Bcc.
        (listOf(m.from) + m.to + m.cc + m.bcc).forEach { require(Addresses.valid(it.email)) { "not an email address: ${it.email}" } }
        val headers = buildList {
            add("From: ${address(m.from)}")
            if (m.to.isNotEmpty()) add("To: ${m.to.joinToString(",\r\n ") { address(it) }}")
            if (m.cc.isNotEmpty()) add("Cc: ${m.cc.joinToString(",\r\n ") { address(it) }}")
            if (m.bcc.isNotEmpty()) add("Bcc: ${m.bcc.joinToString(",\r\n ") { address(it) }}")
            add("Subject: ${words(m.subject)}")
            add("Date: ${RFC_1123.format(date)}")
            m.messageId?.let { messageId(it) }?.let { add("Message-ID: $it") }
            m.inReplyTo?.let { messageId(it) }?.let { add("In-Reply-To: $it") }
            val refs = (m.references.mapNotNull { messageId(it) } + listOfNotNull(m.inReplyTo?.let { messageId(it) })).distinct()
            if (refs.isNotEmpty()) add("References: ${refs.joinToString("\r\n ")}")
            add("MIME-Version: 1.0")
            add("Content-Type: multipart/alternative; boundary=\"$boundary\"")
        }
        val body = buildString {
            for ((type, content) in listOf("text/plain" to m.text, "text/html" to m.html)) {
                append("--$boundary\r\n")
                append("Content-Type: $type; charset=UTF-8\r\n")
                append("Content-Transfer-Encoding: base64\r\n\r\n")
                append(base64Lines(content))
            }
            append("--$boundary--\r\n")
        }
        return headers.joinToString("\r\n") + "\r\n\r\n" + body
    }

    /** For messages.send's `raw`: the whole message, base64url. */
    fun raw(m: OutgoingMessage, date: ZonedDateTime = ZonedDateTime.now()): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(rfc5322(m, date).toByteArray(StandardCharsets.UTF_8))

    private fun address(a: Address): String {
        val name = a.name?.let(::oneLine)?.takeIf { it.isNotBlank() } ?: return a.email
        val shown = if (plain(name)) "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" else encoded(name)
        return "$shown <${a.email}>"
    }

    /** A Message-ID as `<id@host>`, or null when it isn't one or is too long for a line (nothing else may go into these headers). */
    internal fun messageId(id: String): String? {
        val bare = oneLine(id).trim().removePrefix("<").removeSuffix(">")
        return if (bare.isNotEmpty() && bare.length <= MAX_PLAIN && bare.none { it.isWhitespace() || it == '<' || it == '>' } && '@' in bare) "<$bare>" else null
    }

    /** A header's free text: one line, encoded where it isn't plain ASCII. */
    private fun words(s: String): String = oneLine(s).let { if (plain(it)) it else encoded(it) }

    /** Fits as it is: ASCII, and short enough for one line (a longer text goes as encoded words, which fold). */
    private fun plain(s: String) = ascii(s) && s.length <= MAX_PLAIN

    /** The most of a header's value that goes on its one line unfolded, well inside 998 with the header's name. */
    private const val MAX_PLAIN = 900

    private fun oneLine(s: String) = s.replace(Regex("[\\r\\n\\t]+"), " ")

    private fun ascii(s: String) = s.all { it.code in 0x20..0x7e }

    /** RFC 2047 encoded words, each short enough for a header line, split between characters, never inside one. */
    private fun encoded(s: String): String {
        val chunks = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val ch = String(Character.toChars(cp))
            if ((cur.toString() + ch).toByteArray(StandardCharsets.UTF_8).size > 45) {
                chunks += cur.toString()
                cur.clear()
            }
            cur.append(ch)
            i += Character.charCount(cp)
        }
        if (cur.isNotEmpty()) chunks += cur.toString()
        return chunks.joinToString("\r\n ") { "=?UTF-8?B?" + Base64.getEncoder().encodeToString(it.toByteArray(StandardCharsets.UTF_8)) + "?=" }
    }

    private fun base64Lines(s: String): String =
        Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(s.toByteArray(StandardCharsets.UTF_8)) + "\r\n"
}
