package org.liberationdata.mail.summaries

/**
 * Whether a sentence of a summary names the reader as someone else (#783): one of their [names] as a whole word, written
 * as a name is ([Names.pattern]). Not after a possessive ("your Papa", "deine Mama"): that
 * is someone of theirs, not them. Names the conversation also means someone else by are not among [names] ([Reader.namesIn]).
 * A name alone that is a month ("May", "Juni", "Avril") isn't looked for: a summary's dates have them.
 */
class ThirdPerson(names: List<String>) {
    private val patterns = names.filter { it.lowercase() !in MONTHS }.sortedByDescending { it.length }.map { it to Names.pattern(it) }

    /** The first of the names [sentence] calls the reader by as someone else, or null. */
    fun named(sentence: String): String? = patterns.firstOrNull { (_, p) -> p.findAll(sentence).any { !owned(sentence, it.range.first) } }?.first

    /**
     * [sentence] with "you" for the name it begins with, only where the whole sentence is one simple shape that can't go
     * wrong: English (or a language not known), the name first, then one verb of a short list ([YOU_SAY]: "is", "has",
     * "was" and a few that only drop their "s"), then plain words to one full stop, with no comma or the like, no "and",
     * "but", "while" or other word that joins a second clause, and no "he", "her" or the like. Null for anything else:
     * code doesn't rewrite English grammar beyond that.
     */
    fun asYou(sentence: String, language: Language?): String? {
        if (language != null && language != Language.ENGLISH) return null
        val name = patterns.firstNotNullOfOrNull { (_, p) -> p.find(sentence)?.takeIf { it.range.first == 0 } } ?: return null
        val shape = SIMPLE.matchEntire(sentence.substring(name.range.last + 1)) ?: return null
        val yours = YOU_SAY[shape.groupValues[1]] ?: return null
        val rest = shape.groupValues[2]
        if (rest.split(' ').any { it.lowercase() in JOINING } || THIRD.containsMatchIn(rest)) return null
        val out = "You $yours$rest."
        return out.takeIf { named(out) == null }
    }

    private fun owned(sentence: String, at: Int) = POSSESSIVE.containsMatchIn(sentence.substring(0, at))

    companion object {
        /** [text] in sentences: not after "Mr." and the like, nor before a word in lower case ("a.m. on Monday"). */
        fun sentences(text: String): List<String> =
            text.split(Regex("(?<!\\b(?:Mr|Mrs|Ms|Dr|St|Nr|vs|bzw|ca|z\\.B|e\\.g|i\\.e)\\.)(?<=[.!?…。！？])\\s+(?![\\s\\p{Ll}])")).map { it.trim() }.filter { it.isNotEmpty() }

        /** The verbs [asYou] says with "you", each as it is said of one person, and as it is said with "you". */
        private val YOU_SAY = mapOf("is" to "are", "has" to "have", "was" to "were") +
            listOf("pays", "needs", "arranges", "calls", "brings").associateWith { it.dropLast(1) }
        /** After the name: one space, a word, then words with one space between, and one full stop at the end. */
        private val SIMPLE = Regex(" (\\p{Ll}+)((?: [\\p{L}\\p{N}'’-]+)+)\\.")
        /** Words that join a second clause, or a second subject or verb, in lower case. */
        private val JOINING = setOf("and", "but", "or", "nor", "so", "yet", "then", "while", "when", "whereas", "because",
            "although", "though", "if", "unless", "until", "since", "as", "that", "which", "who", "whom", "whose", "where",
            "after", "before", "once", "whether", "also", "plus", "&")
        /** Months that are names too, English, German and French. */
        private val MONTHS = setOf("april", "may", "june", "july", "august", "mai", "juni", "juli", "avril", "juin", "juillet")
        /** A word that may be the reader as someone else, which "you" before it would not agree with. */
        private val THIRD = Regex("(?i)\\b(?:he|she|him|his|her|hers|himself|herself|they|them|their|theirs|themselves|themself)\\b")
        /** A possessive just before the name: someone of the reader's or another's ("your Papa"). */
        private val POSSESSIVE = Regex("(?i)(?:^|[^\\p{L}])(?:your|my|his|her|their|our|dein\\w*|mein\\w*|sein\\w*|ihr\\w*|unser\\w*|eure?\\w*|ton|ta|tes|mon|ma|mes|son|sa|ses|votre|vos|notre|nos)\\s+$")
    }
}
