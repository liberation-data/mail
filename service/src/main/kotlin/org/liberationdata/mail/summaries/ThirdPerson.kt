package org.liberationdata.mail.summaries

/**
 * Whether a sentence of a summary names the reader as someone else (#783): one of their [names] as a whole word, written
 * as a name is (its first letter a capital where the name's is). Not after a possessive ("your Papa", "deine Mama"): that
 * is someone of theirs, not them. Names the conversation also means someone else by are not among [names] ([Reader.namesIn]).
 * A name alone that is a month ("May", "Juni", "Avril") isn't looked for: a summary's dates have them.
 */
class ThirdPerson(names: List<String>) {
    private val patterns = names.filter { it.lowercase() !in MONTHS }.sortedByDescending { it.length }.map { it to pattern(it) }

    /** The first of the names [sentence] calls the reader by as someone else, or null. */
    fun named(sentence: String): String? = patterns.firstOrNull { (_, p) -> p.findAll(sentence).any { !owned(sentence, it.range.first) } }?.first

    /**
     * [sentence] with "you" for the name it begins with, where that is safe: written in English, the name its subject, the
     * verb after it one whose form for "you" is known, and no "he", "her", "himself" or the like in it, which may be the
     * reader as well. Null where it isn't.
     */
    fun asYou(sentence: String, language: Language?): String? {
        if (language != null && language != Language.ENGLISH) return null
        val p = patterns.firstOrNull { (_, p) -> p.find(sentence)?.range?.first == 0 }?.second ?: return null
        val rest = sentence.substring(p.find(sentence)!!.range.last + 1)
        val verb = Regex("^\\s+([\\p{L}'’]+)").find(rest) ?: return null
        val said = verb.groupValues[1]
        val yours = youSay(said) ?: return null
        val out = "You " + yours + rest.substring(verb.range.last + 1)
        if (THIRD.containsMatchIn(out) || named(out) != null) return null
        return out
    }

    private fun owned(sentence: String, at: Int) = POSSESSIVE.containsMatchIn(sentence.substring(0, at))

    companion object {
        /** [text] in sentences: not after "Mr." and the like, nor before a word in lower case ("a.m. on Monday"). */
        fun sentences(text: String): List<String> =
            text.split(Regex("(?<!\\b(?:Mr|Mrs|Ms|Dr|St|Nr|vs|bzw|ca|z\\.B|e\\.g|i\\.e)\\.)(?<=[.!?…。！？])\\s+(?![\\s\\p{Ll}])")).map { it.trim() }.filter { it.isNotEmpty() }

        /**
         * A name as a whole word, its first letter a capital as the name has it, "Mr" with a full stop or none, either
         * apostrophe for one ("O'Brien", "O’Brien"); not one half of a double name ("Anne" in "Anne-Marie").
         */
        private fun pattern(name: String): Regex {
            val words = name.split(' ').map { w ->
                val title = w in TITLES
                val first = w.first()
                val head = if (first.isUpperCase()) Regex.escape(first.toString()) else "[${Regex.escape(first.toString())}${Regex.escape(first.uppercase())}]"
                head + w.substring(1).split('\'', '’').joinToString("['’]", transform = Regex::escape) + if (title) "\\.?" else ""
            }
            return Regex("(?<![\\p{L}\\p{N}])(?<!\\p{L}-)" + words.joinToString("\\s+") + "(?![\\p{L}\\p{N}]|-\\p{L})")
        }

        /** What "you" says for [verb] said of one person, where that is known. */
        private fun youSay(verb: String): String? = when {
            verb in NOT_VERBS || verb.endsWith("ly") -> null
            verb in SAME -> verb
            verb in IRREGULAR -> IRREGULAR.getValue(verb)
            verb.length > 4 && verb.endsWith("ed") -> verb
            verb.length > 4 && verb.endsWith("ies") -> verb.dropLast(3) + "y"
            Regex(".*(?:ss|sh|ch|x|z|o)es").matches(verb) -> verb.dropLast(2)
            verb.length > 3 && verb.endsWith("s") && !verb.endsWith("ss") && !verb.endsWith("us") -> verb.dropLast(1)
            else -> null
        }

        /** Words after a name that end as a verb may and aren't one. */
        private val NOT_VERBS = setOf("always", "also", "perhaps", "sometimes", "nevertheless", "thus", "towards", "plus")
        private val TITLES = setOf("Mr", "Ms", "Mrs", "Dr")
        /** Months that are names too, English, German and French. */
        private val MONTHS = setOf("april", "may", "june", "july", "august", "mai", "juni", "juli", "avril", "juin", "juillet")
        private val SAME = setOf("will", "would", "can", "could", "should", "must", "might", "may", "shall", "had", "did",
            "sent", "paid", "told", "said", "made", "got", "gave", "took", "met", "left", "found", "kept", "put", "bought",
            "brought", "wrote", "spoke", "came", "went", "set", "let", "rang", "forgot", "chose", "sold", "felt", "heard", "thought")
        private val IRREGULAR = mapOf("is" to "are", "was" to "were", "has" to "have", "does" to "do", "isn't" to "aren't", "wasn't" to "weren't", "hasn't" to "haven't", "doesn't" to "don't")
        /** A word for the reader as someone else, which "you" before it would not agree with. */
        private val THIRD = Regex("(?i)\\b(?:he|she|him|his|her|hers|himself|herself)\\b")
        /** A possessive just before the name: someone of the reader's or another's ("your Papa"). */
        private val POSSESSIVE = Regex("(?i)(?:^|[^\\p{L}])(?:your|my|his|her|their|our|dein\\w*|mein\\w*|sein\\w*|ihr\\w*|unser\\w*|eure?\\w*|ton|ta|tes|mon|ma|mes|son|sa|ses|votre|vos|notre|nos)\\s+$")
    }
}
