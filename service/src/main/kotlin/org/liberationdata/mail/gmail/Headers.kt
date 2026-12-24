package org.liberationdata.mail.gmail

import java.nio.charset.Charset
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
 * give their members, and an address with no `@` (`undisclosed-recipients:;`) is skipped. An encoded word is only ever
 * part of a name (RFC 2047, section 5), so a list is split, and its addresses read, before any is decoded.
 */
object Headers {
    private val encodedWord = Regex("""=\?([^?\s]+)\?([BbQq])\?([^?\s]*)\?=""")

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

    /** The addresses of a From, To or Cc header, in order, each address once, lowercased. */
    fun addresses(value: String?): List<Address> {
        if (value.isNullOrBlank()) return emptyList()
        val seen = LinkedHashMap<String, Address>()
        for (part in splitList(value)) {
            val a = mailbox(part) ?: continue
            seen.putIfAbsent(a.email, a.copy(name = a.name?.let(::decodedName)?.takeUnless { it.equals(a.email, ignoreCase = true) }))
        }
        return seen.values.toList()
    }

    /**
     * The address of a From header that names one sender beyond doubt; null for several, or where which it is could be
     * read two ways. For what is said of the address itself, as that it is proven: [addresses] is for showing.
     */
    fun soleAddress(value: String?): String? {
        if (value == null || value.length > MAX_SOLE) return null
        val part = splitList(value).singleOrNull() ?: return null
        val bare = part.replace(encodedWord, " ").replace(Regex(""""(?:[^"\\]++|\\.)*+""""), " ").replace(Regex("""\([^()]*\)"""), " ")
        if ('"' in bare || '(' in bare || bare.count { it == '<' } > 1) return null
        return mailbox(bare)?.email?.takeIf { it.count { c -> c == '@' } == 1 }
    }

    /** Far longer than a name and an address are. */
    private const val MAX_SOLE = 2000

    /** A name as written, its encoded words read; quotes around the whole of it go. */
    private fun decodedName(written: String): String? {
        val s = decodeWords(written).replace(Regex("""\s+"""), " ").trim()
        return (if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) s.substring(1, s.length - 1) else s).trim().ifEmpty { null }
    }

    /** Splits at top-level commas (and a group's `:` and `;`), outside quotes, angle brackets, comments and encoded words. */
    internal fun splitList(value: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quoted = false
        var angle = 0
        var comment = 0
        var i = 0
        while (i < value.length) {
            val c = value[i]
            val word = if (c == '=' && !quoted && angle == 0) encodedWord.matchAt(value, i) else null
            when {
                word != null -> { cur.append(word.value); i += word.value.length - 1 }
                quoted && c == '\\' && i + 1 < value.length -> { cur.append(c).append(value[i + 1]); i++ }
                c == '"' && comment == 0 -> { quoted = !quoted; cur.append(c) }
                quoted -> cur.append(c)
                c == '(' -> { comment++; cur.append(c) }
                c == ')' && comment > 0 -> { comment--; cur.append(c) }
                comment > 0 -> cur.append(c)
                c == '<' -> { angle++; cur.append(c) }
                c == '>' && angle > 0 -> { angle--; cur.append(c) }
                angle > 0 -> cur.append(c)
                // A group's display name ends at ':' (when no '@' came yet), and the group at ';'.
                c == ':' && !cur.contains('@') -> cur.clear()
                c == ',' || c == ';' -> { out += cur.toString(); cur.clear() }
                else -> cur.append(c)
            }
            i++
        }
        out += cur.toString()
        return out.map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** One mailbox: `Name <addr>`, `<addr>`, `addr`, or `addr (Name)`. */
    internal fun mailbox(text: String): Address? {
        val lt = lastOutsideQuotes(text, '<')
        val (rawName, rawAddr) = if (lt >= 0) {
            val gt = text.indexOf('>', lt)
            text.substring(0, lt) to text.substring(lt + 1, if (gt > lt) gt else text.length)
        } else {
            val comment = Regex("""\(([^)]*)\)""").find(text)?.groupValues?.get(1)
            (comment ?: "") to text.replace(Regex("""\([^)]*\)"""), "")
        }
        val email = rawAddr.trim().removePrefix("mailto:").trim().trim('\'', '"').lowercase(Locale.ROOT)
        if (!email.contains('@') || email.startsWith('@') || email.endsWith('@') || email.any { it.isWhitespace() }) return null
        val name = cleanName(rawName)
        return Address(email, name?.takeUnless { it.equals(email, ignoreCase = true) })
    }

    private fun lastOutsideQuotes(text: String, ch: Char): Int {
        var quoted = false
        var found = -1
        for ((i, c) in text.withIndex()) {
            if (c == '"' && (i == 0 || text[i - 1] != '\\')) quoted = !quoted
            else if (c == ch && !quoted) found = i
        }
        return found
    }

    private fun cleanName(raw: String): String? {
        var s = raw.replace(Regex("""\([^)]*\)"""), " ").trim()
        if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) s = s.substring(1, s.length - 1)
        s = s.replace("\\\"", "\"").replace("\\\\", "\\").replace(Regex("""\s+"""), " ").trim().trim('\'').trim()
        return s.ifEmpty { null }
    }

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
        var s = value.replace(Regex("""\([^)]*\)"""), "").trim().replace(Regex("""\s+"""), " ")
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
