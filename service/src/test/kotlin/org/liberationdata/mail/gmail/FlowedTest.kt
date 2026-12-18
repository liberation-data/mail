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
