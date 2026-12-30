package org.liberationdata.mail.summaries

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
    fun `a quote with only Outlook's header above it leaves nothing said before, and what is new in it stays (#745)`() {
        fun heads(from: String, sent: String, to: String, subject: String) = listOf(
            "________________________________\n$from: Ada <ada@example.org>\n$sent: Monday, 14 December 2026 3:30 PM\n$to: Bo <bo@example.org>\n$subject: Re: The hall",
            "-----Original Message-----\n*$from:* Ada <ada@example.org>\n*$sent:* Monday, 14 December 2026 3:30 PM\n*$to:* Bo; Tess; Cy;\n Dee\n*$subject:* Re: The hall",
            "$from: Ada <ada@example.org> $sent: Monday, 14 December 2026 3:30 PM $to: Bo <bo@example.org> $subject: Re: The hall",
        )
        val all = heads("From", "Sent", "To", "Subject") + heads("Von", "Gesendet", "An", "Betreff") + heads("De", "Envoyé", "À", "Objet") + heads("De", "Enviado el", "Para", "Asunto")
        for (head in all) for (html in listOf(false, true)) {
            val own = OwnWords()
            fun of(t: String, held: Boolean = true) = if (html) own.of(null, t.split('\n').joinToString("") { "<div>${it.replace("<", "&lt;").ifEmpty { "<br>" }}</div>" }, held) else own.of(t, null, held)
            of("Hi Bo,\n\n$first\n\nThanks,\n\nAda", held = false)
            assertEquals("Hi Ada,\nThe tenth.\nThanks,\nBo", of("Hi Ada,\n\nThe tenth.\n\nThanks,\n\nBo\n\n$head\n\nHi Bo,\n\n$first\n\nForty people.\n\nThanks,\n\nAda").replace("\nForty people.", ""), head)
            assertEquals("Good.\nThanks,\nAda", of("Good.\n\nThanks,\n\nAda\n\n$head\n\nHi Ada,\n\nThe tenth.\n\nThanks,\n\nBo\n\nHi Bo,\n\nForty people.\n\nThanks,\n\nAda"), head)
        }
    }

    @Test
    fun `lines that only look like such a header stay, and so does a forward's (#745)`() {
        val visit = "From: Monday\nTo: Friday\nTime: 10:30\nThe hall is open."
        assertEquals("$visit\nThanks, Ada", OwnWords().of(visit.replace("\n", "\n\n") + "\n\nThanks, Ada", null, true))
        assertEquals("Date: 4 May\nSubject: the hall", OwnWords().of("Date: 4 May\n\nSubject: the hall", null, true))
        val forward = "See below.\n\nFrom: Ada <ada@example.org>\n\nSent: Monday 3:30 PM\n\nSubject: The hall\n\n$first"
        assertEquals(forward.replace("\n\n", "\n"), OwnWords().of(forward, null, false))
        // Said for the first time inside the quote: kept.
        assertEquals("Yes.\nThe caterer is booked.", OwnWords().of("Yes.\n\nFrom: Ada\nSent: Monday 3:30 PM\nSubject: The hall\n\nThe caterer is booked.", null, true))
    }

    @Test
    fun `the header is known however it is written, and nothing of it is left (#745)`() {
        val heads = mapOf(
            "non-breaking spaces" to "De\u00A0: Ada <ada@example.org>\nEnvoyé\u00A0: lundi 14 décembre 2026 15:30\nÀ\u00A0: Bo\nObjet\u00A0: Re: The hall",
            "a capital beyond ASCII" to "Från: Ada <ada@example.org>\nSkickat: den 14 december 2026 15:30\nTill: Bo\nÄmne: Re: The hall",
            "the recipient last" to "De : Ada <ada@example.org>\nDate : lundi 14 décembre 2026 à 15:30\nObjet : Re: The hall\nÀ : Bo <bo@example.org>\nCc : Tess",
            "blank lines between" to "From: Ada <ada@example.org>\n\nSent: Monday, 14 December 2026 3:30 PM\n\nTo: Bo\n\nSubject: Re: The hall",
            "bold with two stars" to "**From**: Ada\n**Sent**: Monday, 14 December 2026 3:30 PM\n**To**: Bo\n**Subject**: Re: The hall",
            "many recipients, wrapped" to "From: Ada\nSent: Monday, 14 December 2026 3:30 PM\nTo: Bo;\n${"Tess <tess@example.org>;\n".repeat(7)}Cc: Cy;\nDee\nSubject: Re: The hall",
            "the date wrapped" to "From: Ada <ada@example.org> Sent: Monday, 14 December 2026\n3:30 PM To: Bo <bo@example.org> Subject: Re: The hall",
        )
        for ((name, head) in heads) for (html in listOf(false, true)) {
            val own = OwnWords()
            fun of(t: String) = if (html) own.of(null, t.split('\n').joinToString("") { "<div>${it.replace("<", "&lt;").ifEmpty { "<br>" }}</div>" }, true) else own.of(t, null, true)
            of("Which day?\n\nAda")
            assertEquals("The tenth.", of("The tenth.\n\n$head\n\nWhich day?\n\nAda"), "$name, html $html")
        }
    }

    @Test
    fun `a list of From, Date and Subject with no time it was sent is no header (#745)`() {
        val memo = "From: London\nTo: Paris\nDate: 14.12.2026\nSubject: the trip"
        assertEquals(memo.replace('\n', ' '), OwnWords().of(memo, null, true))
        assertEquals(memo, OwnWords().of(null, "<div>${memo.replace("\n", "<br>")}</div>", true))
        val slot = "From: 10:00 To: 12:00 Date: 4 May Subject: the hall"
        assertEquals(slot, OwnWords().of(slot, null, true))
        // A date written without its year is no time either.
        val short = "Von: Berlin\nDatum: 14.12.\nBetreff: die Reise"
        assertEquals(short.replace('\n', ' '), OwnWords().of(short, null, true))
    }

    @Test
    fun `words right below the header stay, whatever they start with or hold (#745)`() {
        val head = "From: Ada\nSent: Monday 3:30 PM\nTo: Bo\nSubject: The hall"
        for (line in listOf("Do: bring the chairs.", "Date: the tenth is best.", "I'd like to: come early.", "A: yes, forty.")) {
            assertEquals("Yes.\n$line", OwnWords().of("Yes.\n\n$head\n$line", null, true))
            assertEquals("Yes.\n$line", OwnWords().of(null, "<p>Yes.</p>" + "$head\n$line".lines().joinToString("") { "<p>$it</p>" }, true))
        }
        // A whole message run into its header's line can't be told from it, so it is kept.
        val run = "From: Ada Sent: Monday 3:30 PM To: Bo Subject: The hall " + "$first ".repeat(5).trim()
        assertEquals(run, OwnWords().of(run, null, true))
        // Nor are words on that line above it dropped, in any script.
        for (words in listOf("Thanks!", "Спасибо!", "好的。")) {
            val line = "$words From: Ada Sent: Monday 3:30 PM To: Bo Subject: The hall"
            assertEquals(line, OwnWords().of(line, null, true))
        }
    }

    @Test
    fun `an answer inside the quote that ends with a colon stays, as does a line that leads to an older quote, once (#745)`() {
        val head = "From: Ada\nSent: Monday 3:30 PM\nTo: Bo\nSubject: The hall"
        for (line in listOf("We open at 10:30, so please bring:", "On 14 December 2026 at 10:30 we need:", "Yes, do. On 14/12/26 15:30, Ada wrote:")) {
            val own = OwnWords()
            assertEquals("Yes.\n$line", own.of("Yes.\n\n$head\n\n$line", null, true))
            assertEquals("Good.", own.of("Good.\n\n$head\n\nYes.\n\n$head\n\n$line", null, true))
        }
    }

    @Test
    fun `very long text takes no long time (#745)`() {
        val n = 200_000
        fun fill(s: String) = s.repeat(n / s.length)
        val texts = listOf(fill("From: a "), fill("From: a\n"), fill("From: a\n\n"), "From: a " + fill("sent: 1 "), "From: a\n" + fill("Sent: "), fill("-"), fill("- "), fill("*"), fill(" "), fill("1"), fill("12:3"),
            "From: a\nSent: 3:30 PM\nSubject: b\n\n" + fill("14/12/26 15:30 <a@"), "From: a\nSent: 3:30 PM\nSubject: b\n\n" + fill("a@b ") + ":", fill("From: a\nSent: 3:30 PM\nSubject: b\n"), fill("From: a\n" + "to: b ".repeat(500) + "\n"))
        for ((i, t) in texts.withIndex()) {
            val start = System.nanoTime()
            OwnWords().of(t, null, true)
            val ms = (System.nanoTime() - start) / 1_000_000
            assertTrue(ms < 3_000, "text $i took $ms ms")
        }
    }

    @Test
    fun `words are counted in scripts with spaces between them and without`() {
        assertEquals(4, OwnWords.count("One, two – three\nfour"))
        assertEquals(0, OwnWords.count(" - \n"))
        assertEquals(5, OwnWords.count("会議は明日です ok"), "seven... in pairs, and one word")
        assertEquals(2, OwnWords.count("Привет, мир"))
    }
}
