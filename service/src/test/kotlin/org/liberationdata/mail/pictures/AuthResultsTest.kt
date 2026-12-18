package org.liberationdata.mail.pictures

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** DMARC from the receiving provider's own Authentication-Results, read strictly. */
class AuthResultsTest {
    private val gmail = """mx.google.com;
       dkim=pass header.i=@example.com header.s=s1 header.b=AbC1;
       spf=pass (google.com: domain of bounce@mail.example.com designates 192.0.2.1 as permitted sender) smtp.mailfrom=bounce@mail.example.com;
       dmarc=pass (p=REJECT sp=REJECT dis=NONE) header.from=example.com"""

    private fun pass(header: String?, from: String? = "news@example.com", id: String = AuthResults.GMAIL) = AuthResults.dmarcPass(header, id, from)

    @Test
    fun `Gmail's pass for the From domain is the From domain`() {
        assertEquals("example.com", pass(gmail))
        assertEquals("example.com", pass(gmail, from = "News@EXAMPLE.com"))
        // Version after the authserv-id, space around '=', the domain's case and a trailing dot: all as RFC 8601 allows.
        assertEquals("example.com", pass("mx.google.com 1; dmarc = pass header.from = Example.COM."))
    }

    @Test
    fun `anything but one plain pass for the From domain is no pass`() {
        for (h in listOf(
            gmail.replace("dmarc=pass", "dmarc=fail"),
            gmail.replace("dmarc=pass", "dmarc=bestguesspass"),
            gmail.replace("dmarc=pass", "dmarc=none"),
            // Someone else's server, or no authserv-id.
            gmail.replace("mx.google.com", "mx.example.net"),
            "dmarc=pass header.from=example.com",
            // A pass for another domain (the sender's own, say, under a lookalike From).
            gmail.replace("header.from=example.com", "header.from=example.org"),
            gmail.replace("header.from=example.com", "header.from=mail.example.com"),
            // No header.from at all, or two of them.
            "mx.google.com; dmarc=pass",
            "mx.google.com; dmarc=pass header.from=example.com header.from=example.org",
            // Two dmarc results: ambiguous, so neither.
            "mx.google.com; dmarc=pass header.from=example.com; dmarc=fail header.from=example.com",
            // A pass written only in a comment.
            "mx.google.com; dmarc=fail (dmarc=pass header.from=example.com) header.from=example.com",
            "mx.google.com; spf=pass (; dmarc=pass header.from=example.com)",
            // Damaged: a comment that never closes, or one closed too often.
            "mx.google.com; dmarc=pass (p=REJECT header.from=example.com",
            "mx.google.com; dmarc=pass) header.from=example.com",
            "",
        )) assertNull(pass(h), h)
        assertNull(pass(null))
        assertNull(pass(gmail, from = null))
        assertNull(pass(gmail, from = "news@sub.example.com"))
        assertNull(pass(gmail, from = "not-an-address"))
        assertNull(pass("mx.google.com; dmarc=pass header.from=example.com", "x@example.com", id = "mx.example.net"))
    }

    @Test
    fun `a quoted semicolon doesn't split a result`() {
        assertEquals("example.com", pass("""mx.google.com; dkim=pass header.b="a;dmarc=fail"; dmarc=pass header.from=example.com"""))
    }

    @Test
    fun `only the topmost header Gmail gives is read, not one the sender put lower down`() {
        val n = jacksonObjectMapper().readTree(
            """{"id":"m1","threadId":"t1","labelIds":["INBOX"],"payload":{"mimeType":"text/plain","headers":[
              {"name":"Authentication-Results","value":"mx.google.com; dmarc=fail (p=NONE) header.from=example.com"},
              {"name":"From","value":"Bank <alerts@example.com>"},
              {"name":"Authentication-Results","value":"mx.google.com; dmarc=pass header.from=example.com"}
            ]}}""",
        )
        val m = GmailClient.parseMessage(n)
        assertEquals("mx.google.com; dmarc=fail (p=NONE) header.from=example.com", m.authResults)
        assertNull(Mapping.parse(Ids.account("me@example.org"), m).node.dmarcDomain)
        // The same with Gmail's pass on top.
        val ok = GmailClient.parseMessage(jacksonObjectMapper().readTree(
            """{"id":"m1","threadId":"t1","labelIds":["INBOX"],"payload":{"headers":[
              {"name":"Authentication-Results","value":"mx.google.com; dmarc=pass header.from=example.com"},
              {"name":"From","value":"Bank <alerts@example.com>"}
            ]}}""",
        ))
        assertEquals("example.com", Mapping.parse(Ids.account("me@example.org"), ok).node.dmarcDomain)
    }

    @Test
    fun `mail the user sent, and IMAP mail, have no pass`() {
        fun gm(labels: List<String>) = GmailMessage("m1", "t1", labels, "s", 1, 1, "text/plain", mapOf("from" to "a@example.com"), authResults = "mx.google.com; dmarc=pass header.from=example.com")
        assertEquals("example.com", Mapping.parse(Ids.account("me@example.org"), gm(listOf("INBOX"))).node.dmarcDomain)
        assertNull(Mapping.parse(Ids.account("me@example.org"), gm(listOf("SENT"))).node.dmarcDomain)
        assertNull(Mapping.parse(Ids.account("me@example.org"), gm(listOf("DRAFT"))).node.dmarcDomain)
        assertNull(Mapping.parse(Ids.account("me@example.org", "imap"), gm(listOf("INBOX"))).node.dmarcDomain)
    }

    @Test
    fun `domains are checked`() {
        assertEquals("example.com", Domains.check("Example.COM."))
        assertEquals("xn--bcher-kva.example", Domains.check("bücher.example"))
        for (bad in listOf("localhost", "192.0.2.1", "-a.example", "a..example", "a_b.example", "a b.example", "x".repeat(64) + ".example", "")) assertNull(Domains.check(bad), bad)
    }
}
