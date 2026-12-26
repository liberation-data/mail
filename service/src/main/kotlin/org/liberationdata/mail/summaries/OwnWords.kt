package org.liberationdata.mail.summaries

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.liberationdata.mail.html.HtmlSafety
import org.liberationdata.mail.html.Snippets
import java.util.Locale

/** One message of a conversation, as its summary reads it: who sent it ("you" for the reader's own), when, and its own new text. */
data class OwnMessage(val key: String, val from: String, val at: Long, val text: String)

/**
 * What each message of a conversation says itself (#12): most of a long conversation is the same words quoted again.
 *
 *  - The quote of a reply is left out, as mail programs mark it (`>` lines, `blockquote`, Gmail's and Outlook's own), but
 *    only where the message it answers is in the conversation: else, and in a forward, the quote is all there is of it.
 *  - A paragraph an earlier message has said is left out, whoever quotes it and however: this needs no marks, and no words
 *    of any language ("On … wrote:"). Short ones stay, as "Thanks, Ada" is said anew each time, but not inside a quote.
 *  - The signature after a `-- ` line is left out, and so are words the HTML hides.
 */
class OwnWords {
    private val said = HashSet<String>()

    /** [text] (the text/plain part, or null) and [html], less what is quoted, when [answersHeld], and what was said before. Call oldest first. */
    fun of(text: String?, html: String?, answersHeld: Boolean): String {
        val paragraphs = when {
            !text.isNullOrBlank() && !Snippets.isHtml(text) -> plain(text, answersHeld)
            html != null -> html(html, answersHeld)
            !text.isNullOrBlank() -> html(text, answersHeld)
            else -> emptyList()
        }
        var quoting = false
        return paragraphs.filter { p ->
            if (p == QUOTE) quoting = true
            val new = said.add(key(p))
            p != QUOTE && (new || !quoting && key(p).length < SHORT)
        }.joinToString("\n").trim()
    }

    companion object {
        /** Letters and digits a paragraph needs for a second time to be a repeat. */
        const val SHORT = 40

        /** Where an Outlook quote begins, as a paragraph of its own: a character no text has. */
        private const val QUOTE = "\uFDD1"

        private val gap = Regex("[\\s\u00A0]+")
        private const val HIDDEN = "[hidden], [style~=(?i)display\\s*:\\s*none], [style~=(?i)visibility\\s*:\\s*hidden], [style~=(?i)mso-hide\\s*:\\s*all]"

        /** What a paragraph is known again by: its letters and digits, whatever its wrapping, case and quote marks. */
        private fun key(p: String): String = p.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)

        private fun plain(text: String, unquoted: Boolean): List<String> {
            var lines = unsigned(text.replace("\r\n", "\n").replace('\r', '\n').split('\n'), unquoted)
            fun quoted(line: String) = line.trimStart().startsWith(">")
            if (unquoted) {
                val kept = ArrayList<String>()
                for ((i, line) in lines.withIndex()) {
                    if (quoted(line)) {
                        // The line that says whose words they are ("Ada wrote:") goes with the quote it leads to, wrapped over two lines or not.
                        if (i == 0 || !quoted(lines[i - 1])) dropLead(kept)
                    } else kept += line
                }
                lines = kept
            } else lines = lines.map { it.trimStart().trimStart('>', ' ') }
            return lines.joinToString("\n") { it.trim() }.split(Regex("\n{2,}")).map { it.replace(gap, " ").trim() }.filter { it.isNotEmpty() }
        }

        /**
         * [lines] less the signatures, each from its `-- ` line to where the quoting changes or, with quotes kept, a forward
         * begins: a quote with its signature may be above what is new, and the reader's own above the quote.
         */
        private fun unsigned(lines: List<String>, unquoted: Boolean): List<String> {
            var signed: Int? = null
            return lines.filter { line ->
                val depth = line.takeWhile { it == '>' || it == ' ' }.count { it == '>' }
                val words = if (depth > 0) line.trimStart('>', ' ') else line
                if (signed != null && (signed != depth || !unquoted && words.startsWith("-----"))) signed = null
                if (signed == null && (words == "-- " || words == "--")) signed = depth
                signed == null
            }
        }

        /** Takes a paragraph of one or two lines that ends with a colon off the end of [lines]; of two, only the second where the first ends a sentence of its own. */
        private fun dropLead(lines: MutableList<String>) {
            var end = lines.size
            while (end > 0 && lines[end - 1].isBlank()) end--
            var start = end
            while (start > 0 && end - start <= 2 && lines[start - 1].isNotBlank()) start--
            if (end - start == 2 && lines[start].trimEnd().last() in ".!?") start++
            if (end > start && end - start <= 2 && lines[end - 1].trimEnd().endsWith(":")) while (lines.size > start) lines.removeLast()
        }

        private fun html(html: String, unquoted: Boolean): List<String> {
            val doc = Jsoup.parse(html)
            doc.select(HIDDEN).remove()
            if (unquoted) {
                // Outlook marks only its quote's header, and people answer inside what follows ("see below, in red"): from there on,
                // whatever was said before goes, however short, and the rest stays. It renames the marks of older quotes (`x_`).
                doc.select("[id$=divRplyFwdMsg]").forEach { it.replaceWith(Element("div").text(QUOTE)) }
                // Gmail's div holds the answers written between the quoted parts too, so only the quoted parts of it go.
                doc.select(".gmail_attr, blockquote.gmail_quote, .gmail_quote blockquote, .moz-cite-prefix, blockquote[type=cite]").remove()
            }
            doc.select(".gmail_signature, .moz-signature").remove()
            return HtmlSafety.text(doc.outerHtml()).lines().map { it.replace(gap, " ").trim() }.filter { it.isNotEmpty() }
        }

        /** The words in [text]; of a script that puts no space between them, two characters count for one. */
        fun count(text: String): Int {
            val unspaced = text.codePoints().filter(::isUnspaced).count().toInt()
            val rest = if (unspaced == 0) text else buildString { text.codePoints().forEach { if (isUnspaced(it)) append(' ') else appendCodePoint(it) } }
            return (unspaced + 1) / 2 + rest.split(gap).count { w -> w.any(Char::isLetterOrDigit) }
        }

        private fun isUnspaced(c: Int): Boolean = Character.isIdeographic(c) || when (Character.UnicodeScript.of(c)) {
            Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.THAI, Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR -> true
            else -> false
        }
    }
}
