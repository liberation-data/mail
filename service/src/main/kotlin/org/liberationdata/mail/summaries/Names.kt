package org.liberationdata.mail.summaries

/**
 * How the reader's names are compared (#783): one way for the names [Reader] learns and compares and the names
 * [ThirdPerson] looks for in a summary, so that the two agree. Either apostrophe is one ("O'Brien", "O’Brien"); a title is
 * the same with a full stop or none ("Mr", "Mr."); a hyphen joins one word ("Anne-Marie" is neither "Anne" nor "Marie").
 */
internal object Names {
    /** Titles before a name, in lower case: English, German and French. */
    private val TITLES = setOf("mr", "mrs", "ms", "dr", "herr", "frau", "monsieur", "madame")
    private val WORD = Regex("[\\p{L}\\p{N}'’-]+")

    /** Whether [word] is a title, with a full stop or none. */
    fun isTitle(word: String) = word.lowercase().trimEnd('.') in TITLES

    /** [name] as two that are the same name are: in lower case, "’" as "'". */
    fun key(name: String) = name.lowercase().replace('’', '\'')

    /** [name]'s words, to compare: each a [key], less a title. */
    fun words(name: String): List<String> = WORD.findAll(name).map { key(it.value) }.filterNot { it in TITLES }.toList()

    /**
     * [name] as a whole word in text: its first letter a capital as the name has it, a title with a full stop or none,
     * either apostrophe for one; not part of a word [words] has whole ("Anne" in "Anne-Marie", "Arcy" in "D'Arcy"). A
     * possessive after it is still the name ("Anne's").
     */
    fun pattern(name: String): Regex {
        val words = name.split(' ').map { w ->
            val title = isTitle(w)
            val word = if (title) w.trimEnd('.') else w
            val first = word.first()
            val head = if (first.isUpperCase()) Regex.escape(first.toString()) else "[${Regex.escape(first.toString())}${Regex.escape(first.uppercase())}]"
            head + word.substring(1).split('\'', '’').joinToString("['’]", transform = Regex::escape) + if (title) "\\.?" else ""
        }
        return Regex("(?<![\\p{L}\\p{N}])(?<!\\p{L}[-'’])" + words.joinToString("\\s+") + "(?![\\p{L}\\p{N}]|-\\p{L})")
    }
}
