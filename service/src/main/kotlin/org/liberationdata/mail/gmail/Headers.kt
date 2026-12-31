package org.liberationdata.mail.gmail

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.Locale

/** One mailbox of an address header: `Ada Lindqvist <ada@example.com>` is the name and the address. */
data class Address(val email: String, val name: String?)

/*
 * Header values as Gmail gives them. Gmail usually decodes RFC 2047 encoded words already; what it leaves is decoded
 * here. Address lists follow RFC 5322 closely enough for real mail: quoted names may hold commas and angle brackets,
 * comments in parentheses are dropped (or kept as the name for `ada@example.com (Ada)`), groups (`Team: a@x, b@y;`)
 * give their members, and an address with no `@` (`undisclosed-recipients:;`) is skipped. An encoded word is never
 * part of an address (RFC 2047, section 5), so a list is split, and its addresses read, before any is decoded.
 */
object Headers {

    /**
     * The message ids in a Message-ID, In-Reply-To or References header (RFC 5322 msg-id, `<left@right>`), in order,
     * each once, without the angle brackets and with surrounding space gone. Ids are compared as written: their left
     * part is case-sensitive. Text outside brackets (comments, a phrase some old clients add to In-Reply-To) is left out;
     * a header with no brackets at all is taken whole, as some clients write a bare id.
     */
    fun messageIds(value: String?): List<String> {
        if (value.isNullOrBlank()) return emptyList()
        val bracketed = Regex("<([^<>\\s]+)>").findAll(value).map { it.groupValues[1] }.toList()
        val ids = bracketed.ifEmpty { value.trim().takeIf { '@' in it && it.none(Char::isWhitespace) }?.let(::listOf).orEmpty() }
        return ids.distinct()
    }

