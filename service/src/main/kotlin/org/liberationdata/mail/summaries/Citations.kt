package org.liberationdata.mail.summaries

import java.time.Instant
import java.time.ZoneId

/** Words of a message, exactly as it has them: what a [Sentence] of a summary rests on. [message] is [OwnMessage.key]. */
data class Cite(val message: String, val words: String)

/** One sentence of a summary, plain text, and the words it rests on (#736). */
data class Sentence(val text: String, val cites: List<Cite>)

/** Which sentence of a summary it is, as its model is asked for them. */
internal enum class Place { ABOUT, NOW, WAITING }

/**
 * What a summary's sentences rest on, looked up in [messages] by code alone (#736): a model is asked for the words, and
 * a sentence stays only if they are there ([found]) and it says no more than they do, as far as code can tell ([wrong]):
 * its numbers and its currency are in the mail, and what the mail only asks or proposes isn't told as settled. The last is
 * by the words people ask with, so only where the [language] is one whose are here ([Proposals.KNOWN]).
 */
internal class Citations(private val messages: List<OwnMessage>, private val zone: ZoneId, private val language: Language?) {
    /** A sentence of a message: where it is in its text, and its numbers. */
    class Said internal constructor(val from: Int, val to: Int, val text: String) {
        val proposed = Proposals.asks(text)
        val numbers = numbers(text)
    }

    /** A message's text, as it is searched: its [plain] words, and where each of their characters is in it. */
    private class Read(val message: OwnMessage) {
        val plain: String
        val at: IntArray
        init {
            val folded = fold(message.text)
            plain = folded.first
            at = folded.second
        }
        val said: List<Said> by lazy { sentences(message.text) }
    }

    /** Words found: what they are cited as, and the sentences they are in. */
    class Found internal constructor(val cite: Cite, internal val said: List<Said>)

    private val reads = messages.map(::Read)
    private val dates: Set<String> by lazy { messages.flatMapTo(HashSet()) { numbers(Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate().toString()) } }

    /** Where [words] are: in the message [key] first, else in any; a letter or a word copied wrong is the sentence most like it, whose own words are what is cited. Null: nowhere. */
    fun found(words: String, key: String?): Found? {
        // Cut to a length, they may end in half a character.
        val w = fold(words.trimEnd(Char::isHighSurrogate)).first
        if (w.length < SHORTEST) return null
        for (r in reads.sortedBy { it.message.key != key }) {
            val i = place(r.plain, w)
            if (i >= 0) return found(r, r.at[i], r.at[i + w.length - 1] + 1)
        }
        if (w.length < LIKE_LEAST) return null
        val runs = w.windowed(3).toSet()
        val (r, s, like) = reads.flatMap { r -> r.said.filter { it.text.length <= LIKE_MOST }.map { Triple(r, it, like(runs, fold(it.text).first) + if (r.message.key == key) 0.05 else 0.0) } }.maxByOrNull { it.third } ?: return null
        return if (like >= LIKE) found(r, s.from, s.to) else null
    }

    private fun found(r: Read, from: Int, to: Int) =
        Found(Cite(r.message.key, r.message.text.substring(from, to).trim()), r.said.filter { it.from < to && it.to > from })

    /** What is wrong with a sentence saying [text] at [place], resting on [rests], in words for the model to write it again by; null if nothing is. */
    fun wrong(text: String, place: Place, rests: List<Found>): String? {
        if (rests.isEmpty()) return "The words cited aren't in the emails."
        CURRENCY.findAll(text).map { it.value }.firstOrNull { c -> messages.none { c in it.text } }?.let { return "No email has \"$it\"." }
        val asked = language in Proposals.KNOWN
        for (n in NUMBER.findAll(text)) {
            val x = number(n)
            val where = reads.flatMap { r -> r.said.filter { x in it.numbers } }
            if (where.isEmpty()) {
                if (x !in dates) return "No email has \"$x\"."
                continue
            }
            // Told as proposed near the number itself: "is at 8:30, … the gate is still undecided" says nothing of 8:30.
            if (asked && where.all { it.proposed } && !Proposals.told(text.take(n.range.last + 1 + NEAR))) return when (place) {
                Place.ABOUT -> "The opening only says what it is about: leave \"${n.value.trim()}\" out, which was only asked for or proposed."
                else -> "\"${n.value.trim()}\" was only asked for or proposed (\"${where.first().shown()}\"), and nobody has said yes to it: say so."
            }
        }
        val said = rests.flatMap { it.said }
        if (asked && place != Place.ABOUT && said.all { it.proposed } && !Proposals.told(text)) return "The words cited only ask or propose (\"${said.first().shown()}\"): say it as asked or proposed, by whom."
        return null
    }

    /** As the model is told it: a text with no full stops is all one sentence. */
    private fun Said.shown() = Summariser.line(text, LIKE_MOST)

