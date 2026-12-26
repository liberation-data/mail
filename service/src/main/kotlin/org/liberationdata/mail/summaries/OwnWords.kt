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
 *    of any language ("On … wrote:"). Short ones stay, as "Thanks, Ada" is said anew each time.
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
        return paragraphs.filter { p -> key(p).let { it.length < SHORT || said.add(it) } }.joinToString("\n").trim()
    }

    companion object {
        /** Letters and digits a paragraph needs for a second time to be a repeat. */
        const val SHORT = 40

        private val gap = Regex("[\\s\u00A0]+")
        private const val HIDDEN = "[hidden], [style~=(?i)display\\s*:\\s*none], [style~=(?i)visibility\\s*:\\s*hidden], [style~=(?i)mso-hide\\s*:\\s*all]"

        /** What a paragraph is known again by: its letters and digits, whatever its wrapping, case and quote marks. */
        private fun key(p: String): String = p.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)

        private fun plain(text: String, unquoted: Boolean): List<String> {
            var lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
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
            val end = lines.indexOfFirst { it == "-- " || it == "--" }
            if (end >= 0) lines = lines.take(end)
            return lines.joinToString("\n") { it.trim() }.split(Regex("\n{2,}")).map { it.replace(gap, " ").trim() }.filter { it.isNotEmpty() }
        }

        /** Takes a paragraph of one or two lines that ends with a colon off the end of [lines]. */
        private fun dropLead(lines: MutableList<String>) {
            var end = lines.size
            while (end > 0 && lines[end - 1].isBlank()) end--
            var start = end
            while (start > 0 && lines[start - 1].isNotBlank()) start--
            if (end > start && end - start <= 2 && lines[end - 1].trimEnd().endsWith(":")) while (lines.size > start) lines.removeLast()
        }

        private fun html(html: String, unquoted: Boolean): List<String> {
            val doc = Jsoup.parse(html)
            doc.select(HIDDEN).remove()
            if (unquoted) {
                // Outlook's: its header block, then everything after it.
                doc.selectFirst("#divRplyFwdMsg")?.let { header -> (header.nextElementSiblings() + header).forEach(Element::remove) }
                doc.select(".gmail_quote, .moz-cite-prefix, blockquote[type=cite]").remove()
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