    /**
     * A header as Angus reads it, a character for each byte, with its UTF-8 read where it is that (RFC 6532: an address
     * with letters outside ASCII, #595); any other as it is.
     */
    fun utf8(value: String): String {
        if (value.all { it.code < 128 } || value.any { it.code > 255 }) return value
        return runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(value.toByteArray(Charsets.ISO_8859_1))).toString() }.getOrDefault(value)
    }

    /** The addresses of a From, To or Cc header, in order, each address once, lowercased. */
    fun addresses(value: String?): List<Address> {
        if (value.isNullOrBlank()) return emptyList()
        // Each encoded word is set aside while the list is read, whatever is in it, and read back in the name it is of.
        val words = mutableListOf<String>()
        val bare = encodedWord.replace(value.replace(ASIDE, "\uFFFD").replace(ASIDE_END, "\uFFFD")) { "$ASIDE${words.size}$ASIDE_END".also { _ -> words += it.value } }
        val found = mutableListOf<Address>()
        val guessed = mutableListOf<Address>()
        for (entry in splitList(bare)) {
            val a = mailbox(entry)
            if (a != null && ASIDE !in a.email) found += a.copy(name = a.name?.let { nameOf(it, words) }?.takeUnless { it.equals(a.email, ignoreCase = true) })
            // Some programs encode the address too, though it can't be read then without a guess: better than leaving
            // someone out, but after those that can.
            else if (ASIDE in entry) guessed += splitList(decodeWords(putBack(entry, words))).mapNotNull(::mailbox)
        }
        return (found + guessed).distinctBy { it.email }
    }

    /** A name as [mailbox] gives it, its encoded [words] put back and read. */
    private fun nameOf(name: String, words: List<String>): String? = if (ASIDE in name) plainName(decodeWords(putBack(name, words))) else name

    private fun putBack(text: String, words: List<String>): String = asideWord.replace(text) { words[it.groupValues[1].toInt()] }

    /** Around the number of an encoded word set aside: characters of no script (Unicode's private use). */
    private const val ASIDE = "\uE000"
    private const val ASIDE_END = "\uE001"
    private val asideWord = Regex("$ASIDE([0-9]+)$ASIDE_END")

    /**
     * The address of a From header that can be read one way only: a name, or none, and one address after it in angle
     * brackets; or an address alone, or with a comment after it. Null for every other, though it may well be right: this
     * is for what is said of the address itself, as that it is proven. [addresses] is for showing, and takes what comes.
     */
    fun soleAddress(value: String?): String? {
        if (value == null || value.length > MAX_SOLE) return null
        // A list of two has a comma between them and an `@` in each, however its quotes and comments are read.
        if (',' in value && value.count { it == '@' } > 1) return null
        val (named, twice, bracketed, alone) = (oneSender.matchEntire(value) ?: return null).destructured
        // An address for a name is one more address, unless it is the same.
        if (named.isNotEmpty() && !named.equals(twice, ignoreCase = true)) return null
        return (bracketed + twice + alone).lowercase(Locale.ROOT)
    }

    /** Far longer than a name and an address are. */
    private const val MAX_SOLE = 2000

    private val oneSender = run {
        val address = """[A-Za-z0-9!#$%&*+/=?^_`{|}~.-][A-Za-z0-9!#$%&'*+/=?^_`{|}~.-]*@[A-Za-z0-9.-]+"""
        val comment = """\([^()"\\<>@]*+\)"""
        val name = """(?:[^"\\<>(),;:@]++|"[^"\\<>;]*+"|$comment)*+"""
        Regex("""\s*(?:($address)\s*<($address)>|$name<($address)>|($address)\s*(?:$comment)?)\s*""")
    }

    /**
     * Splits at top-level commas (and a group's `:` and `;`), outside quotes, angle brackets and comments. [copied]: a
     * field typed or pasted into ([Addresses]), whose entries are read as copied (#776); never a header received, whose
     * address is read as it was written, so it can't be made to look like another's.
     */
    internal fun splitList(value: String, copied: Boolean = false): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quoted = false
        var angle = 0
        var comment = 0
        var at = false
        // Whether cur is a mail link: its scheme looked for once, so a long paste of colons after it isn't quadratic.
        var link = false
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                quoted && c == '\\' && i + 1 < value.length -> { cur.append(c).append(value[i + 1]); at = at || value[i + 1] == '@'; i++ }
                c == '"' && comment == 0 -> { quoted = !quoted; cur.append(c) }
                quoted -> cur.append(c)
                c == '(' -> { comment++; cur.append(c) }
                c == ')' && comment > 0 -> { comment--; cur.append(c) }
                comment > 0 -> cur.append(c)
                c == '<' -> { angle++; cur.append(c) }
                c == '>' && angle > 0 -> { angle--; cur.append(c) }
                angle > 0 -> cur.append(c)
                // A group's display name ends at ':' (when no '@' came yet), and the group at ';'.
                // A mail link's `mailto:` is no group: its entry keeps it, so its `?…` and %-escapes are read as a link's (#776).
                c == ':' && !at -> {
                    link = link || copied && isMailto(bare(cur.toString()) + ":")
                    if (link) cur.append(c) else cur.clear()
                }
                c == ',' || c == ';' -> { out += cur.toString(); cur.clear(); at = false; link = false }
                else -> cur.append(c)
            }
            at = at || c == '@'
            i++
        }
        out += cur.toString()
        return out.map { if (copied) it.trim(::blank) else it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * Marks that don't show, copied with an address (#776): the soft hyphen, the Arabic letter mark, the Mongolian vowel
     * separator, the zero-width space, non-joiner and joiner, the left-to-right and right-to-left marks, the word joiner
     * and the invisible operators, and the byte order mark. At an entry's or an address's ends they are space.
     */
    private const val UNSEEN = "\u00ad\u061c\u180e\u200b\u200c\u200d\u200e\u200f\u2060\u2061\u2062\u2063\u2064\ufeff"

    /** Quote marks an address is copied in (#776): straight, curly, low, angle, corner and full-width. */
    private const val QUOTES = "'\"\u2018\u2019\u201a\u201b\u201c\u201d\u201e\u201f\u00ab\u00bb\u2039\u203a\u300c\u300d\u300e\u300f\u301d\u301e\u301f\uff02\uff07"

    private fun blank(c: Char): Boolean = c.isWhitespace() || c in UNSEEN

    /** [s] without its space, then without the quote marks and marks that don't show at its ends (#776): a space inside the quotes stays. */
    private fun bare(s: String): String = s.trim(::blank).trim { it in UNSEEN || it in QUOTES }

    /** Whether [s] begins with a mail link's scheme, in any case: `mailto:` (RFC 6068). */
    private fun isMailto(s: String): Boolean = s.take(7).lowercase(Locale.ROOT) == "mailto:"

    /**
     * The address of a mail link, [link] after its `mailto:` (#776): up to its `?`, whose subject, cc, bcc and body are
     * never read (no one is added that the field doesn't show), with its %-escapes read as UTF-8. Null for an escape that
     * isn't one, or for one that makes a control character (a line break, NUL): no address has one, and none goes into
     * a header. A comma escaped in it is read as one, so it isn't an address.
     */
    private fun mailtoAddress(link: String): String? = percentDecoded(link.substringBefore('?'))?.takeUnless { it.any(Char::isISOControl) }

    /** [text] with each run of %-escapes read as UTF-8, as JavaScript's decodeURIComponent reads it (`+` stays); null for a bad one. */
    private fun percentDecoded(text: String): String? {
        if ('%' !in text) return text
        val out = StringBuilder()
        val utf8 = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        var i = 0
        while (i < text.length) {
            if (text[i] != '%') {
                out.append(text[i++])
                continue
            }
            val bytes = java.io.ByteArrayOutputStream()
            while (i < text.length && text[i] == '%') {
                if (i + 2 >= text.length) return null
                val hi = hex(text[i + 1]) ?: return null
                val lo = hex(text[i + 2]) ?: return null
                bytes.write(hi * 16 + lo)
                i += 3
            }
            out.append(runCatching { utf8.decode(ByteBuffer.wrap(bytes.toByteArray())) }.getOrNull() ?: return null)
        }
        return out.toString()
    }

    /** An ASCII hex digit's value, as a %-escape has it: not the other digits and letters Char.digitToIntOrNull takes. */
    private fun hex(c: Char): Int? = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> null
    }

    /** One mailbox: `Name <addr>`, `<addr>`, `addr`, or `addr (Name)`. [copied]: as [splitList]'s. */
    internal fun mailbox(text: String, copied: Boolean = false): Address? {
        val lt = lastOutsideQuotes(text, '<')
        val (rawName, rawAddr) = if (lt >= 0) {
            val gt = text.indexOf('>', lt)
            text.substring(0, lt) to text.substring(lt + 1, if (gt > lt) gt else text.length)
        } else {
            val comment = comments.find(text.substring(0, commentsEnd(text)))?.value?.drop(1)?.dropLast(1)
            (comment ?: "") to replaceComments(text, "")
        }
        val email = if (copied) {
            // As copied (#776): in quote marks of any kind, with marks that don't show at its ends, or as a mail link.
            var e = bare(rawAddr)
            if (isMailto(e)) e = bare(mailtoAddress(e.substring(7)) ?: return null)
            // A letter at a time, as Compose lowercases it: a whole string's final sigma is read by context, which JavaScript reads otherwise.
            buildString { e.codePoints().forEach { append(String(Character.toChars(it)).lowercase(Locale.ROOT)) } }
        } else {
            rawAddr.trim().removePrefix("mailto:").trim().trim('\'', '"').lowercase(Locale.ROOT)
        }
        if (!email.contains('@') || email.startsWith('@') || email.endsWith('@') || email.any { it.isWhitespace() }) return null
        val name = cleanName(rawName)
        return Address(email, name?.takeUnless { it.equals(email, ignoreCase = true) })
    }

    /** Where to stop looking for comments in [text]: past its last `)`, each `(` would be followed to the end. */
    private fun commentsEnd(text: String): Int = text.lastIndexOf(')') + 1

    /** Each `(…)` of [text] as [by]. */
    private fun replaceComments(text: String, by: String): String {
        val end = commentsEnd(text)
        return text.substring(0, end).replace(comments, by) + text.substring(end)
    }

    private val comments = Regex("""\([^)]*\)""")

    private fun lastOutsideQuotes(text: String, ch: Char): Int {
        var quoted = false
        var found = -1
        for ((i, c) in text.withIndex()) {
            if (c == '"' && (i == 0 || text[i - 1] != '\\')) quoted = !quoted
            else if (c == ch && !quoted) found = i
        }
        return found
    }

    private fun cleanName(raw: String): String? = plainName(replaceComments(raw, " "))

    /** [text] without the quotes around it, and its spaces tidied. */
    private fun plainName(text: String): String? {
        var s = text.trim()
        if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) s = s.substring(1, s.length - 1)
        s = s.replace("\\\"", "\"").replace("\\\\", "\\").replace(Regex("""\s+"""), " ").trim().trim('\'').trim()
        return s.ifEmpty { null }
    }

    private val encodedWord = Regex("""=\?([^?\s]+)\?([BbQq])\?([^?\s]*)\?=""")

    /** Decodes RFC 2047 encoded words (`=?UTF-8?B?…?=`); whitespace between two of them goes, as the RFC says. */
    fun decodeWords(value: String): String {
        if (!value.contains("=?")) return value
        val joined = value.replace(Regex("""(\?=)\s+(=\?)"""), "$1$2")
        return encodedWord.replace(joined) { m ->
            val charset = runCatching { Charset.forName(m.groupValues[1].substringBefore('*')) }.getOrNull()
                ?: return@replace m.value
            val text = m.groupValues[3]
            val bytes = runCatching {
                if (m.groupValues[2].equals("B", ignoreCase = true)) Base64.getMimeDecoder().decode(text) else qDecode(text)
            }.getOrNull() ?: return@replace m.value
            String(bytes, charset)
        }
    }

    private fun qDecode(text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '_' -> out.write(' '.code)
                c == '=' && i + 2 < text.length -> {
                    out.write(text.substring(i + 1, i + 3).toInt(16)); i += 2
                }
                else -> out.write(c.code)
            }
            i++
        }
        return out.toByteArray()
    }

    /** The Date header as an instant in epoch millis, or null where it doesn't parse. */
    fun date(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        // Drop a trailing comment ("(UTC)") and a day name, which RFC 1123's parser is strict about.
        var s = replaceComments(value, "").trim().replace(Regex("""\s+"""), " ")
        s = s.replace(Regex("""^[A-Za-z]{3},\s*"""), "")
        // Two-digit years and named zones are obsolete but seen; RFC 1123 wants a four-digit year and a numeric zone.
        s = s.replace(Regex("""\b(UT|GMT|UTC|Z)$"""), "+0000")
        val formats = listOf("d MMM yyyy HH:mm:ss Z", "d MMM yyyy HH:mm Z", "d MMM yy HH:mm:ss Z")
        for (f in formats) {
            try {
                return ZonedDateTime.parse(s, DateTimeFormatter.ofPattern(f, Locale.ENGLISH)).toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
            }
        }
        return null
    }
}