    companion object {
        /** Characters of [fold]ed words that say where they are at all. */
        private const val SHORTEST = 3
        /** For words not found as they stand: how long they have to be, and how much of them a sentence has to have. */
        private const val LIKE_LEAST = 12
        private const val LIKE = 0.75
        /** Characters of a sentence that can be the one meant: a text with no full stops has a little of everything in it. */
        private const val LIKE_MOST = 500
        /** Characters after a number within which it is told as proposed. */
        private const val NEAR = 60

        private val CURRENCY = Regex("[$€£¥₩₽₹]")
        // Possessive: thousands of parts ("1.1.1…") would else be as many calls deep.
        private val NUMBER = Regex("(\\d+(?:[.,:]\\d+)*+)(\\s*[pP]\\.?[mM]\\b)?")
        private val END = Regex("(?<=[!?]|[^\\d]\\.)\\s+(?=\\p{Lu}|\\d|')|(?<=\\d\\.)\\s+(?=\\p{Lu}[a-z']+ (?!\\d))|(?<=[。？！])|\\n+")

        /** [s] as words are compared: letters and digits, in lower case, with one space for whatever is between them; and where each is in [s]. The page looks for them the same way (citedWords.ts). */
        internal fun fold(s: String): Pair<String, IntArray> {
            val out = StringBuilder(s.length)
            val at = IntArray(s.length)
            for ((i, c) in s.withIndex()) {
                val kept = c.isLetterOrDigit() || c.isSurrogate() || Character.getType(c).let { it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() }
                if (!kept && (out.isEmpty() || out.last() == ' ')) continue
                at[out.length] = i
                out.append(if (kept) c.lowercaseChar() else ' ')
            }
            if (out.endsWith(' ')) out.setLength(out.length - 1)
            return out.toString() to at.copyOf(out.length)
        }

        /** Where [w] is in [text], both [fold]ed, as whole words where words have spaces between them; -1: nowhere. */
        private fun place(text: String, w: String): Int {
            var i = text.indexOf(w)
            while (i >= 0) {
                val end = i + w.length
                if ((i == 0 || !joined(text[i - 1], w.first())) && (end == text.length || !joined(w.last(), text[end]))) return i
                i = text.indexOf(w, i + 1)
            }
            return -1
        }

        /** Whether [a] and [b] side by side are one word: not from Thai's letters on, which have no spaces. */
        private fun joined(a: Char, b: Char) = a != ' ' && b != ' ' && a < '\u0E00' && b < '\u0E00'

        /** How much of [runs], of three characters each, is in [text]: 1 all of it. */
        private fun like(runs: Set<String>, text: String) = runs.count { it in text }.toDouble() / runs.size

        private fun sentences(text: String): List<Said> {
            val out = ArrayList<Said>()
            var from = 0
            for (m in END.findAll(text) + null) {
                val to = m?.range?.first ?: text.length
                val s = text.substring(from, to)
                if (s.isNotBlank()) out += Said(from, to, s.trim())
                from = m?.let { it.range.last + 1 } ?: to
            }
            return out
        }

        private fun numbers(s: String): Set<String> = NUMBER.findAll(s).mapTo(HashSet(), ::number)

        /** A number as it is compared, however the mail and the summary write it: "7", "07:00" and "7" are one, and "7 pm" is 19. */
        private fun number(m: MatchResult): String {
            val x = m.groupValues[1]
            val parts = x.split(':', '.')
            val hour = parts.first().toIntOrNull()
            val rest = parts.getOrNull(1)?.takeIf { it != "00" }
            return when {
                m.groupValues[2].isNotEmpty() && hour != null && hour < 12 -> "${hour + 12}${rest?.let { ":$it" }.orEmpty()}"
                ON_THE_HOUR.matches(x) -> "$hour"
                else -> x.trimStart('0').ifEmpty { "0" }
            }
        }
        private val ON_THE_HOUR = Regex("\\d{1,2}:00")
    }
}

/** How people ask and propose, and how a summary tells that something is only that, in the languages of [KNOWN]. */
internal object Proposals {
    val KNOWN: Set<Language?> = setOf(Language.ENGLISH, Language.GERMAN, Language.FRENCH)

    /** Whether [sentence], of an email, only asks or proposes. */
    fun asks(sentence: String): Boolean = ASKS.containsMatchIn(sentence)

    /** Whether [sentence], of a summary, says that something isn't settled. */
    fun told(sentence: String): Boolean = TOLD.containsMatchIn(sentence)

    private val ASKS = Regex(
        "(?U)[?？]|\\b(would|could|shall we|should we|let me know if|prefer\\w*|suggest\\w*|propos\\w*|ideal\\w*|if you can|maybe|perhaps|hope|" +
            "könnte\\w*|würde\\w*|vorschl\\w*|schlage|lieber|hoffe\\w*|wenn bis|pourr\\w*|préf\\w*|souhait\\w*)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val TOLD = Regex(
        "(?U)\\b(once|until|expect\\w*|depend\\w*|sobald|dès que|ask\\w*|suggest\\w*|propos\\w*|prefer\\w*|request\\w*|want\\w*|would|could|(?<!\\d )may(?! \\d)|might|hop\\w+|await\\w*|wait\\w*|" +
            "unconfirmed|unclear|unanswered|unknown|whether|pending|under review|if|unless|plan\\w*|possib\\w*|tentativ\\w*|" +
            "(not|cannot|\\w+n['’]t|yet to|to be)\\b.{0,30}\\b(confirm\\w*|agree\\w*|answer\\w*|sa(y|id)|repl\\w+|know\\w*|decid\\w*|set|settled)|" +
            "frag\\w*|gefragt|vorgeschl\\w*|schl[aä]g\\w*|vorschl\\w*|würde\\w*|könnte\\w*|wart\\w*|aussteh\\w*|offen\\w*|falls|wenn|sofern|ob|möchte\\w*|unklar|bevorzug\\w*|" +
            "demand\\w*|attend\\w*|si|voudr\\w*|pourr\\w*|souhait\\w*|préf\\w*)\\b",
        RegexOption.IGNORE_CASE,
    )
}
