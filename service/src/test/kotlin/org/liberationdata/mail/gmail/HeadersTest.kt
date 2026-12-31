package org.liberationdata.mail.gmail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeadersTest {
    private fun a(email: String, name: String? = null) = Address(email, name)

    @Test
    fun `address lists`() {
        assertEquals(listOf(a("ada@example.org", "Ada Lindqvist")), Headers.addresses("Ada Lindqvist <Ada@Example.org>"))
        assertEquals(listOf(a("ada@example.org")), Headers.addresses("ada@example.org"))
        assertEquals(listOf(a("ada@example.org")), Headers.addresses("<ada@example.org>"))
        assertEquals(
            listOf(a("ada@example.org", "Lindqvist, Ada"), a("bo@example.net", "Bo"), a("cy@example.com")),
            Headers.addresses("\"Lindqvist, Ada\" <ada@example.org>, Bo <bo@example.net>,cy@example.com"),
        )
        // Angle brackets and quotes inside a quoted name.
        assertEquals(listOf(a("x@example.org", "A <b> \"c\"")), Headers.addresses("\"A <b> \\\"c\\\"\" <x@example.org>"))
        // The same address twice is one person.
        assertEquals(listOf(a("ada@example.org", "Ada")), Headers.addresses("Ada <ada@example.org>, ADA@example.org"))
    }

    @Test
    fun `comments, groups and the undisclosed`() {
        assertEquals(listOf(a("ada@example.org", "Ada")), Headers.addresses("ada@example.org (Ada)"))
        assertEquals(listOf(a("ada@example.org", "Ada")), Headers.addresses("Ada (work) <ada@example.org>"))
        assertEquals(listOf(a("a@x.org"), a("b@y.org", "B")), Headers.addresses("Team: a@x.org, B <b@y.org>;"))
        assertEquals(emptyList(), Headers.addresses("undisclosed-recipients:;"))
        assertEquals(emptyList(), Headers.addresses("\"\\@\": x@example.org"))
        assertEquals(emptyList(), Headers.addresses("Not an address"))
        assertEquals(emptyList(), Headers.addresses(null))
        assertEquals(emptyList(), Headers.addresses(""))
        // A name that is only the address is no name.
        assertEquals(listOf(a("ada@example.org")), Headers.addresses("\"ada@example.org\" <ada@example.org>"))
    }

    @Test
    fun `encoded words`() {
        assertEquals("Grüße", Headers.decodeWords("=?UTF-8?B?R3LDvMOfZQ==?="))
        assertEquals("Café au lait", Headers.decodeWords("=?ISO-8859-1?Q?Caf=E9_au_lait?="))
        assertEquals("こんにちは", Headers.decodeWords("=?ISO-2022-JP?B?GyRCJDMkcyRLJEEkTxsoQg==?="))
        // Whitespace between two encoded words goes; elsewhere it stays.
        assertEquals("ab c", Headers.decodeWords("=?UTF-8?Q?a?= =?UTF-8?Q?b?= c"))
        assertEquals(listOf(a("j@example.org", "Jürgen")), Headers.addresses("=?utf-8?q?J=C3=BCrgen?= <j@example.org>"))
        // Part of a name, whatever is in it: never where one address ends and the next begins, nor an address.
        assertEquals(listOf(a("j@example.org", "cy@example.net,")), Headers.addresses("=?utf-8?Q?cy=40example.net=2C?= <j@example.org>"))
        assertEquals(listOf(a("j@example.org", "<cy@example.net>")), Headers.addresses("=?utf-8?Q?=3Ccy=40example.net=3E?= <j@example.org>"))
        assertEquals(listOf(a("j@example.org", "Smith, Jo (Work)"), a("bo@example.net")), Headers.addresses("=?utf-8?Q?Smith,_Jo_=28Work=29?= <j@example.org>, bo@example.net"))
        assertEquals(listOf(a("j@example.org", "Jo Smith")), Headers.addresses("\"=?utf-8?Q?Jo?= =?utf-8?Q?_Smith?=\" <j@example.org>"))
        assertEquals(listOf(a("j@example.org", "Jo Smith")), Headers.addresses("=?utf-8?Q?=22Jo_Smith=22?= <j@example.org>"))
        assertEquals(listOf(a("j@example.org")), Headers.addresses("=?utf-8?Q?j=40example.org?= <j@example.org>"))
        assertEquals(listOf(a("j@example.org", "Jo \"JJ\" Smith")), Headers.addresses("=?utf-8?Q?=22Jo__=5C=22JJ=5C=22_Smith=22?= <j@example.org>"))
        // An unknown charset is left as written.
        assertEquals("=?x-nope?Q?a?=", Headers.decodeWords("=?x-nope?Q?a?="))
    }

    @Test
    fun `an address some program encoded too is read, though it is never one that could be read one way only`() {
        val jo = "jo@example.net"
        for ((from, name) in listOf(
            "=?utf-8?Q?Jo_=3Cjo=40example.net=3E?=" to "Jo", "=?utf-8?Q?jo=40example.net?=" to null, "Jo <=?utf-8?Q?jo=40example.net?=>" to "Jo", "Jo <=?utf-8?Q?jo?=@example.net>" to "Jo",
        )) {
            assertEquals(listOf(a(jo, name)), Headers.addresses(from), from)
            assertNotEquals(jo, Headers.soleAddress(from), from)
        }
        assertEquals(listOf(a("a@example.org"), a("b@example.org")), Headers.addresses("=?utf-8?Q?a=40example.org=2C_b=40example.org?="))
        // Beside others, nobody is left out; those that can be read come first.
        assertEquals(listOf(a("cy@example.net"), a(jo, "Jo")), Headers.addresses("=?utf-8?Q?Jo_=3Cjo=40example.net=3E?=, cy@example.net"))
        assertEquals(listOf(a("bo@example.net", "Bo"), a(jo, "Jo")), Headers.addresses("=?utf-8?Q?Jo?= <=?utf-8?Q?jo=40example.net?=>, Bo <bo@example.net>"))
    }

    @Test
    fun `an encoded word is one piece, whatever is in it as written`() {
        for ((word, name) in listOf("Jo_(Work)" to "Jo (Work)", "Jo_\"Smith" to "Jo \"Smith", "Smith,Jo" to "Smith,Jo", "=27Jo=27" to "Jo", "a:b;c" to "a:b;c", "<cy@example.net>" to "<cy@example.net>")) {
            assertEquals(listOf(a("jo@example.net", name), a("bo@example.net", "Bo")), Headers.addresses("=?utf-8?Q?$word?= <jo@example.net>, =?utf-8?Q?Bo?= <bo@example.net>"), word)
        }
        // The characters that stand for one while it is read are nobody's.
        assertEquals(listOf(a("jo@example.net", "\uFFFD0\uFFFD Jo")), Headers.addresses("\uE0000\uE001 =?utf-8?Q?Jo?= <jo@example.net>"))
        assertEquals(listOf(a("jo@example.net", "\uFFFD7\uFFFD")), Headers.addresses("\uE0007\uE001 <jo@example.net>"))
    }

    @Test
    fun `a received address is read as it was written - what Compose takes off one pasted is kept, so it never stands for another (#776)`() {
        // Pasted, these are the address; received, they are another, which may have passed no one's DMARC as it.
        for (from in listOf("ceo@example.com\u200B", "\u200Bceo@example.com", "<ceo@example.com\uFEFF>", "Ceo <\u201Cceo@example.com\u201D>", "ceo@example.com\u00AD")) {
            val read = Headers.addresses(from).map { it.email }
            assertTrue(read.none { it == "ceo@example.com" }, "$from: $read")
            assertTrue(Addresses.parse(from).single().email == "ceo@example.com", from)
        }
        for (from in listOf("<mailto:ceo%40example.com>", "mailto:ceo%40example.com", "<mailto:%63eo@example.com>")) {
            assertTrue(Headers.addresses(from).none { it.email == "ceo@example.com" }, from)
        }
        // Nor does a link's query, read as it always was, put anyone else in.
        assertTrue(Headers.addresses("<mailto:ceo@example.com?cc=eve@example.net>").none { it.email == "eve@example.net" })
    }

    @Test
    fun `a sender that can be read one way only, or none`() {
        for (from in listOf(
            "j@example.org", "<J@Example.org>", " Jo\r\n <j@example.org> ", "\"Smith, Jo\" <j@example.org>", "\"cy@example.net\" <j@example.org>", "j@example.org (Jo)", "Jo (Work) <j@example.org>", "O'Neil & Co. <j@example.org>",
            "Jürgen <j@example.org>", "J@example.org <j@Example.org>", "\"j@example.org\" <j@example.org>", "=?utf-8?Q?cy=40example.net=2C?= <j@example.org>",
        )) assertEquals("j@example.org", Headers.soleAddress(from), from)
        assertEquals("o'neil+x@example.org", Headers.soleAddress("O'Neil+x@example.org"))
        for (from in listOf(
            null, "", "Jo", "Jo <>", "Jo <j>", "@example.org",
            // Several, or what could be.
            "cy@example.net, j@example.org", "cy@example.net, <j@example.org>", "cy@example.net; j@example.org", "cy@example.net j@example.org", "cy@example.net <j@example.org>", "<cy@example.net> j@example.org",
            "<cy@example.net> <j@example.org>", "Team: j@example.org;", "Smith, Jo <j@example.org>", "=?utf-8?Q?<cy@example.net>,?= <j@example.org>", "<cy@example.net@example.org>",
            "\"cy@example.net, Jo\" <j@example.org>", "()\") cy@example.net, \" <j@example.org>", "()\") cy@example.net (\"\"), \" <j@example.org>", "Jo cy@example.net <j@example.org>",
            "\" <cy@example.net>, \" <j@example.org>", "\": cy@example.net;, \" <j@example.org>", "\"<cy@example.net>\" <j@example.org>", "\"a;b\" <j@example.org>", "Jo; Smith <j@example.org>", "Jo: x <j@example.org>",
            "\"Jo\\\" <j@example.org>", "(\") <j@example.org>", "(a\\) <j@example.org>", "(<a) <j@example.org>", "(cy@example.net) <j@example.org>",
            // Quotes and comments: one not ended, or with a quoted pair, or one in the other.
            "\"Jo <cy@example.net>", "Jo\" <j@example.org>", "\"a \\\" b\" <j@example.org>", "(a\\) <cy@example.net>) j@example.org", "cy@example.net ((x) <j@example.org>", "(\") <j@example.org> (\")",
            "<cy@example.net> \" <j@example.org> (\")", "\\\"<cy@example.net>\" \" \" <j@example.org>", "((a) b) <j@example.org>",
            // Something after it.
            "<j@example.org> Jo", "<j@example.org> (Jo)", "j@example.org (Jo) (Jo)", "j@example.org>",
            // An address that isn't as written, or no address.
            "'j@example.org", "<'j@example.org>", "mailto:j@example.org", "<j @example.org>", "bac\u212A@example.org", "j\u200B@example.org", "j\u0000@example.org", "\u0441y@example.org", "j@ex\u00E4mple.org",
            "=?utf-8?Q?cy=40example.net?=", "a".repeat(100_000) + " <j@example.org>", "\"" + "\\\"".repeat(100_000) + "\" <j@example.org>",
        )) assertNull(Headers.soleAddress(from), from?.take(80))
        // As long as is taken: no trouble with it.
        for (c in listOf("a", "(a)", "\"a\"", "(", "\"", "a (", " ")) Headers.soleAddress(c.repeat(1980 / c.length) + "<j@example.org>")
    }

    @Test
    fun `a long header takes a time in proportion to its length`() {
        val started = System.nanoTime()
        for (long in listOf("(".repeat(50_000), ")" + "(".repeat(50_000), "a@b)" + "(".repeat(50_000), "()" + "(".repeat(50_000) + " <jo@example.net>", "a".repeat(50_000) + "@" + ":".repeat(50_000))) {
            Headers.addresses(long)
            Headers.date(long)
        }
        assertTrue(System.nanoTime() - started < 2_000_000_000)
    }

    @Test
    fun dates() {
        val at = 1_797_327_000_000L // 2026-12-15T09:30:00Z
        assertEquals(at, Headers.date("Tue, 15 Dec 2026 09:30:00 +0000"))
        assertEquals(at, Headers.date("Tue, 15 Dec 2026 20:30:00 +1100 (AEDT)"))
        assertEquals(at, Headers.date("15 Dec 2026 09:30:00 GMT"))
        assertEquals(at, Headers.date("Tue,  15 Dec 2026 09:30 +0000"))
        assertNull(Headers.date("sometime last week"))
        assertNull(Headers.date(null))
    }
}
