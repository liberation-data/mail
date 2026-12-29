package org.liberationdata.mail.contacts

import com.fasterxml.jackson.annotation.JsonInclude
import org.liberationdata.mail.gmail.Addresses
import org.liberationdata.mail.store.Thumbnailer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

/**
 * What Mail takes from a card: what the person called them there, other words they are found by (nickname, organisation),
 * and their addresses; [photo], their photo as kept ([KeptPhotos], by its hash), and [photoFrom], where it was fetched
 * from, where it was (Google's), so the same isn't fetched again.
 */
data class Card(
    val name: String? = null,
    val aliases: List<String> = emptyList(),
    val emails: List<String> = emptyList(),
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val photo: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val photoFrom: String? = null,
) {
    /** Who it is, to be suggested: someone in an address book. */
    internal fun contact() = Contact(listOfNotNull(name), emails, aliases = aliases, saved = true, photo = photo)
}

/**
 * Reads a vCard: 3.0 (RFC 2426) and 4.0 (RFC 6350), and 2.1's quoted-printable, which old address books still hold. Only
 * the names, nicknames, organisation and email addresses are read, and the photo ([withPhoto]: given apart, to be made
 * safe before anything of it is kept); anything else is passed over without being put together. It never throws: a
 * card it can't make sense of, or a group's, gives null.
 */
object VCards {
    private val READ = setOf("FN", "N", "NICKNAME", "ORG", "EMAIL", "KIND", "X-ADDRESSBOOKSERVER-KIND", "X-EVOLUTION-LIST", "PHOTO")
    /** More than any value read here needs; a longer one is cut. */
    private const val LONGEST = 4_000
    /** A photo's line: [Thumbnailer.PHOTO_BYTES] in base64, and room for how it is said. A longer one is no photo. */
    private const val LONGEST_PHOTO = Thumbnailer.PHOTO_BYTES / 3 * 4 + 1_000
    private const val MOST_EMAILS = 50
    /** Lines read of one card: each is held until its end. */
    private const val MOST_LINES = 1_000
    private const val MOST_ALIASES = 5
    private const val NAME_LENGTH = 200

    private class Property(val name: String, val params: List<Pair<String, String>>, val value: String) {
        val card get() = value.trim().equals("VCARD", ignoreCase = true)
        fun param(name: String) = params.firstOrNull { it.first == name }?.second
    }

    fun parse(text: String): Card? = withPhoto(text)?.first

    /** The card, and its photo as the card gives it, where it has one. */
    fun withPhoto(text: String): Pair<Card, CardPhoto?>? = try {
        read(text)
    } catch (_: RuntimeException) {
        null
    }

    private fun read(text: String): Pair<Card, CardPhoto?>? {
        val properties = ArrayList<Property>()
        var depth = 0
        var ended = false
        for (line in lines(text)) {
            val p = property(line) ?: continue
            // A card may hold another (2.1's AGENT): only the outer one's own lines count, and only the first card's.
            if (p.name == "BEGIN" && p.card) depth++
            else if (p.name == "END" && p.card) {
                if (--depth <= 0) {
                    ended = depth == 0
                    break
                }
            } else if (depth == 1 && p.name in READ && properties.size < MOST_LINES) properties += p
        }
        // Cut off on the way, or no card at all.
        if (!ended) return null
        fun all(name: String) = properties.filter { it.name == name }
        // A group, or a distribution list: not a person, and its members are cards of their own.
        if ((all("KIND") + all("X-ADDRESSBOOKSERVER-KIND")).any { it.value.trim().equals("group", ignoreCase = true) }) return null
        // Evolution's own way of saying so in a 3.0 card, which gives its members' addresses as if they were the list's.
        if (all("X-EVOLUTION-LIST").any { it.value.trim().equals("true", ignoreCase = true) }) return null
        return card(
            names = all("FN").map { unescape(it.value) } + listOfNotNull(all("N").firstOrNull()?.let { structured(it.value) }),
            nicknames = all("NICKNAME").flatMap { parts(it.value, ',') },
            organisations = all("ORG").map { parts(it.value, ';').firstOrNull().orEmpty() },
            emails = all("EMAIL").map { unescape(it.value) },
        ) to all("PHOTO").firstNotNullOfOrNull(::photo)
    }

