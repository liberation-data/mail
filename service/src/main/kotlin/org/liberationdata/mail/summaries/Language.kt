package org.liberationdata.mail.summaries

import java.lang.Character.UnicodeScript

/**
 * The language of a conversation (#663), for its summary to be asked for in by name: a small model told only "the language
 * of the mail" wrote of a Japanese conversation in Chinese, and of a French one in English. Known by its letters where they
 * are its own, else by its commonest [words]. [of] gives null where neither says enough, for a language not here too: the
 * model then tells for itself, as a wrong name would be worse than none.
 */
enum class Language(val shown: String, private vararg val own: UnicodeScript, words: String = "", near: String = "") {
    JAPANESE("Japanese", UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA),
    KOREAN("Korean", UnicodeScript.HANGUL),
    CHINESE("Chinese", UnicodeScript.HAN),
    GREEK("Greek", UnicodeScript.GREEK),
    THAI("Thai", UnicodeScript.THAI),
    RUSSIAN("Russian", UnicodeScript.CYRILLIC),
    ENGLISH("English", words = "the and is to of for you that it have with are we this be on i will not can"),
    GERMAN("German", words = "der die das und ist nicht ich ein eine wir mit für auf zu den es im von bei auch wird sich noch"),
    FRENCH("French", words = "le la les des et est une un vous je que pour dans nous pas au du il de en qui sur ce"),
    SPANISH("Spanish", words = "el la los las y es una un que para por con del no se en de lo está nos me", near = "i amb els és"),
    ITALIAN("Italian", words = "il la di che è per non una un sono della con gli le del si ho ci al da i"),
    PORTUGUESE("Portuguese", words = "o a os as não uma um que para com é em do da de no na se eu por", near = "non unha máis moi pero xa quen co coa"),
    DUTCH("Dutch", words = "de het een en is van niet ik voor met op dat zijn we te er aan je ook in", near = "nie ek vir julle og jeg ikke det til wy foar"),
    ;

    private val words = words.split(' ').filter { it.isNotEmpty() }.toSet()
    /** Common words it hasn't, of languages not here that share many of its [words]: Catalan; Galician; Afrikaans, Danish, Norwegian and Frisian. */
    private val near = near.split(' ').filter { it.isNotEmpty() }.toSet()

    /** Whether [text], short as it may be, can be in it: names and words of another are to be expected. */
    fun wrote(text: String): Boolean {
        val written = text.replace(LINK, " ")
        val told = of(listOf(written))
        return told == this || told == null && (this != JAPANESE || written.any { script(it) in own }) && written.count(::isOurs) * 4 >= written.count(Char::isLetter)
    }

    private fun isOurs(c: Char) = script(c).let { if (own.isEmpty()) it == UnicodeScript.LATIN else it in own || this == JAPANESE && it == UnicodeScript.HAN }

    companion object {
        /** The language most of [mail] is in, where it can be told. A letter that is a syllable or a word counts as two of an alphabet's. */
        fun of(mail: List<String>): Language? {
            // A link's letters are no language's.
            val texts = mail.map { it.replace(LINK, " ") }
            val counts = HashMap<UnicodeScript, Int>()
            var others = 0
            for (t in texts) t.codePoints().filter(Character::isLetter).forEach { c ->
                val script = UnicodeScript.of(c)
                if (entries.any { script in it.own }) counts.merge(script, 1, Int::plus) else others++
            }
            val n = { l: Language -> l.own.sumOf { counts[it] ?: 0 } }
            val kana = n(JAPANESE)
            val han = n(CHINESE)
            // Japanese is written with both; Chinese has no kana but in a name. In between, one may quote the other.
            val (most, letters) = listOf(
                (if (kana * 3 > han) JAPANESE else CHINESE.takeIf { kana * 10 <= han }) to (kana + han) * 2,
                KOREAN to n(KOREAN) * 2, GREEK to n(GREEK), THAI to n(THAI), RUSSIAN to n(RUSSIAN),
            ).maxBy { it.second }
            return if (letters <= others) byWords(texts) else most.takeIf { it != RUSSIAN || russian(texts) }
        }

        /** Many are written in Cyrillic letters. Of those with no letter Russian hasn't, it alone has ы: Ukrainian has і, and Bulgarian no ы but in a Russian's name, and many ъ. */
        private fun russian(texts: List<String>): Boolean {
            val letters = texts.map { t -> t.lowercase().filter(::isCyrillic) }
            val n = { c: Char -> letters.sumOf { t -> t.count { it == c } } }
            return n('ы') > n('ъ') && letters.all { t -> t.all { it in 'а'..'я' || it == 'ё' } }
        }

        private fun script(c: Char) = UnicodeScript.of(c.code)

        private fun isCyrillic(c: Char) = script(c) == UnicodeScript.CYRILLIC

        /** Its commonest words are a fifth of what is written in it at least, three different ones, and half as many again as any other's: near ones share some. */
        private fun byWords(texts: List<String>): Language? {
            val found = IntArray(entries.size)
            val near = IntArray(entries.size)
            val seen = HashSet<String>()
            var all = 0
            for (t in texts) for (w in WORD.findAll(t)) {
                all++
                val word = w.value.lowercase()
                seen += word
                for (l in entries) if (word in l.words) found[l.ordinal]++ else if (word in l.near) near[l.ordinal]++
            }
            val (first, second) = entries.sortedByDescending { found[it.ordinal] }
            val n = found[first.ordinal]
            return first.takeIf { n >= 4 && n * 5 >= all && n * 2 >= found[second.ordinal] * 3 && near[first.ordinal] * 10 < n && first.words.count { it in seen } >= 3 }
        }

        private val LINK = Regex("(?i)(?:https?://|www\\.)[!-~]+|[\\w.+-]{1,64}@[\\w.-]+")
        private val WORD = Regex("\\p{L}+")
    }
}
