package org.liberationdata.mail.summaries

import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Whether the words a sentence rests on are in the mail, and whether it says no more than they do. */
class CitationsTest {
    private fun message(key: String, text: String) = OwnMessage(key, "Ada", LocalDate.of(2026, 3, 4).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), text)
    private fun citations(vararg texts: String, language: Language? = Language.ENGLISH) = Citations(texts.mapIndexed { i, t -> message("m${i + 1}", t) }, ZoneOffset.UTC, language)
    private fun Citations.cited(words: String, key: String? = null) = found(words, key)?.cite
    private fun Citations.wrong(text: String, words: String, place: Place = Place.NOW) = wrong(text, place, listOfNotNull(found(words, null)))

    @Test
    fun `words are found whatever their case, spaces and marks, and cited as the mail has them`() {
        val c = citations("The hut is\nbooked – “for three”, Kofi.", "Is the hut booked?")
        assertEquals(Cite("m1", "hut is\nbooked – “for three"), c.cited("Hut is booked: for three"))
        assertEquals(Cite("m2", "the hut"), c.cited("the hut", "m2"), "in the message named first")
        assertEquals(Cite("m1", "for three”, Kofi"), c.cited("for three, kofi", "m2"), "in another, when it isn't there")
        assertNull(c.cited("the hut is paid"))
        assertNull(c.cited("ut is booked"), "not from inside a word")
        assertNull(c.cited("…"))
    }

    @Test
    fun `words with no spaces between them are found inside others`() {
        assertEquals(Cite("m1", "田中さんに頼む"), citations("ポスターは田中さんに頼むつもりです。").cited("田中さんに頼む"))
        assertEquals(Cite("m1", "नमस्ते दुनिया"), citations("जी, नमस्ते दुनिया।").cited("नमस्ते दुनिया"))
    }

    @Test
    fun `words copied nearly right are the sentence most like them, in its own words`() {
        val c = citations("Hello all. The plumber can come on Tuesday at ten. See you.")
        assertEquals(Cite("m1", "The plumber can come on Tuesday at ten."), c.cited("The plumber could come on Tuesday at ten"))
        assertNull(c.cited("The electrician has been and gone already"))
    }

    @Test
    fun `a text with no full stops isn't the sentence most like any words`() {
        val run = (1..300).joinToString(" ") { "the electrician has seen and gone over a ready list" }
        assertNull(citations(run).cited("The electrician has been and gone already"))
    }

    @Test
    fun `words cut inside a character are cited without its half`() {
        assertEquals(Cite("m1", "See you"), citations("See you\uD83D\uDE00 soon").cited("See you\uD83D"))
    }

    @Test
    fun `a number of very many parts is read as any`() {
        val c = citations("1" + ".1".repeat(100_000) + " is the build. The hut is 126.")
        assertNull(c.wrong("The hut costs 126.", "The hut is 126"))
    }

    @Test
    fun `what is wrong is told in short, however long the mail's sentence`() {
        val c = citations("Could we meet at 8:30 " + "or a little later ".repeat(1_000))
        assertTrue(assertNotNull(c.wrong("The visit is at 8:30.", "meet at 8:30")).length < 1_000)
        assertTrue(assertNotNull(c.wrong("The two of you are meeting.", "Could we meet")).length < 1_000)
    }

    @Test
    fun `a number or a currency no email has is wrong, however either writes it`() {
        val c = citations("The hut is 126 for one night, from 19:00. Bring 07 bags.")
        assertNull(c.wrong("The hut costs 126 and opens at 7 pm for 7 bags.", "The hut is 126"))
        assertNull(c.wrong("Ada wrote on 4 March.", "The hut is 126"), "the day an email is from")
        assertEquals("No email has \"162\".", c.wrong("The hut costs 162.", "The hut is 126"))
        assertEquals("No email has \"$\".", c.wrong("The hut costs $126.", "The hut is 126"))
        assertEquals("No email has \"$\".", citations("The hut is €126.").wrong("The hut costs €126 or $126.", "The hut is"), "each of them")
    }

    @Test
    fun `what was only asked for isn't told as settled`() {
        val c = citations("Could we meet at 8:30? The boiler is serviced on 17 September.")
        assertTrue(assertNotNull(c.wrong("The visit is at 8:30.", "meet at 8:30")).startsWith("\"8:30\" was only asked for or proposed"))
        assertNull(c.wrong("You asked to meet at 8:30.", "meet at 8:30"))
        assertNull(c.wrong("The boiler is serviced on 17 September.", "serviced on 17 September"))
        assertTrue(assertNotNull(c.wrong("The visit is about the boiler at 8:30.", "The boiler", Place.ABOUT)).startsWith("The opening only says"))
        assertTrue(assertNotNull(c.wrong("The two of you are meeting.", "Could we meet")).startsWith("The words cited only ask or propose"))
        assertNull(c.wrong("The two of you are meeting.", "Could we meet", Place.ABOUT))
        assertNull(c.wrong("Ada wants to meet.", "Could we meet"))
        for (not in listOf("isn't", "isn’t", "is not")) assertNull(c.wrong("The visit at 8:30 $not confirmed.", "meet at 8:30"), not)
        val may = citations("Could we meet on 7 May?")
        assertNotNull(may.wrong("The visit is on 7 May.", "meet on 7 May"), "a month isn't \"may\"")
    }

    @Test
    fun `asked for is told by its words in English, German and French, and by nothing in other languages`() {
        val french = citations("Est-ce que le 4 juillet vous irait ?", language = Language.FRENCH)
        assertNotNull(french.wrong("Le repas est reporté au 4 juillet.", "le 4 juillet vous irait"))
        assertNull(french.wrong("Le syndic propose le 4 juillet.", "le 4 juillet vous irait"))
        assertNull(french.wrong("Le 4 juillet sera confirmé dès que Claire répond.", "le 4 juillet vous irait"))
        val german = citations("Ich würde Nord nehmen, für 3800 Euro.", language = Language.GERMAN)
        assertNotNull(german.wrong("Nord streicht für 3800 Euro.", "Nord nehmen"))
        assertNull(german.wrong("Jonas würde Nord nehmen, für 3800 Euro.", "Nord nehmen"))
        val spanish = citations("¿Te va bien el martes 7?", language = Language.SPANISH)
        assertNull(spanish.wrong("Pregunta por el martes 7.", "el martes 7"), "no way to say it right is known here")
        assertNull(citations("Could we meet at 8:30?", language = null).wrong("At 8:30.", "meet at 8:30"))
    }
}
