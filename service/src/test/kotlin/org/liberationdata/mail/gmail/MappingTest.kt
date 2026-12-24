package org.liberationdata.mail.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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
           {"name":"Reply-To","value":"Bikes <Bikes@Ferri.example>, team@ferri.example"},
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
        // Where Reply and Reply all send in place of the sender (#272); not one of the message's people.
        assertEquals(listOf("bikes@ferri.example", "team@ferri.example"), n.replyToEmails)
        assertTrue(n.hasAttachments == true)
        assertEquals(true, n.fetched)
        assertEquals(4, p.people.size)
    }

    @Test
    fun `mail is proven for its sender only when From can be read one way only`() {
        fun from(from: String) = Mapping.parse(acct, GmailMessage("m1", "t1", listOf("INBOX"), "s", 1, 1, "text/plain", mapOf("from" to from), authResults = "mx.google.com; dmarc=pass header.from=example.net")).node
        for (one in listOf("Jo <jo@example.net>", "=?utf-8?Q?cy=40example.net=2C?= <jo@example.net>", "\"cy@example.net\" <jo@example.net>")) {
            assertEquals("jo@example.net" to "example.net", from(one).let { it.fromEmail to it.dmarcDomain }, one)
        }
        // Shown, though there could be another in it.
        for (unsure in listOf("\"cy@example.net,\" <jo@example.net>", "()\") cy@example.net, \" <jo@example.net>")) assertEquals("jo@example.net" to null, from(unsure).let { it.fromEmail to it.dmarcDomain }, unsure)
        for (several in listOf("cy@example.net, jo@example.net", "cy@example.net, <jo@example.net>")) assertEquals("cy@example.net" to null, from(several).let { it.fromEmail to it.dmarcDomain }, several)
        // One reading, but not of the sender shown.
        assertNull(from("Jo <=?utf-8?Q?jo?=@example.net>").dmarcDomain)
    }

    @Test
    fun `mail is proven only with exactly one From header`() {
        fun message(vararg froms: String) = GmailClient.parseMessage(jacksonObjectMapper().valueToTree(mapOf(
            "id" to "m1", "threadId" to "t1", "labelIds" to listOf("INBOX"), "payload" to mapOf("headers" to
                (listOf("Authentication-Results" to "mx.google.com; dmarc=pass header.from=example.net") + froms.map { "From" to it }).map { (n, v) -> mapOf("name" to n, "value" to v) }),
        )))
        fun proven(vararg froms: String) = Mapping.parse(acct, message(*froms)).node.dmarcDomain
        assertEquals("example.net", proven("Jo <jo@example.net>"))
        assertNull(proven("Jo <jo@example.net>", "Jo <jo@example.net>"))
        assertNull(proven("Jo \"", "\" <jo@example.net>"))
        assertNull(proven())
    }

    @Test
    fun `a message without Reply-To has none`() {
        val n = Mapping.parse(acct, GmailMessage("m1", "t1", listOf("INBOX"), "s", 1, 1, "text/plain", mapOf("from" to "ada@example.org"))).node
        assertEquals(null, n.replyToEmails)
    }

    @Test
    fun `a snippet of a message whose text was HTML is its words, not its markup`() {
        fun snippet(raw: String) = Mapping.parse(acct, GmailClient.parseMessage(jacksonObjectMapper().readTree(
            fixture.replace("\"It&#39;s ready &amp; waiting\"", jacksonObjectMapper().writeValueAsString(raw)),
        ))).node.snippet
        assertEquals("Your parcel is on its way", snippet("&lt;div class=&quot;a-fragment is-locked&quot;&gt;Your parcel is on its way&lt;/div&gt;&lt;div data"))
        // Nothing but markup: none, so the body gives one when it comes.
        assertEquals(null, snippet("&lt;div class=&quot;a-fragment is-locked&quot; data"))
    }

    @Test
    fun `query strings`() {
        assertEquals("?format=metadata&metadataHeaders=From&metadataHeaders=To", GmailClient.query("format" to "metadata", "metadataHeaders" to "From,To", "pageToken" to null))
        assertEquals("", GmailClient.query("pageToken" to null))
    }

    @Test
    fun `the names in To and Cc line up with the addresses, read with the message or again later (#104)`() {
        val to = "\"Park, Kim\" <Kim@Example.com>, bo@example.com, Not an address, KIM@example.com, Team: =?UTF-8?Q?Zo=C3=AB?= <zoe@example.com>, lee@example.com;"
        val m = Mapping.parse("gmail:me@example.com", GmailMessage("m1", "t1", emptyList(), null, 1000, 100, "text/plain", mapOf("to" to to))).node
        assertEquals(listOf("kim@example.com", "bo@example.com", "zoe@example.com", "lee@example.com"), m.toEmails)
        assertEquals(listOf("Park, Kim", "", "Zoë", ""), m.toNames)
        assertEquals(m.toNames, Mapping.names(m.toEmails!!, to))
        assertEquals(emptyList(), m.ccNames)
        assertEquals(listOf("", ""), Mapping.names(listOf("bo@example.com", "gone@example.com"), null))
    }
}