    /**
     * A PHOTO line's photo: 4.0's `data:` URL, 3.0's and 2.1's base64 (`ENCODING=b`, `ENCODING=BASE64`), or where it is
     * (a URI: 4.0's own way, 3.0's `VALUE=uri`, 2.1's `VALUE=URL`). Null: none of those, or one too large.
     */
    private fun photo(p: Property): CardPhoto? {
        val value = p.value.trim()
        // One cut at [LONGEST_PHOTO] is too large, not a photo with its end missing.
        if (value.isEmpty() || value.length > Thumbnailer.PHOTO_BYTES / 3 * 4 + 200) return null
        val bytes = when {
            value.startsWith("data:", ignoreCase = true) -> {
                val comma = value.indexOf(',')
                if (comma < 0 || !value.substring(0, comma).endsWith(";base64", ignoreCase = true)) return null
                base64(value.substring(comma + 1))
            }
            p.param("ENCODING")?.lowercase() in setOf<String?>("b", "base64") -> base64(value)
            p.param("VALUE")?.lowercase() in setOf<String?>("uri", "url") || URI_START.containsMatchIn(value) -> return CardPhoto.At(value)
            else -> null
        }
        return bytes?.takeIf { it.isNotEmpty() && it.size <= Thumbnailer.PHOTO_BYTES }?.let(CardPhoto::Inline)
    }

    private val URI_START = Regex("""^(https?|file):""", RegexOption.IGNORE_CASE)

    private fun base64(text: String): ByteArray? = runCatching { java.util.Base64.getMimeDecoder().decode(text) }.getOrNull()

    /** A card from what an address book holds of someone, vCard or not: the best name first in each, and only what Mail can show and send to. */
    internal fun card(names: List<String>, nicknames: List<String> = emptyList(), organisations: List<String>, emails: List<String>): Card {
        val called = (names.mapNotNull(::plain) + nicknames.mapNotNull(::plain) + organisations.mapNotNull(::plain)).distinct()
        return Card(called.firstOrNull(), called.drop(1).take(MOST_ALIASES), emails.mapNotNull(::address).distinct().take(MOST_EMAILS))
    }

    /** N's parts in the order a name is said: family;given;middle;before;after. */
    private fun structured(value: String): String {
        val (family, given, middle) = parts(value, ';', unescape = false).map { parts(it, ',').joinToString(" ") }.let { p -> List(3) { p.getOrElse(it) { "" } } }
        return listOf(given, middle, family).joinToString(" ")
    }

    private fun address(value: String): String? {
        val email = value.trim().let { if (it.startsWith("mailto:", ignoreCase = true)) it.drop(7) else it }.lowercase()
        return email.takeIf { it.length <= 254 && usable(it) }
    }

    /** On one line, with nothing in it that controls and no half of a character (the JSON it is kept in can't hold one), not too long; null: nothing left. */
    private fun plain(s: String): String? {
        val one = s.replace(Regex("""[\p{Cc}\p{Cs}\p{Zl}\p{Zp}\s]+"""), " ").trim()
        val cut = if (one.length <= NAME_LENGTH) one else one.take(NAME_LENGTH).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
        return cut.takeIf { it.any(Char::isLetterOrDigit) || it.any(Char::isSurrogate) }
    }

    /** The lines, folded ones joined (a break followed by a space or tab is no break), each cut at [LONGEST]. */
    private fun lines(text: String): Sequence<String> = sequence {
        val line = StringBuilder()
        var i = 0
        var soft = false
        while (i <= text.length) {
            var end = i
            while (end < text.length && text[end] != '\n' && text[end] != '\r') end++
            val folded = line.isNotEmpty() && i < end && (text[i] == ' ' || text[i] == '\t')
            if (soft || folded) {
                // 2.1 breaks a quoted-printable value after "=", with no space to start the next line.
                if (soft) line.setLength(line.length - 1)
                append(line, text, if (folded && !soft) i + 1 else i, end)
            } else {
                if (line.isNotEmpty()) yield(line.toString())
                line.setLength(0)
                append(line, text, i, end)
            }
            soft = line.endsWith("=") && quotedPrintable(line)
            i = if (end < text.length - 1 && text[end] == '\r' && text[end + 1] == '\n') end + 2 else end + 1
        }
        if (line.isNotEmpty()) yield(line.toString())
    }

