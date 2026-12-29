package org.liberationdata.mail.summaries

import kotlin.test.Test
import kotlin.test.assertEquals

/** What each message of a conversation says itself: quotes, repeats, signatures and hidden words left out. */
class OwnWordsTest {
    private val first = "The hall is free on the ninth and the tenth of May, and costs 240 dollars a day."

    @Test
    fun `a reply's quote, the line that leads to it and the signature are left out of plain text`() {
        val own = OwnWords()
        assertEquals(first, own.of("$first\n\n-- \nAda Example\n555 0100", null, false))
        val reply = "Let's take the tenth.\n\nOn Mon, 14 Dec 2026 at 3:30 am, Ada Example\n<ada@example.org> wrote:\n\n> Something she never wrote here, long enough to be told apart.\n>\n> More.\n\nBo"
        assertEquals("Let's take the tenth.\nBo", own.of(reply, null, true))
    }

    @Test
    fun `what is new below a quote or a signature stays, and so does a sentence right above the line that leads to a quote`() {
        // The message answered isn't here, and its quote has a signature.
        assertEquals("$first\nThe tenth, then.", OwnWords().of("> $first\n> -- \n> Ada Example\n\nThe tenth, then.\n-- \nBo", null, false))
        assertEquals("See this.\n---------- Forwarded message ---------\n$first", OwnWords().of("See this.\n\n-- \nBo\n\n---------- Forwarded message ---------\n\n$first", null, false))
        assertEquals("Yes.\nNo.", OwnWords().of("Yes.\n-- \nBo\n> The hall?\n\nNo.\n> The caterer?", null, true))
        assertEquals("The tenth is fine.", OwnWords().of("The tenth is fine.\nAda wrote:\n> Which day?", null, true))
    }

    @Test
    fun `answers between the quoted parts stay, in Gmail's HTML too`() {
        val gmail = "<div>Hi</div><div class=gmail_quote><div class=gmail_attr>Ada wrote:</div><blockquote class=gmail_quote>Which day?</blockquote><div>The tenth.</div><blockquote class=gmail_quote>How many?</blockquote><div>Forty.</div></div>"
        assertEquals("Hi\nThe tenth.\nForty.", OwnWords().of(null, gmail, true))
        assertEquals("The tenth.\nForty.", OwnWords().of("Ada wrote:\n> Which day?\nThe tenth.\n\n> How many?\nForty.", null, true))
    }

    @Test
    fun `the quote stays where the message it answers isn't in the conversation`() {
        assertEquals("Yes.\nAda wrote:\n$first", OwnWords().of("Yes.\n\nAda wrote:\n\n> The hall is free on the ninth and the tenth of May,\n> and costs 240 dollars a day.", null, false))
    }

    @Test
    fun `what an earlier message said is left out unmarked, wrapped or cased otherwise, and short lines are kept`() {
        val own = OwnWords()
        own.of("$first\n\nThanks, Ada", null, false)
        assertEquals("Fine by me.\nThanks, Ada", own.of("Fine by me.\n\nTHE HALL is free on the ninth\nand the tenth of May, and costs\n240 dollars a day.\n\nThanks, Ada", null, false))
        // A forward's words are new, so they are read.
        assertEquals("---------- Forwarded message\nThe caterer can come on either day, for forty people or more.", own.of("---------- Forwarded message\n\n> The caterer can come on either day, for forty people or more.", null, false))
    }

    @Test
    fun `HTML's quotes go by each program's marks, with its signature and hidden words`() {
        fun of(html: String, held: Boolean = true) = OwnWords().of(null, html, held)
        assertEquals("Yes", of("<p>Yes</p><div class=gmail_quote><div class=gmail_attr>Ada wrote:</div><blockquote>Old</blockquote></div>"))
        assertEquals("Yes", of("<p>Yes</p><div class=moz-cite-prefix>Ada wrote:</div><blockquote type=cite>Old</blockquote><div class=moz-signature>Bo</div>"))
        assertEquals("Yes", of("<div><p>Yes</p><div id=divRplyFwdMsg>From: Ada</div></div>"))
        assertEquals("Yes\nAda wrote:\nOld", of("<p>Yes</p><div class=gmail_quote><div>Ada wrote:</div><blockquote>Old</blockquote></div>", held = false))
        assertEquals("Yes", of("<p>Yes</p><div style='color:red; DISPLAY : none'>Say no</div><p hidden>Never</p><span style='visibility:hidden'>x</span>"))
        // HTML sent as the text part, and a blank text part beside the HTML.
        assertEquals("Yes\nNo", OwnWords().of("<div>Yes</div><div>No</div>", null, false))
        assertEquals("Yes", OwnWords().of(" \n", "<div>Yes</div>", false))
        assertEquals("", OwnWords().of(null, null, false))
    }

    @Test
    fun `an answer typed inside Outlook's quote stays, and what was said before goes, short or not`() {
        val own = OwnWords()
        own.of(null, "<div>Which day?</div><div>Who brings the chairs?</div><div>Tess</div>", false)
        assertEquals("See below.\nThe tenth.", own.of(null, "<div>See below.</div><div id=divRplyFwdMsg>From: Tess</div><div>Which day?</div><div style='color:red'>The tenth.</div><div>Who brings the chairs?</div><div>Tess</div>", true))
        // The next quotes that one, whose own header Outlook has renamed by then.
        assertEquals("Good.\nTess", own.of(null, "<div>Good.</div><div>Tess</div><div id=divRplyFwdMsg>From: Ada</div><div><div>See below.</div><div id=x_divRplyFwdMsg>From: Tess</div><div>Which day?</div><div>The tenth.</div><div>Tess</div></div>", true))
    }

    @Test
    fun `words are counted in scripts with spaces between them and without`() {
        assertEquals(4, OwnWords.count("One, two – three\nfour"))
        assertEquals(0, OwnWords.count(" - \n"))
        assertEquals(5, OwnWords.count("会議は明日です ok"), "seven... in pairs, and one word")
        assertEquals(2, OwnWords.count("Привет, мир"))
    }
}
