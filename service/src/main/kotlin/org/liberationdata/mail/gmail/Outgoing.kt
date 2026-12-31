package org.liberationdata.mail.gmail

import java.nio.charset.StandardCharsets
import java.nio.file.Path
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
 * MIME boundary, whatever was typed. With files (#137) that same multipart/alternative is the first part of a
 * multipart/mixed, the files after it ([Outgoing.written]); without any, the message is what it was before files. An
 * answer to an invitation (#227) has a third form, its calendar part, last: `text/calendar; method=REPLY`, as RFC 6047
 * has iTIP go by mail, and as Apple Mail and Outlook send it. An invitation sent from Mail (#238) is the same with
 * `method=REQUEST`, and its calendar part attached as invite.ics as well, as Google's are: the alternative and that file
 * are then a multipart/mixed, before any other file.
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
    /** This message's own Message-ID ([Outgoing.messageIdFor]): how a send whose answer was lost is found again, on IMAP. */
    val messageId: String? = null,
    /** Sent through Gmail, which gives a message another Message-ID (#151): the send id, in [Outgoing.SEND_ID], to find it by. */
    val sendId: String? = null,
    /** A draft's copy: which version of it this is, in [Outgoing.DRAFT_VERSION] (#388). */
    val draftVersion: String? = null,
    /**
     * Who it goes to unseen (#254). Written as a Bcc header only where nobody it goes to can read it: a draft's copy in the
     * account's Drafts (#43); a message handed to Gmail, which takes its recipients from its headers and takes the Bcc
     * header out of what it delivers, keeping it in the sender's own copy in Sent; and the copy an IMAP account's Sent is
     * given ([Outgoing.written] with `bcc` true). What goes over SMTP never carries it (`bcc` false): there the Bcc people
     * are the envelope's alone, as for every SMTP client. Outlook is given them in a field of their own (#255), no header.
     */
    val bcc: List<Address> = emptyList(),
    /** A draft's copy (#43): it may have no one to go to yet. */
    val draft: Boolean = false,
    /** The files on it, in order ([Outgoing.written]). */
    val files: List<OutgoingFile> = emptyList(),
    /** An iTIP message's iCalendar (#227, #238): a third part of the alternative, `text/calendar; method=<calendarMethod>` (RFC 6047). */
    val calendar: String? = null,
    /** REPLY, REQUEST or CANCEL: the calendar part's METHOD, which its Content-Type repeats. */
    val calendarMethod: String = "REPLY",
    /** The calendar part attached as invite.ics too (`application/ics`), as Google's invitations carry it. */
    val calendarFile: Boolean = false,
)

/** A file to send: what Mail recorded of it as it was attached, and where its bytes are ([org.liberationdata.mail.store.OutgoingFiles]). */
data class OutgoingFile(val name: String, val type: String, val charset: String?, val size: Long, val sha256: String, val path: Path) {
    /** Said when its bytes aren't there as they were recorded: the message is never sent without it, nor with others. */
    val gone: String get() = "“$name” isn't on this computer any more, or has changed since it was attached, so nothing was sent. Remove it and attach it again."
}

/**
 * The To and Cc fields as typed, read with [Headers]' parser, each address checked before anything is sent. Compose
 * mirrors this rule (src/addresses.ts) to say which entry isn't an address before its window closes: a change here
 * goes there too, and into the table both tests read (address-cases.json, AddressCasesTest); the fields both sides make
 * from address-fuzz.json are held to this side's reading of each (AddressFuzzTest, `./gradlew regenerateAddressFuzz`).
 */
object Addresses {
    /** A domain has no `?` or `#`: a mail link's subject or part left on it (#776). */
    private val EMAIL = Regex("""^[^\s@<>(),;:"\[\]\\]+@[^\s@<>(),;:"\[\]\\?#]+\.[^\s@<>(),;:"\[\]\\?#]+$""")

    /**
     * In an address, what doesn't show (format characters, and Unicode's other default-ignorable ones: the combining
     * grapheme joiner, Hangul fillers, Khmer inherent vowels, variation selectors), quote marks other than ASCII's, and
     * what is no letter this JVM knows (#776): a code point not assigned in its Unicode, which a newer Unicode may
     * lowercase where an older one doesn't, so Compose and the service would read it as two addresses (refused by
     * whichever is older, so never sent as another), and one for private use, which each font draws its own way. Control
     * characters are named as it is sent, more nearly ([whole]): a misread address (Sending), a character Mail can't send
     * ([unsendable]), or one Outlook can't take (GraphOutbox).
     */
    private val HIDDEN = Regex("""[\p{Cn}\p{Co}\p{Cf}\u034f\u115f\u1160\u17b4\u17b5\u180b-\u180f\u2065\u3164\ufe00-\ufe0f\uffa0\ufff0-\ufff8\x{E0000}-\x{E0FFF}\u2018-\u201f\u00ab\u00bb\u2039\u203a\u300c-\u300f\u301d-\u301f\uff02\uff07]""")

    /** Of [HIDDEN], a letter this JVM's Unicode may only be too old for, and one for private use: said, as nothing of it shows (#797). */
    private val UNKNOWN = Regex("""[\p{Cn}\p{Co}]""")
    /** Joiners (ZWNJ, ZWJ), which don't show: some Persian and Indic domains are written with one (#798). */
    private val JOINERS = Regex("[\\u200c\\u200d]")

    /** The joiner in [email]'s domain, when it is all that is wrong with it and is among letters that take one: in a domain of ASCII's it was only copied along. */
    private fun joinerIn(email: String): String? {
        val local = email.substringBeforeLast('@')
        val domain = email.substringAfterLast('@')
        val takesOne = domain.split('.').filter { JOINERS.containsMatchIn(it) }.all { l -> l.replace(JOINERS, "").any { it.code > 127 } }
        return if (takesOne && valid("$local@${domain.replace(JOINERS, "")}")) JOINERS.find(domain)?.value else null
    }

    /**
     * Bidi embeddings, overrides and isolates: they reorder text as it is shown, so an address could be shown as another
     * (#776). An entry with one anywhere, name or address, isn't an address.
     */
    private val REORDERS = Regex("""[\u202a-\u202e\u2066-\u2069]""")

    /**
     * An address as a header has it, read as written: [valid]'s rule but for what doesn't show, which a sender's may hold.
     * A Quiet rule's (#778) is a sender's, matched as written, so a rule for one with such a mark is kept (#776).
     */
    fun written(email: String): Boolean = email.length <= 254 && EMAIL.matches(email)

    /** An address Mail would send to, with nothing in it that doesn't show. */
    fun valid(email: String): Boolean = written(email) && !HIDDEN.containsMatchIn(email)

    /** An address Mail would send to that can go into a header as it is: the one rule for every address put in one ([valid], [whole]). */
    fun sendable(email: String): Boolean = valid(email) && whole(email)

    /**
     * Whether [email] can go into a header as it is: no control character (NUL, U+0085, any C0 or C1), which [valid]
     * leaves to the send step to name ([unsendable], a misread address, Outlook's), nor half of a letter, which UTF-8
     * would write as another (#776).
     */
    fun whole(email: String): Boolean = email.none(Char::isISOControl) && String(email.toByteArray()) == email

    /**
     * What is wrong with [entry] when it would be an address but for a character Mail doesn't know, or one for private
     * use (#797), or for a joiner in its domain, whose xn-- form is taken (#798): said after the entry. Null for any other, one with something else wrong too among them. Compose says the same (src/addresses.ts whyNot).
     */
    fun whyNot(entry: String): String? {
        if (REORDERS.containsMatchIn(entry)) return null
        val email = Headers.mailbox(entry, copied = true)?.email?.takeIf(::written) ?: return null
        joinerIn(email)?.let { return "has a character that doesn’t show (U+%04X) in its domain, so Mail doesn’t send to it. Type the domain in its xn-- form instead.".format(it.codePointAt(0)) }
        val c = email.takeIf { valid(it.replace(UNKNOWN, "x")) }?.let { UNKNOWN.find(it) }?.value?.codePointAt(0) ?: return null
        val code = "U+%04X".format(c)
        return if (Character.getType(c) == Character.PRIVATE_USE.toInt()) "has a private-use character ($code), which computers show differently, so Mail doesn’t send to it. Type the address without it."
        else "has a character this version of Mail doesn’t know ($code), so it can’t send to it. A newer Mail may know it."
    }

    /** The address of one entry of a field: null for none, or for one reordered as it is shown. */
    private fun addressOf(part: String): Address? =
        if (REORDERS.containsMatchIn(part)) null else Headers.mailbox(part, copied = true)?.takeIf { valid(it.email) }

    /**
     * `someone@example.com` or `Some One <someone@example.com>`, split by commas or semicolons (a quoted name may
     * hold a comma); each address once. Throws [IllegalArgumentException] naming the first entry that isn't an
     * address, so the person can be told which.
     */
    fun parse(field: String): List<Address> {
        val seen = LinkedHashMap<String, Address>()
        for (part in Headers.splitList(field, copied = true).map { it.trim() }.filter { it.isNotEmpty() }) {
            val a = addressOf(part) ?: throw IllegalArgumentException("not an email address: $part")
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
        for (part in Headers.splitList(field, copied = true).map { it.trim() }.filter { it.isNotEmpty() }) {
            // One that can't go into a header ([whole]) is left out too: the copy is written as a message is.
            val a = addressOf(part)?.takeIf { sendable(it.email) } ?: continue
            seen.putIfAbsent(a.email, a)
        }
        return seen.values.toList()
    }

    /** Whether [field] holds something that isn't an address (yet), or can't go into a header ([whole]): what [lenient] leaves out. */
    fun halfTyped(field: String): Boolean = runCatching { parse(field) }.getOrNull()?.all { sendable(it.email) } != true
}

object Outgoing {
    /**
     * The header a message sent through Gmail carries its send id in: a random id made for that message alone, which says
     * nothing of the person, the computer or the app to whoever gets it, and no more than the Message-ID made from it would.
     */
    const val SEND_ID = "X-Send-ID"

    /**
     * The header a draft's copy on IMAP says in which version of it it is: a random id made for that one, as [SEND_ID] is.
     * Told by it from another app's edit of the draft, which may keep its Message-ID.
     */
    const val DRAFT_VERSION = "X-Draft-Version"

    /** The Message-ID a message sent with [sendId] carries, at the sender's own domain. */
    fun messageIdFor(sendId: String, from: String): String = "<$sendId.mail@${from.substringAfter('@')}>"
    private val RFC_1123 = DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.ROOT)

    /**
     * The Message-ID of a draft's copy in [from]'s Drafts (#43): new for each copy made, kept through its replacements,
     * so a copy whose answer was lost is found by it, and the sync knows the copy for Mail's own.
     */
    fun draftMessageId(from: String): String = "<d-${UUID.randomUUID()}.mail@${from.substringAfter('@')}>"

    /** The message as RFC 5322 text, CRLF line ends: one without files. [boundary] and [date] are fixed by tests; made up otherwise. */
    fun rfc5322(m: OutgoingMessage, date: ZonedDateTime = ZonedDateTime.now(), boundary: String = "mail-" + UUID.randomUUID(), bcc: Boolean = true): String {
        require(m.files.isEmpty()) { "a message with files is written by written()" }
        if (m.calendarFile) {
            val outer = "files-$boundary"
            return headers(m, date, mixedType(outer), bcc) + "--$outer\r\nContent-Type: ${alternativeType(boundary)}\r\n\r\n" + alternative(m, boundary) + icsFile(m, outer) + "--$outer--\r\n"
        }
        return headers(m, date, alternativeType(boundary), bcc) + alternative(m, boundary)
    }

    private fun mixedType(outer: String) = "multipart/mixed; boundary=\"$outer\""

    /** The calendar part again, as the file invite.ics, after [outer]'s boundary; nothing without one. */
    private fun icsFile(m: OutgoingMessage, outer: String): String {
        val cal = m.calendar?.takeIf { m.calendarFile } ?: return ""
        return "--$outer\r\nContent-Type: application/ics; name=\"invite.ics\"\r\nContent-Transfer-Encoding: base64\r\n" +
            "Content-Disposition: attachment; filename=\"invite.ics\"\r\n\r\n" + base64Lines(cal)
    }

    /**
     * The message as it is sent, its files read from the disk as it goes: without files, [rfc5322]'s bytes; with them, a
     * multipart/mixed of the same multipart/alternative and each file, in order.
     *
     * A file goes as an attachment, base64. Its name is in Content-Disposition as RFC 2231 has it, in pieces when long,
     * and in Content-Type as RFC 2047 words, which RFC 2047 doesn't allow there but mail apps that don't read the first
     * do; a short plain ASCII name is written as it is in both. Its type is Mail's own ([org.liberationdata.mail.store.FileKind.typeOf]):
     * text that isn't UTF-8, or a message kept as a file (which RFC 2046 doesn't let be base64), goes as plain bytes, so
     * nothing on the way converts it; its name still says what it is.
     *
     * [bcc]: whether [OutgoingMessage.bcc] is written as a header. False for what goes over SMTP, whose Bcc people are
     * the envelope's alone; otherwise the same bytes, so the two differ by that header only.
     */
    fun written(m: OutgoingMessage, date: ZonedDateTime = ZonedDateTime.now(), boundary: String = "mail-" + UUID.randomUUID(), bcc: Boolean = true): WrittenMail {
        fun bytes(s: String) = s.toByteArray(StandardCharsets.UTF_8)
        if (m.files.isEmpty() && !m.calendarFile) return WrittenMail(bytes(headers(m, date, alternativeType(boundary), bcc)), listOf(bytes(alternative(m, boundary))))
        val outer = "files-$boundary"
        return WrittenMail(
            bytes(headers(m, date, mixedType(outer), bcc)),
            buildList {
                add(bytes("--$outer\r\nContent-Type: ${alternativeType(boundary)}\r\n\r\n" + alternative(m, boundary) + icsFile(m, outer)))
                for (f in m.files) {
                    // An empty file still has its (empty) line, so the boundary after it stands on a line of its own.
                    add(bytes("--$outer\r\n" + fileHeaders(f) + "\r\n\r\n" + if (f.size == 0L) "\r\n" else ""))
                    add(f)
                }
                add(bytes("--$outer--\r\n"))
            },
        )
    }

    private fun alternativeType(boundary: String) = "multipart/alternative; boundary=\"$boundary\""

    private fun fileHeaders(f: OutgoingFile): String {
        val type = when {
            f.type.startsWith("text/") -> if (f.charset != null) "${f.type}; charset=${f.charset}" else BYTES
            f.type.startsWith("message/") || f.type.startsWith("multipart/") -> BYTES
            else -> f.type
        }
        val name = oneLine(f.name)
        val simple = ascii(name) && name.length <= 60 && name.none { it == '"' || it == '\\' } && "=?" !in name
        return "Content-Type: $type;\r\n name=\"${if (simple) name else encoded(name, 39)}\"\r\n" +
            "Content-Transfer-Encoding: base64\r\n" +
            "Content-Disposition: attachment;\r\n ${if (simple) "filename=\"$name\"" else rfc2231("filename", name)}"
    }

    private const val BYTES = "application/octet-stream"

    /** A parameter as RFC 2231 writes it: percent-encoded UTF-8, in numbered pieces of a line each, split between characters. */
    private fun rfc2231(parameter: String, value: String): String {
        val pieces = mutableListOf(StringBuilder())
        for (cp in value.codePoints()) {
            val c = String(Character.toChars(cp)).toByteArray(StandardCharsets.UTF_8)
                .joinToString("") { b -> (b.toInt() and 0xff).let { if (it < 0x80 && (Character.isLetterOrDigit(it) || it.toChar() in "-._")) it.toChar().toString() else "%%%02X".format(it) } }
            if (pieces.last().length + c.length > 54) pieces += StringBuilder()
            pieces.last().append(c)
        }
        if (pieces.size == 1) return "$parameter*=UTF-8''${pieces[0]}"
        return pieces.withIndex().joinToString(";\r\n ") { (i, p) -> "$parameter*$i*=${if (i == 0) "UTF-8''" else ""}$p" }
    }

    /** The header lines and the empty line after them, with [contentType] the whole message's. */
    private fun headers(m: OutgoingMessage, date: ZonedDateTime, contentType: String, bcc: Boolean): String {
        require(m.draft || m.to.isNotEmpty() || m.cc.isNotEmpty() || m.bcc.isNotEmpty()) { "a message needs someone to go to" }
        // Checked here too, so no caller can put a line break or a second address into From, To, Cc or Bcc.
        (listOf(m.from) + m.to + m.cc + m.bcc).forEach { require(Addresses.sendable(it.email)) { "not an email address: ${it.email.filterNot(Char::isISOControl)}" } }
        val headers = buildList {
            add("From: ${address(m.from)}")
            if (m.to.isNotEmpty()) add("To: ${m.to.joinToString(",\r\n ") { address(it) }}")
            if (m.cc.isNotEmpty()) add("Cc: ${m.cc.joinToString(",\r\n ") { address(it) }}")
            if (bcc && m.bcc.isNotEmpty()) add("Bcc: ${m.bcc.joinToString(",\r\n ") { address(it) }}")
            add("Subject: ${words(m.subject)}")
            add("Date: ${RFC_1123.format(date)}")
            m.messageId?.let { messageId(it) }?.let { add("Message-ID: $it") }
            m.sendId?.let {
                require(it.length <= 64 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' }) { "not a send id" }
                add("$SEND_ID: $it")
            }
            m.draftVersion?.let { add("$DRAFT_VERSION: ${UUID.fromString(it)}") }
            m.inReplyTo?.let { messageId(it) }?.let { add("In-Reply-To: $it") }
            val refs = (m.references.mapNotNull { messageId(it) } + listOfNotNull(m.inReplyTo?.let { messageId(it) })).distinct()
            if (refs.isNotEmpty()) add("References: ${refs.joinToString("\r\n ")}")
            add("MIME-Version: 1.0")
            add("Content-Type: $contentType")
        }
        return headers.joinToString("\r\n") + "\r\n\r\n"
    }

    /** Both forms of the body, between [boundary]s. */
    private fun alternative(m: OutgoingMessage, boundary: String): String = buildString {
        val parts = listOf("text/plain" to m.text, "text/html" to m.html) + listOfNotNull(m.calendar?.let { "text/calendar" to it })
        for ((type, content) in parts) {
            append("--$boundary\r\n")
            append("Content-Type: $type; charset=UTF-8${if (type == "text/calendar") "; method=${method(m.calendarMethod)}" else ""}\r\n")
            append("Content-Transfer-Encoding: base64\r\n\r\n")
            append(base64Lines(content))
        }
        append("--$boundary--\r\n")
    }

    /** A calendar part's METHOD for its Content-Type: one of iTIP's that Mail sends, nothing else. */
    private fun method(m: String): String = m.takeIf { it in setOf("REPLY", "REQUEST", "CANCEL") } ?: throw IllegalArgumentException("not a method Mail sends")

    /** The whole message, base64url, as Gmail's `raw` takes it: one without files. */
    fun raw(m: OutgoingMessage, date: ZonedDateTime = ZonedDateTime.now()): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(rfc5322(m, date).toByteArray(StandardCharsets.UTF_8))

    private fun address(a: Address): String {
        val name = a.name?.let(::oneLine)?.takeIf { it.isNotBlank() } ?: return a.email
        val shown = if (plain(name)) "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" else encoded(name)
        return "$shown <${a.email}>"
    }

    /** A Message-ID, as it is or as mail over IMAP is stored with it ([Headers.utf8]), as `<id@host>`, or null when it isn't one or is too long for a line (nothing else may go into these headers). */
    internal fun messageId(id: String): String? {
        val bare = oneLine(Headers.utf8(id)).trim().removePrefix("<").removeSuffix(">")
        return if (bare.isNotEmpty() && bare.toByteArray().size <= MAX_PLAIN && bare.none { it.isWhitespace() || it == '<' || it == '>' } && '@' in bare) "<$bare>" else null
    }

    /** A header's free text: one line, encoded where it isn't plain ASCII. */
    private fun words(s: String): String = oneLine(s).let { if (plain(it)) it else encoded(it) }

    /** Fits as it is: ASCII, and short enough for one line (a longer text goes as encoded words, which fold). */
    private fun plain(s: String) = ascii(s) && s.length <= MAX_PLAIN

    /** The most of a header's value that goes on its one line unfolded, well inside 998 with the header's name. */
    private const val MAX_PLAIN = 900

    private fun oneLine(s: String) = s.replace(Regex("[\\r\\n\\t]+"), " ")

    private fun ascii(s: String) = s.all { it.code in 0x20..0x7e }

    /** RFC 2047 encoded words, each short enough for a header line, split between characters, never inside one: [most] bytes of the text in each. */
    private fun encoded(s: String, most: Int = 45): String {
        val chunks = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val ch = String(Character.toChars(cp))
            if ((cur.toString() + ch).toByteArray(StandardCharsets.UTF_8).size > most) {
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
