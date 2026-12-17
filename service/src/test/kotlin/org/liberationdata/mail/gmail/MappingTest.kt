package org.liberationdata.mail.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MappingTest {
    private val acct = Ids.account("Me@Example.com")

    private val fixture = """
        {"id":"18c1","threadId":"18c0","labelIds":["INBOX","UNREAD","CATEGORY_UPDATES"],
         "snippet":"It&#39;s ready &amp; waiting","sizeEstimate":5120,"internalDate":"1797327000000",
         "payload":{"mimeType":"multipart/mixed","headers":[
           {"name":"From","value":"\"Ferri, Marco\" <Marco@Ferri.example>"},
           {"name":"To","value":"me@example.com"},
           {"name":"To","value":"Bo <bo@example.net>"},
           {"name":"Cc","value":"=?UTF-8?Q?J=C3=BCrgen?= <j@example.org>"},
           {"name":"Subject","value":"=?UTF-8?B?QmlrZSDinJM=?="},
           {"name":"Date","value":"Tue, 15 Dec 2026 20:30:00 +1100"}]}}
    """.trimIndent()

    @Test
    fun `a metadata message as the store takes it`() {
        val p = Mapping.parse(acct, GmailClient.parseMessage(jacksonObjectMapper().readTree(fixture)))
        val n = p.node
        assertEquals("gmail:me@example.com", acct)
        assertEquals("gmail:me@example.com:m:18c1", n.id)
        assertEquals("gmail:me@example.com:t:18c0", n.threadId)
        assertEquals(1_797_327_000_000L, n.at)
        assertEquals(1_797_327_000_000L, n.sentAt)
        assertEquals("Bike ✓", n.subject)
        assertEquals("It's ready & waiting", n.snippet)
        assertEquals(listOf("INBOX", "UNREAD", "CATEGORY_UPDATES"), n.labelIds)
        assertEquals("marco@ferri.example", n.fromEmail)
        assertEquals("Ferri, Marco", n.fromName)
        // Two To headers are one list.
        assertEquals(listOf("me@example.com", "bo@example.net"), n.toEmails)
        assertEquals(listOf("j@example.org"), n.ccEmails)
        assertEquals(Address("j@example.org", "Jürgen"), p.cc.single())
        assertTrue(n.hasAttachments == true)
        assertEquals(true, n.fetched)
        assertEquals(4, p.people.size)
    }

    @Test
    fun `snippet entities`() {
        assertEquals("<a> \"b\" 'c' & é", Mapping.unescapeHtml("&lt;a&gt; &quot;b&quot; &#39;c&#39; &amp; &#xe9;"))
        assertEquals("&bogus;", Mapping.unescapeHtml("&bogus;"))
    }

    @Test
    fun `query strings`() {
        assertEquals("?format=metadata&metadataHeaders=From&metadataHeaders=To", GmailClient.query("format" to "metadata", "metadataHeaders" to "From,To", "pageToken" to null))
        assertEquals("", GmailClient.query("pageToken" to null))
    }
}
