package org.liberationdata.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a log line says of who it is about (#675): no mail address, whoever wrote the line. */
class LogNamesTest {
    private val names = LogNames { listOf("gmail:ada@example.com", "imap:ada@zoho.example", "microsoft:ada@example.com") }

    @Test
    fun `an account is named by its kind and place, however it is written`() {
        assertEquals("Sent a message from IMAP account 2 through Zoho Mail", names.without("Sent a message from ada@zoho.example through Zoho Mail"))
        assertEquals("Signed in as IMAP account 2.", names.without("Signed in as Ada@Zoho.example."))
        assertEquals("GET https://graph.example/users/IMAP account 2/messages timed out", names.without("GET https://graph.example/users/ada%40zoho.example/messages timed out"))
        // Two accounts of one address, told apart by their ids; the first where the id isn't said.
        assertEquals("Outlook account 3 and Gmail account 1", names.without("microsoft:ada@example.com and ada@example.com"))
    }

    @Test
    fun `anyone else's address isn't said either, nor a Message-ID`() {
        assertEquals("550 <an address>: no such user (an address)", names.without("550 <kofi.o+x@mail.example.org>: no such user (jörg@bücher.example)"))
        assertEquals("not found: <an address>", names.without("not found: <0b5b1a52-6c6e@example.com>"))
        assertEquals("an address", LogNames { emptyList() }.without("imap:ada@zoho.example"))
    }

    @Test
    fun `what only looks like one is left`() {
        for (line in listOf("Mail service on http://127.0.0.1:5198/api/", "java.lang.Thread@1a2b3c", "vite@7.1.2", "at sun.nio.ch (@Volatile)", "node_modules/@electron/rebuild", "50%40"))
            assertEquals(line, names.without(line))
    }

    @Test
    fun `a long line takes no time`() {
        val begun = System.nanoTime()
        names.without("a".repeat(500_000) + " @ " + "a.".repeat(250_000))
        assertTrue(System.nanoTime() - begun < 5_000_000_000)
    }
}
