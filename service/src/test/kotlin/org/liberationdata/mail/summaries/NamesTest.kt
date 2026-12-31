package org.liberationdata.mail.summaries

import kotlin.test.Test
import kotlin.test.assertEquals

/** One way to compare the reader's names (#783), for learning ([Reader]) and checking ([ThirdPerson]): made-up names only. */
class NamesTest {
    @Test
    fun `a name's words`() {
        for ((name, words) in listOf(
            "Alex Blake" to listOf("alex", "blake"),
            "ALEX" to listOf("alex"),
            "Dr Alex Blake" to listOf("alex", "blake"),
            "Dr. Alex Blake" to listOf("alex", "blake"),
            "Mr Blake" to listOf("blake"),
            "Herr Blake" to listOf("blake"),
            "O'Brien" to listOf("o'brien"),
            "O’Brien" to listOf("o'brien"),
            "Anne-Marie Blake" to listOf("anne-marie", "blake"),
            "Alex J. Blake" to listOf("alex", "j", "blake"),
        )) assertEquals(words, Names.words(name), name)
    }

    @Test
    fun `a name in text`() {
        for ((name, text, found) in listOf(
            Triple("Alex", "Alex will let the plumber in.", true),
            Triple("Alex", "Alexander will let the plumber in.", false),
            Triple("Alex", "alex@example.org wrote.", false),
            Triple("Will", "Sam will call.", false),
            Triple("Will", "Will calls Sam.", true),
            Triple("papa", "Robin asks Papa.", true),
            Triple("Alex Blake", "The plumber calls Alex  Blake.", true),
            Triple("Mr Blake", "The invoice is for Mr. Blake.", true),
            Triple("Mr. Blake", "The invoice is for Mr Blake.", true),
            Triple("Ms O'Brien", "The invoice is for Ms O’Brien.", true),
            Triple("O’Brien", "O'Brien pays.", true),
            Triple("Anne", "Anne-Marie pays.", false),
            Triple("Anne", "Marie-Anne pays.", false),
            Triple("Anne", "Anne's plumber comes.", true),
            Triple("Arcy", "D'Arcy pays.", false),
            Triple("Arcy", "D’Arcy pays.", false),
        )) assertEquals(found, Names.pattern(name).containsMatchIn(text), "$name in \"$text\"")
    }

    @Test
    fun `names with the same words are found in each other`() {
        for ((a, b) in listOf("O'Brien" to "O’Brien", "Mr. Blake" to "Mr Blake", "Dr Blake" to "Dr. Blake")) {
            assertEquals(Names.words(a), Names.words(b))
            assertEquals(Names.key(a).replace(".", ""), Names.key(b).replace(".", ""))
            assertEquals(true, Names.pattern(a).containsMatchIn(b), "$a in $b")
            assertEquals(true, Names.pattern(b).containsMatchIn(a), "$b in $a")
        }
    }
}
