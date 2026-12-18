package org.liberationdata.mail.html

import org.jsoup.Jsoup
import org.jsoup.parser.Tag

/**
 * The line the list shows under a message's subject: the start of its text as the reader shows it, on one line, at
 * most [LENGTH] characters. Every snippet is made here, whatever it is made from:
 *
 *  - a body ([ofBody]): its text/plain part, quoted lines (`>`) left out; or, when there is none or the "plain" part
 *    is really HTML, the HTML's visible words;
 *  - a provider's own snippet ([ofProvider]): Gmail's comes HTML-escaped (`&#39;`), and holds markup when the
 *    message's text was HTML, cut off wherever its 200 characters end, often in the middle of a tag.
 *
 * HTML's words are read with jsoup, as the reader's are: scripts, styles and the head go, and so does anything hidden
 * from the reader (`display:none`, `visibility:hidden`, `mso-hide:all`, `hidden`), such as a preheader; entities are
 * decoded, and the invisible characters mail pads with are dropped.
 */
object Snippets {

    const val LENGTH = 200

    /** A tag's start: `<name` followed by a space, `/`, `>` or the end (a cut-off tag). `<a@b.c>` and `a < b` aren't. */
    private val tagStart = Regex("""<(/?)([a-zA-Z][a-zA-Z0-9]*)(?=[\s/>]|$)""")
    private val markupOther = Regex("""<!(--|doctype\b)""", RegexOption.IGNORE_CASE)
    private val hidden = Regex("""display\s*:\s*none|visibility\s*:\s*hidden|mso-hide\s*:\s*all""", RegexOption.IGNORE_CASE)
    /** Zero-width and soft characters mail pads preheaders with, so they show as nothing. */
    private val invisible = Regex("[\u00AD\u034F\u200B-\u200D\u2060\uFEFF]")
    private val space = Regex("[\\s\u00A0\u2007\u202F]+")

    /** Whether [s] holds HTML markup: an HTML element's tag (whole or cut off), a comment or a doctype. */
    fun hasMarkup(s: String): Boolean =
        markupOther.containsMatchIn(s) || tagStart.findAll(s).any { Tag.isKnownTag(it.groupValues[2].lowercase()) }

    /** A body's snippet: from [text] (a text/plain part) unless it is missing or HTML, else from [html]. */
    fun ofBody(text: String?, html: String?): String? = when {
        text != null && !hasMarkup(text) -> ofPlain(text)
        html != null -> ofHtml(html)
        text != null -> ofHtml(text)
        else -> null
    }

    /** A provider's snippet ([escaped]: HTML-escaped, as Gmail's are), as text; null when nothing visible is left. */
    fun ofProvider(snippet: String, escaped: Boolean = true): String? {
        val s = if (escaped) unescape(snippet) else snippet
        return if (hasMarkup(s)) ofHtml(s) else line(s)
    }

    /** Plain text's start, quoted lines (`>`) left out. */
    fun ofPlain(text: String): String? = line(text.lineSequence().filterNot { it.trimStart().startsWith(">") }.joinToString(" "))

    /** HTML's visible words. */
    fun ofHtml(html: String): String? {
        val doc = Jsoup.parse(html)
        doc.select("script, style, head, title, template, noscript").remove()
        doc.select("[hidden]").remove()
        doc.select("[style]").filter { hidden.containsMatchIn(it.attr("style")) }.forEach { it.remove() }
        return line(doc.body().text())
    }

    private fun line(s: String): String? {
        val one = s.replace(invisible, "").replace(space, " ").trim()
        var cut = one.take(LENGTH)
        // Not half a surrogate pair at the end.
        if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut = cut.dropLast(1)
        return cut.trimEnd().ifEmpty { null }
    }

    private val entity = Regex("&(#\\d+|#x[0-9a-fA-F]+|amp|lt|gt|quot|apos|nbsp);")

    /** HTML-escaped text (Gmail's snippets: `&#39;`, `&amp;`) as text. */
    fun unescape(s: String): String = entity.replace(s) { m ->
        when (val e = m.groupValues[1]) {
            "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; "nbsp" -> " "
            else -> {
                val code = if (e.startsWith("#x")) e.substring(2).toIntOrNull(16) else e.substring(1).toIntOrNull()
                code?.takeIf { Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) } ?: m.value
            }
        }
    }
}
