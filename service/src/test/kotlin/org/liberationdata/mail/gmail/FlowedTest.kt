package org.liberationdata.mail.gmail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FlowedTest {

    @Test
    fun `cut lines join into their paragraph, and a line without a trailing space ends it`() {
        assertEquals(
            "The ferry leaves at nine and I will be on it.\nSee you there.",
            Flowed.decode("The ferry leaves at nine \r\nand I will be on it.\r\nSee you there.", delSp = false),
        )
    }

    @Test
    fun `quoted lines join within their level only, and come out with one space after the marks`() {
        val text = "Yes.\n\n>> Is it \n>> on?\n> It is, \n> I think.\n>\n> Bye"
        assertEquals("Yes.\n\n>> Is it on?\n> It is, I think.\n>\n> Bye", Flowed.decode(text, delSp = false))
    }

    @Test
    fun `a cut line followed by another level ends there`() {
        assertEquals("> cut \nnext", Flowed.decode("> cut \nnext", delSp = false))
    }

    @Test
    fun `an empty or all-space line stays a paragraph break, even after a line ending in a space`() {
        assertEquals("One \n\nTwo", Flowed.decode("One \r\n\r\nTwo", delSp = false))
        assertEquals("One\n\nTwo", Flowed.decode("One \n   \nTwo", delSp = true))
        assertEquals("> a \n>\n> b", Flowed.decode("> a \n> \n> b", delSp = false))
    }

    @Test
    fun `stuffing is taken off, delsp drops the cut's space, the signature separator stays`() {
        assertEquals(">not a quote", Flowed.decode(" >not a quote", delSp = false))
        assertEquals("日本語の文章", Flowed.decode("日本語の \r\n文章", delSp = true))
        assertEquals("Bye\n-- \nAlex", Flowed.decode("Bye\n-- \nAlex", delSp = false))
    }

    @Test
    fun `the signature separator is never joined to a cut line above it`() {
        assertEquals("Bye \n-- \nAlex", Flowed.decode("Bye \n-- \nAlex", delSp = false))
        assertEquals("> Bye\n> -- \n> Alex", Flowed.decode("> Bye \n> -- \n> Alex", delSp = true))
    }

    @Test
    fun `IMAP's parts are unflowed after their transfer encoding and charset are read`() {
        val raw = "MIME-Version: 1.0\r\nContent-Type: text/plain; charset=iso-8859-1; format=flowed\r\n" +
            "Content-Transfer-Encoding: quoted-printable\r\n\r\nCaf=E9 at nine=20\r\nor ten, a ve=\r\nry long line.\r\n"
        val message = jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(java.util.Properties()), raw.byteInputStream())
        assertEquals("Café at nine or ten, a very long line.\n", org.liberationdata.mail.imap.MimeParts.walk(message).text)
    }

    @Test
    fun `a text part is unflowed only when its Content-Type says so`() {
        val bytes = "one \ntwo".toByteArray()
        assertEquals("one two", Mime.bodyText(bytes, html = false, contentType = "text/plain; charset=utf-8; format=flowed"))
        assertEquals("onetwo", Mime.bodyText(bytes, html = false, contentType = "text/plain; format=\"Flowed\"; delsp=yes"))
        assertEquals("one \ntwo", Mime.bodyText(bytes, html = false, contentType = "text/plain; charset=utf-8"))
        assertEquals("one \ntwo", Mime.bodyText(bytes, html = true, contentType = "text/html; format=flowed"))
    }

    @Test
    fun `Gmail's tree is read flowed`() {
        val c = Mime.walk(Parts.tree(Parts.part("", "text/plain", headers = mapOf("Content-Type" to "text/plain; format=flowed"), data = "a \nb")))
        assertEquals("a b", c.text)
        assertNull(c.html)
    }
}
