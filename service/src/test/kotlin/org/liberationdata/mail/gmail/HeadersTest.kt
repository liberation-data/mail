package org.liberationdata.mail.gmail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
        // Whitespace between two encoded words goes; elsewhere it stays.
        assertEquals("ab c", Headers.decodeWords("=?UTF-8?Q?a?= =?UTF-8?Q?b?= c"))
        assertEquals(listOf(a("j@example.org", "Jürgen")), Headers.addresses("=?utf-8?q?J=C3=BCrgen?= <j@example.org>"))
        // An unknown charset is left as written.
        assertEquals("=?x-nope?Q?a?=", Headers.decodeWords("=?x-nope?Q?a?="))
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
