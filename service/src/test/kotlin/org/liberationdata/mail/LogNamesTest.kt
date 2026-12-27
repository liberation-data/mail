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
    fun `nor one of an unusual kind`() {
        val unusual = listOf("\"ada b\"@example.com", "राम@उदाहरण.भारत", "jo\u0308rg@bu\u0308cher.example", "j%C3%B6rg%40b%C3%BCcher.example",
            "ada@mail_1.example.com", "ada@localhost", "ada@exampl", "ada@cafe.example", "ada@192.168.1.5", "ada@[IPv6:2001:db8::1]")
        for (address in unusual) assertEquals("to <an address>: no", names.without("to <$address>: no"))
        // Mail takes an IMAP account of such an address.
        assertEquals("Signed in as IMAP account 1", LogNames { listOf("imap:ada@192.168.1.5") }.without("Signed in as ada@192.168.1.5"))
        assertEquals("IMAP account 1:m:12", LogNames { listOf("imap:\"ada\"@example.com") }.without("imap:\"ada\"@example.com:m:12"))
    }

    @Test
    fun `what only looks like one is left`() {
        for (line in listOf("Mail service on http://127.0.0.1:5198/api/", "java.lang.Thread@1a2b3c", "Thread@abcdef12[done]", "a Thread@abcdef12.", "java.base@25.0.1/java.lang", "vite@7.1.2", "at sun.nio.ch (@Volatile)", "node_modules/@electron/rebuild", "50%40",
            "Cannot find module '@electron/rebuild'", "import \"x\" from \"@vitejs/plugin-react\"", """{"code":"x","@odata.type":"y"}"""))
            assertEquals(line, names.without(line))
    }

    @Test
    fun `a long line takes no time`() {
        val begun = System.nanoTime()
        for (line in listOf("a".repeat(40_000) + " @ " + "a.".repeat(20_000), "a@".repeat(20_000), "\"".repeat(40_000) + "@", "\"\\a".repeat(12_000) + "@", "1@" + "a".repeat(40_000), "a@1.".repeat(10_000)))
            names.without(line)
        assertTrue(System.nanoTime() - begun < 5_000_000_000)
    }
}
