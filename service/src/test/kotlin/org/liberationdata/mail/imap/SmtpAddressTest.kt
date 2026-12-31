package org.liberationdata.mail.imap

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmtpAddressTest {
    @Test
    fun `a domain goes as DNS has it only where that is the one typed`() {
        val same = listOf(
            "tess@example.com", "a..b@example.com", "info@xn--exmple-cua.org",
            // By the rules of 2003 these would be other domains: strasse.de, βόλοσ.gr, fi.example, a.b.example.
            "info@straße.de", "info@βόλος.gr", "info@\uFB01.example", "info@a\u3002b.example", "info@a\u200Db.example", "info@a\u00ADb.example",
            // No form in ASCII for what is before the @.
            "zoë@exämple.org",
        )
        assertEquals(same, same.map(SmtpAddress::of))
        assertEquals("info@xn--exmple-cua.org", SmtpAddress.of("info@exämple.org"))
        assertEquals("info@xn--exmple-cua.org", SmtpAddress.of("info@exa\u0308mple.org"), "ä as two characters")
        assertEquals("info@xn--r8jz45g.jp", SmtpAddress.of("info@例え.jp"))
    }

    @Test
    fun `compared, a domain is as DNS has it whatever is before the @ (#603)`() {
        for (a in listOf("info@exämple.org", "info@xn--exmple-cua.org")) assertEquals("info@xn--exmple-cua.org", SmtpAddress.compared(a))
        for (a in listOf("zoë@exämple.org", "zoë@xn--exmple-cua.org")) assertEquals("zoë@xn--exmple-cua.org", SmtpAddress.compared(a))
        for (a in listOf("tess@example.com", "info@straße.de", "exämple", "")) assertEquals(a, SmtpAddress.compared(a))
    }

    @Test
    fun `half a letter or a control character can't go`() {
        assertTrue(org.liberationdata.mail.gmail.Addresses.whole("田中@example.net"))
        for (bad in listOf("\u0001tess@example.com", "te\u0085ss@example.com", "te\uD83Dss@example.com")) assertFalse(org.liberationdata.mail.gmail.Addresses.whole(bad))
    }
}
