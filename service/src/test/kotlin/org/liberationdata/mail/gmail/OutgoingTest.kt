package org.liberationdata.mail.gmail

import java.time.ZonedDateTime
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OutgoingTest {
    private val date = ZonedDateTime.parse("2026-12-17T09:30:00+10:00")
    private val from = Address("me@example.com", "Alex Morgan")
    private fun message(
        subject: String = "Re: Saturday",
        to: List<Address> = listOf(Address("tess@example.org", "Tess Calder")),
        inReplyTo: String? = null,
        references: List<String> = emptyList(),
    ) = OutgoingMessage(from, to, subject = subject, text = "Sounds good.\n\n> Are you in?", html = "<p>Sounds good.</p>", inReplyTo = inReplyTo, references = references)

    /** The header lines, each unfolded (a long one may go on over lines that start with a space). */
    private fun headers(raw: String) = raw.substringBefore("\r\n\r\n").replace("\r\n ", " ").split("\r\n")
    private fun parts(raw: String, boundary: String = "b") =
        raw.substringAfter("\r\n\r\n").split("--$boundary").map { it.trim() }.filter { it.isNotEmpty() && it != "--" }
    private fun decoded(part: String) = String(Base64.getMimeDecoder().decode(part.substringAfter("\r\n\r\n")), Charsets.UTF_8)

    @Test
    fun `a message with both forms, the text first, each base64`() {
        val raw = Outgoing.rfc5322(message(), date, boundary = "b")
        assertEquals(
            listOf(
                "From: \"Alex Morgan\" <me@example.com>",
                "To: \"Tess Calder\" <tess@example.org>",
                "Subject: Re: Saturday",
                "Date: Thu, 17 Dec 2026 09:30:00 +1000",
                "MIME-Version: 1.0",
                "Content-Type: multipart/alternative; boundary=\"b\"",
            ),
            headers(raw),
        )
        val (text, html) = parts(raw)
        assertTrue(text.startsWith("Content-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: base64"))
        assertEquals("Sounds good.\n\n> Are you in?", decoded(text))
        assertTrue(html.startsWith("Content-Type: text/html; charset=UTF-8"))
        assertEquals("<p>Sounds good.</p>", decoded(html))
        assertTrue(raw.endsWith("--b--\r\n"))
        assertFalse(Regex("(?<!\r)\n").containsMatchIn(raw), "every line ends CRLF")
    }

    @Test
    fun `a reply names the message it answers and the conversation before it`() {
        val raw = Outgoing.rfc5322(message(inReplyTo = "<c@mail.example.org>", references = listOf("<a@x.example>", "<b@x.example>")), date)
        val h = headers(raw)
        assertTrue("In-Reply-To: <c@mail.example.org>" in h)
        assertTrue("References: <a@x.example> <b@x.example> <c@mail.example.org>" in h)
    }

    @Test
    fun `nothing but a Message-ID goes in the reply headers`() {
        val raw = Outgoing.rfc5322(message(inReplyTo = "not one", references = listOf("<a@x.example>\r\nBcc: someone@evil.example", "<b@x.example>")), date)
        val h = headers(raw)
        assertFalse(h.any { it.startsWith("In-Reply-To") })
        assertTrue("References: <b@x.example>" in h)
        assertFalse(raw.contains("Bcc"))
    }

    @Test
    fun `a line break in the subject or a name can't add a header`() {
        val raw = Outgoing.rfc5322(
            message(subject = "Hi\r\nBcc: someone@evil.example", to = listOf(Address("tess@example.org", "Tess\r\nBcc: someone@evil.example"))),
            date,
        )
        val h = headers(raw)
        assertFalse(h.any { it.startsWith("Bcc") })
        assertTrue("Subject: Hi Bcc: someone@evil.example" in h)
    }

    @Test
    fun `an address with a line break is refused, wherever it came from`() {
        assertFailsWith<IllegalArgumentException> {
            Outgoing.rfc5322(message(to = listOf(Address("tess@example.org\r\nBcc: x@evil.example", null))), date)
        }
    }

    @Test
    fun `an address with a control character or half a letter goes into no header, wherever it came from (#776)`() {
        for (bad in listOf("t\u0000ess@example.org", "te\u0085ss@example.org", "tess@exa\u007fmple.org", "te\u0001ss@example.org", "te\uD83Dss@example.org")) {
            assertFailsWith<IllegalArgumentException>(bad) { Outgoing.rfc5322(message(to = listOf(Address(bad, null))), date) }
            // A draft's field keeps it, and its copy at the provider goes without it.
            assertEquals(listOf("tess@example.com"), Addresses.lenient("tess@example.com, $bad").map { it.email }, bad)
            // So the copy isn't the draft: it is never taken for it, and the draft is kept here (#341).
            assertTrue(Addresses.halfTyped("tess@example.com, $bad"), bad)
        }
    }

    @Test
    fun `words outside ASCII are encoded, and long ones split between characters`() {
        val subject = "Café on Saturday — ☕ and a long, long, long subject line"
        val raw = Outgoing.rfc5322(message(subject = subject, to = listOf(Address("zoe@example.org", "Zoë"))), date)
        val h = headers(raw)
        val subj = h.single { it.startsWith("Subject: ") }.removePrefix("Subject: ")
        assertTrue(subj.split(' ').all { it.startsWith("=?UTF-8?B?") && it.endsWith("?=") && it.length <= 75 })
        assertEquals(subject, Headers.decodeWords(subj))
        assertTrue(h.single { it.startsWith("To: ") }.endsWith(" <zoe@example.org>"))
        assertEquals("Zoë", Headers.addresses(h.single { it.startsWith("To: ") }.removePrefix("To: ")).single().name)
    }

    @Test
    fun `no line is longer than RFC 5322 allows, however long the thread, the subject or the list of people`() {
        val raw = Outgoing.rfc5322(
            message(
                subject = "Ünïcödé ".repeat(120),
                to = (1..60).map { Address("person$it@example.org", "Person Number $it") },
                inReplyTo = "<last@mail.example.org>",
                references = (1..60).map { "<message-$it.1234567890@mail.example.org>" },
            ),
            date,
        )
        assertTrue(raw.split("\r\n").all { it.length <= 998 }, "a line over 998 characters")
        val h = headers(raw)
        assertEquals("Ünïcödé ".repeat(120).trim(), Headers.decodeWords(h.single { it.startsWith("Subject: ") }.removePrefix("Subject: ")).trim())
        assertEquals(60, Headers.addresses(h.single { it.startsWith("To: ") }.removePrefix("To: ")).size)
        assertEquals(61, h.single { it.startsWith("References: ") }.split(' ').size - 1)
    }

    @Test
    fun `no line is longer than RFC 5322 allows with a long Message-ID outside ASCII (#604)`() {
        val raw = Outgoing.rfc5322(message(inReplyTo = "<${"田".repeat(400)}@example.org>", references = listOf("<${"中".repeat(200)}@example.org>")), date)
        assertTrue(raw.split("\r\n").all { it.toByteArray().size <= 998 }, "a line over 998 bytes")
        assertTrue("References: <${"中".repeat(200)}@example.org>" in headers(raw))
    }

    @Test
    fun `no line is longer than RFC 5322 allows with a long plain-ASCII subject, name or Message-ID`() {
        val raw = Outgoing.rfc5322(
            message(
                subject = "plain ".repeat(300),
                to = listOf(Address("tess@example.org", "Tess ".repeat(300))),
                inReplyTo = "<" + "x".repeat(1200) + "@mail.example.org>",
            ),
            date,
        )
        assertTrue(raw.split("\r\n").all { it.length <= 998 }, "a line over 998 characters")
        val h = headers(raw)
        assertEquals("plain ".repeat(300).trim(), Headers.decodeWords(h.single { it.startsWith("Subject: ") }.removePrefix("Subject: ")).trim())
        assertEquals("Tess ".repeat(300).trim(), Headers.addresses(h.single { it.startsWith("To: ") }.removePrefix("To: ")).single().name?.trim())
    }

    @Test
    fun `a quote in a name is escaped`() {
        val raw = Outgoing.rfc5322(message(to = listOf(Address("tess@example.org", "Tess \"TC\" Calder"))), date)
        assertTrue("To: \"Tess \\\"TC\\\" Calder\" <tess@example.org>" in headers(raw))
    }

    @Test
    fun `no one to send to is refused`() {
        assertFailsWith<IllegalArgumentException> { Outgoing.rfc5322(message(to = emptyList()), date) }
    }

    @Test
    fun `a message to Cc alone goes with a Cc and no To, as Apple Mail sends it (#248)`() {
        val h = headers(Outgoing.rfc5322(message(to = emptyList()).copy(cc = listOf(Address("sam@example.org", null))), date))
        assertTrue("Cc: sam@example.org" in h)
        assertFalse(h.any { it.startsWith("To:") })
    }

    @Test
    fun `Bcc is a header for Gmail to send to and take out, and never over SMTP (#254)`() {
        val m = message().copy(bcc = listOf(Address("boss@example.com", "The Boss"), Address("ana@example.com", null)))
        assertTrue("Bcc: \"The Boss\" <boss@example.com>, ana@example.com" in headers(Outgoing.rfc5322(m, date)))
        val smtp = Outgoing.rfc5322(m, date, boundary = "b", bcc = false)
        assertFalse(smtp.contains("Bcc", ignoreCase = true))
        assertFalse(smtp.contains("boss@example.com") || smtp.contains("ana@example.com"))
        // The same bytes but for that header: the copy kept in Sent is what went, with it.
        assertEquals(smtp, Outgoing.rfc5322(m, date, boundary = "b").replace(Regex("Bcc: [^\r]*\r\n(?: [^\r]*\r\n)*"), ""))
        val written = Outgoing.written(m, date, boundary = "b", bcc = false)
        assertFalse(String(written.bytes(), Charsets.UTF_8).contains("Bcc"))
    }

    @Test
    fun `a message to Bcc alone goes with no To or Cc, and its Bcc only where one is written (#254)`() {
        val m = message(to = emptyList()).copy(bcc = listOf(Address("sam@example.org", null)))
        val h = headers(Outgoing.rfc5322(m, date))
        assertTrue("Bcc: sam@example.org" in h)
        assertFalse(h.any { it.startsWith("To:") || it.startsWith("Cc:") })
        assertFalse(headers(Outgoing.rfc5322(m, date, bcc = false)).any { it.startsWith("Bcc") })
        assertFailsWith<IllegalArgumentException> { Outgoing.rfc5322(message(to = emptyList()), date) }
    }

    @Test
    fun `a Bcc address can't carry a header of its own (#254)`() {
        assertFailsWith<IllegalArgumentException> {
            Outgoing.rfc5322(message().copy(bcc = listOf(Address("boss@example.com\r\nX-Evil: 1", null))), date)
        }
    }

    @Test
    fun `raw is the message base64url, for messages send`() {
        val raw = Outgoing.raw(message(), date)
        assertFalse(raw.contains('+') || raw.contains('/') || raw.contains('='))
        assertTrue(String(Base64.getUrlDecoder().decode(raw)).startsWith("From: \"Alex Morgan\" <me@example.com>\r\n"))
    }

    @Test
    fun `the To field as typed`() {
        assertEquals(
            listOf(Address("tess@example.org", "Calder, Tess"), Address("bo@example.net", null), Address("ada@example.org", "Ada")),
            Addresses.parse("\"Calder, Tess\" <tess@example.org>, bo@example.net; Ada <ada@example.org>, , BO@example.net"),
        )
        assertEquals(emptyList(), Addresses.parse("  "))
    }

    @Test
    fun `the To field names what isn't an address`() {
        val e = assertFailsWith<IllegalArgumentException> { Addresses.parse("tess@example.org, Bo Smith") }
        assertEquals("not an email address: Bo Smith", e.message)
        assertFailsWith<IllegalArgumentException> { Addresses.parse("tess@localhost") }
        assertFailsWith<IllegalArgumentException> { Addresses.parse("<tess@example.org\r\nBcc: x@evil.example>") }
    }
}