    private fun append(line: StringBuilder, text: String, from: Int, to: Int) {
        val most = if (photoLine(if (line.isEmpty()) text.subSequence(from, minOf(to, from + 100)) else line)) LONGEST_PHOTO else LONGEST
        line.append(text, from, minOf(to, from + maxOf(0, most - line.length)))
    }

    /** A PHOTO line, which may be far longer than any other (`item1.PHOTO;ENCODING=b:` and the like). */
    private fun photoLine(start: CharSequence): Boolean {
        val name = start.subSequence(0, start.indexOfFirst { it == ';' || it == ':' }.takeIf { it >= 0 } ?: start.length)
        return name.toString().substringAfterLast('.').trim().equals("PHOTO", ignoreCase = true)
    }

    private fun quotedPrintable(line: CharSequence) = line.substring(0, maxOf(0, line.indexOf(':'))).contains("QUOTED-PRINTABLE", ignoreCase = true)

    /** `item1.EMAIL;TYPE="home,x";PREF:ada@example.org`, taken apart: the group (item1) dropped. Null: not a line of a card. */
    private fun property(line: String): Property? {
        var quoted = false
        var colon = -1
        val cuts = ArrayList<Int>()
        for (i in line.indices) {
            when (line[i]) {
                '"' -> quoted = !quoted
                ';' -> if (!quoted) cuts += i
                ':' -> if (!quoted) colon = i
            }
            if (colon >= 0) break
        }
        if (colon < 0) return null
        val pieces = (listOf(-1) + cuts + colon).zipWithNext { a, b -> line.substring(a + 1, b) }
        val name = pieces[0].substringAfterLast('.').trim().uppercase()
        if (name.isEmpty()) return null
        val params = pieces.drop(1).map { p ->
            val eq = p.indexOf('=')
            // 2.1 gives a parameter's value alone: ENCODING=QUOTED-PRINTABLE may be just QUOTED-PRINTABLE.
            if (eq < 0) (if (p.trim().equals("QUOTED-PRINTABLE", ignoreCase = true)) "ENCODING" else "TYPE") to p.trim()
            else p.substring(0, eq).trim().uppercase() to p.substring(eq + 1).trim().trim('"')
        }
        val p = Property(name, params, line.substring(colon + 1))
        return if (p.param("ENCODING").equals("QUOTED-PRINTABLE", ignoreCase = true)) Property(name, params, decoded(p.value, p.param("CHARSET"))) else p
    }

    private fun decoded(value: String, charset: String?): String {
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            val code = if (c == '=' && i + 2 < value.length) value.substring(i + 1, i + 3).takeIf { h -> h.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' } }?.toInt(16) else null
            if (code != null) {
                bytes.write(code)
                i += 3
            } else {
                val whole = if (c.isHighSurrogate() && i + 1 < value.length) 2 else 1
                bytes.write(value.substring(i, i + whole).toByteArray(Charsets.UTF_8))
                i += whole
            }
        }
        val named = charset?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
        return try {
            named.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (_: CharacterCodingException) {
            // Not what it says it is: every byte is something in Latin-1.
            bytes.toString(Charsets.ISO_8859_1)
        }
    }

    /** [value] cut at each [by] with no backslash before it. */
    private fun parts(value: String, by: Char, unescape: Boolean = true): List<String> {
        val found = ArrayList<String>()
        val part = StringBuilder()
        var i = 0
        while (i < value.length) {
            if (value[i] == '\\' && i + 1 < value.length) {
                part.append(value[i]).append(value[i + 1])
                i += 2
                continue
            }
            if (value[i] == by) {
                found += part.toString()
                part.setLength(0)
            } else part.append(value[i])
            i++
        }
        found += part.toString()
        return if (unescape) found.map(::unescape) else found
    }

    private fun unescape(value: String): String {
        if ('\\' !in value) return value
        return buildString {
            var i = 0
            while (i < value.length) {
                if (value[i] == '\\' && i + 1 < value.length) {
                    append(if (value[i + 1] == 'n' || value[i + 1] == 'N') ' ' else value[i + 1])
                    i += 2
                } else append(value[i++])
            }
        }
    }
}

private val HIDDEN = Regex("""[\p{Cf}\p{Cc}]""")

/** An address Mail would send to, with nothing in it that doesn't show. */
internal fun usable(email: String) = Addresses.valid(email) && !HIDDEN.containsMatchIn(email)
