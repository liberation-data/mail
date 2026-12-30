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
 *  - Outlook often marks its quote by nothing but the header above it (From, Sent with a time, To, Subject), in plain text always. From
 *    such a header on, whatever was said before goes, however short, and what is new stays: people answer inside it (#745).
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
            // Inside a quote, the line that leads to an older one ("On … Ada wrote:") says nothing either.
            p != QUOTE && (new || !quoting && key(p).length < SHORT) && !(quoting && leads.matches(p))
        }.joinToString("\n").trim()
    }

    companion object {
        /** Letters and digits a paragraph needs for a second time to be a repeat. */
        const val SHORT = 40

        /** Where an Outlook quote begins, as a paragraph of its own: a character no text has. */
        private const val QUOTE = "\uFDD1"

        /** A time of day, and no part of a date ("14.12.2026", "14.12."). */
        private const val CLOCK = "(?<![\\d./])\\d{1,2}[:.h]\\d\\d(?![\\d./])"
        /**
         * A line that says whose words follow: a date with its year, a time or an address, and a colon at its end. Not one
         * with less, nor with a sentence before it: that may be someone's answer.
         */
        private val leads = Regex("(?=.{0,300}(?:\\b\\d{4}\\b|\\d[./-]\\d{1,2}[./-]\\d\\d))(?=.{0,300}(?:$CLOCK|@))(?!.{0,300}(?:\\p{L}{4}\\.|[!?]) ).{1,300}:")

        // The header Outlook puts above what it quotes, in the languages of its larger versions: a From, then a date with its time and a subject close by.
        private fun label(words: String, then: String = "") = Regex("(?iu)(?:^\\*{0,2}|[\\s*])(?:$words)\\*{0,2}\\s?:$then")
        private val from = Regex("(?iu)^\\W*(?:from|von|de|da|van|från|fra|od)\\*{0,2}\\s?:\\*?\\s*\\S.*")
        private const val DATED = "sent|date|gesendet|datum|envoyé|enviado(?: el)?|enviada(?: em)?|fecha|inviato|data|verzonden|skickat|sendt|dato|wysłano"
        private val dated = label(DATED)
        /** Mail always says the time it was sent; a form or a memo ("Date: 4 May") seldom does. */
        private val sent = label(DATED, ".{0,80}?$CLOCK")
        private val subject = label("subject|betreff|objet|asunto|oggetto|onderwerp|assunto|ämne|emne|temat")
        private val to = label("to|an|à|para|a|aan|till|til|do")
        private val others = label("cc|kopia|kopi|reply-to|importance")
        /** What may stand right above it: a rule, or "-----Original Message-----". */
        private val rule = Regex("[-_*\\s]{5,}|-{3,}[^-]{1,40}-{3,}")
        /** Lines a header goes on for with no label in them, as a wrapped list of recipients does. */
        private const val HEADER = 8
        /** The longest subject: with more on its line, that has the message in it too. */
        private const val SUBJECT = 300

        /** [lines], trimmed and with plain spaces, with each such header (one line, or some) put as [QUOTE], a paragraph of its own. */
        private fun unmarked(lines: List<String>): List<String> {
            val out = ArrayList<String>()
            var i = 0
            while (i < lines.size) {
                val end = if (from.matches(lines[i])) headerEnd(lines, i) else null
                if (end == null) { out += lines[i++]; continue }
                while (out.isNotEmpty() && out.last().isBlank()) out.removeLast()
                if (out.isNotEmpty() && rule.matches(out.last())) out.removeLast()
                out += listOf("", QUOTE, "")
                i = end + 1
            }
            return out
        }

        /**
         * The last line of the header that starts at [start], or null when it isn't one: it has a date with a time, and a subject.
         * A blank line may be between two of its labels, as in some HTML. Once it has both, only a label it still lacks goes on
         * with it, as what is said may start right below ("Do: bring chairs").
         */
        private fun headerEnd(lines: List<String>, start: Int): Int? {
            var end = start
            var date = false
            var about = false
            var named = false
            var i = start
            while (i < lines.size && i <= end + HEADER) {
                val line = lines[i]
                val next = lines.getOrElse(i + 1) { "" }
                if (date && about) {
                    if (!(!named && to.matchesAt(line, 0)) && !others.matchesAt(line, 0)) break
                } else if (line.isEmpty()) {
                    if (listOf(dated, subject, to, others).none { it.matchesAt(next, 0) }) break
                } else if (i > start && from.matches(line)) break
                // Its time may be wrapped onto the next line.
                if (sent.containsMatchIn(if (next.firstOrNull()?.isDigit() == true) "$line $next" else line)) date = true
                val s = subject.find(line)
                if (s != null) {
                    if (line.length - s.range.last > SUBJECT) return null
                    about = true
                }
                val t = to.containsMatchIn(line)
                named = named || t
                if (s != null || t || dated.containsMatchIn(line) || others.containsMatchIn(line)) end = i
                i++
            }
            return end.takeIf { date && about }
        }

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
                lines = unmarked(kept.map { it.replace(gap, " ").trim() })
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
            val lines = HtmlSafety.text(doc.outerHtml()).lines().map { it.replace(gap, " ").trim() }
            return (if (unquoted) unmarked(lines) else lines).filter { it.isNotEmpty() }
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
