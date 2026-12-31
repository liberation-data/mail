package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMultipart
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.gmail.TokenStore
import org.liberationdata.mail.invites.ICalendar
import org.liberationdata.mail.invites.Invites
import org.liberationdata.mail.invites.NewEvent
import org.liberationdata.mail.invites.Organised
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.OutgoingFiles
import org.liberationdata.mail.store.SendNode
import org.liberationdata.mail.sync.ContentFetcher
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Sending from a Microsoft account (#217), each message once, against a made-up Graph: nothing here reaches Microsoft, and no mail is sent. */
class GraphOutboxTest {
    private val ms = FakeMicrosoft()
    private val dir = Files.createTempDirectory("graph-outbox-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val email = ms.email
    private val acct = Ids.account(email, "microsoft")
    private val json = jacksonObjectMapper()

    private class Kept(var node: ObjectNode?) : TokenStore {
        override fun read() = node?.deepCopy()
        override fun write(node: ObjectNode) {
            this.node = node.deepCopy()
        }
        override fun describe() = "the test's token"
    }

    private val token = OAuthToken(
        Kept(json.createObjectNode().put("refresh_token", ms.firstRefreshToken).put("token_uri", "${ms.root}/common/oauth2/v2.0/token").put("client_id", "00000000-0000-0000-0000-000000000001").put("account", email)),
        keepAccess = false,
    )
    private val logged = mutableListOf<String>()
    private val graph = GraphClient(token, base = ms.base, log = { logged += it }, maxAttempts = 2)
    private val files = OutgoingFiles(store, dir)
    private val outcomes = OnceOutbox.Outcomes(store)

    private fun outbox(within: Duration = Duration.ofSeconds(45)): OnceOutbox {
        val inner = GraphOutbox(graph, store, acct, nameFor = { "Ada Lovelace" }, log = { logged += it }, within = within, sentChecks = listOf(Duration.ofMillis(50)), outcomes = outcomes, filesOf = files::forSending)
        return OnceOutbox(inner, inner::findSent, service = "Outlook", outcomes = outcomes)
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        ms.close()
        store.close()
        dir.deleteRecursively()
    }

    private fun sync() = GraphSync(graph, store, email, log = { logged += it }).run()

    private fun hello(sendId: String = "send-id-0123456789", vararg attachments: String) =
        SendRequest(to = "Tess <tess@example.com>", cc = "bob@example.com", subject = "Plans", text = "Hi", html = "<p>Hi</p>", sendId = sendId, attachments = attachments.toList())

    private fun state(sendId: String) = store.sends(sendId).single().state

    @Test
    fun `a message goes as MIME through sendMail, with Mail's Message-ID and send id, and is in Sent Items at once`() {
        sync()
        val sent = outbox().deliver(acct, hello())
        val mime = ms.sent.single()
        assertEquals(Outgoing.messageIdFor("send-id-0123456789", email), mime.getHeader("Message-ID", null))
        assertEquals("send-id-0123456789", mime.getHeader(Outgoing.SEND_ID, null))
        assertEquals(InternetAddress("Ada Lovelace <$email>"), mime.from.single())
        assertEquals(listOf("tess@example.com", "bob@example.com"), mime.allRecipients.map { (it as InternetAddress).address })
        assertEquals("Plans", mime.subject)
        // Graph's own copy, found in Sent Items by its Message-ID and stored, under its id.
        assertEquals("sent1", sent.id)
        assertFalse(sent.already)
        val held = store.held(acct).single { it.providerId == "sent1" }
        assertEquals(setOf(Gmail.SENT), held.labelIds)
        assertEquals(SendNode.FILED, state("send-id-0123456789"))
        // Sent again (a second click, the page loaded again): it isn't sent twice.
        val again = outbox().deliver(acct, hello())
        assertTrue(again.already)
        assertEquals(1, ms.sent.size)
        assertEquals(1, ms.requests.count { it == "POST /me/sendMail" })
    }

    @Test
    fun `a message whose account is signed out of as it goes is not stored again (#184)`() {
        sync()
        store.arriving = { if ("POST /me/sendMail" in ms.requests && store.account(acct) != null) store.removeAccount(acct) }
        // It went, and is told so.
        assertFalse(outbox().deliver(acct, hello()).already)
        store.arriving = null
        assertEquals(1, ms.sent.size)
        assertNull(store.account(acct))
        assertEquals(emptyList(), store.held(acct))
    }

    private fun people(n: com.fasterxml.jackson.databind.JsonNode, field: String) = n.path(field).map { it.path("emailAddress").path("address").asText() }

    @Test
    fun `a message with Bcc goes as fields, its people in bccRecipients alone, once, and is in Sent Items (#255)`() {
        ms.deliver(FakeMicrosoft.Msg("m1", "F-INBOX", "Lunch", Instant.parse("2026-12-01T00:00:00Z"), conversation = "c-lunch", headers = listOf("References" to "<m0@example.com>")))
        sync()
        val file = files.keep("Zoë’s plan.pdf", "%PDF-1.7 made up".byteInputStream())
        val request = hello("send-id-0123456789", file.id).copy(html = "<p>Hi “Zoë”</p>", bcc = "Boss <boss@example.com>, eve@example.org", inReplyTo = Ids.message(acct, "m1"))
        assertEquals("sentf1", outbox().deliver(acct, request).id)
        assertTrue(ms.sent.isEmpty(), "not as MIME")
        val m = ms.sentFields.single()
        assertEquals(listOf("tess@example.com"), people(m, "toRecipients"))
        assertEquals(listOf("bob@example.com"), people(m, "ccRecipients"))
        assertEquals(listOf("boss@example.com", "eve@example.org"), people(m, "bccRecipients"))
        // Nowhere anyone else could read them.
        assertFalse("boss@" in (m.deepCopy<ObjectNode>().apply { remove("bccRecipients") }).toString())
        assertEquals("Plans", m.path("subject").asText())
        assertEquals("HTML" to "<p>Hi “Zoë”</p>", m.path("body").path("contentType").asText() to m.path("body").path("content").asText())
        assertEquals(Outgoing.messageIdFor("send-id-0123456789", email), m.path("internetMessageId").asText())
        assertEquals(listOf(Outgoing.SEND_ID to "send-id-0123456789"), m.path("internetMessageHeaders").map { it.path("name").asText() to it.path("value").asText() })
        assertEquals(listOf("<m1@example.com>", "<m0@example.com> <m1@example.com>"), m.path("singleValueExtendedProperties").map { it.path("value").asText() })
        val sentFile = m.path("attachments").single()
        assertEquals(listOf("#microsoft.graph.fileAttachment", "Zoë’s plan.pdf", "application/pdf"), listOf("@odata.type", "name", "contentType").map { sentFile.path(it).asText() })
        assertEquals("%PDF-1.7 made up", String(sentFile.path("contentBytes").binaryValue()))
        assertEquals(SendNode.FILED, state("send-id-0123456789"))
        val (answered, reply) = listOf("m1", "sentf1").map { store.messages(listOf(Ids.message(acct, it))).single() }
        assertEquals(answered.threadId, reply.threadId)
        assertEquals("m1@example.com", reply.inReplyTo)
        assertTrue(outbox().deliver(acct, request).already)
        assertEquals(1, ms.sentFields.size)
        // Bcc emptied (commas alone are no one), it goes as MIME.
        outbox().deliver(acct, hello("send-id-1111111111").copy(bcc = " , "))
        assertNull(ms.sent.single().getHeader("Bcc"))
    }

    @Test
    fun `a message to Bcc alone goes, and one whose answer was lost is found by its send id, not sent again (#255)`() {
        sync()
        ms.rewriteMessageId = true
        ms.fail = FakeMicrosoft.Fail.DROP
        ms.failOnly = "/sendMail"
        ms.failWrites.set(1)
        val request = hello().copy(to = "", cc = null, bcc = "boss@example.com")
        assertFailsWith<SendUncertainException> { outbox().deliver(acct, request) }
        assertTrue(outbox().deliver(acct, request.copy(retry = true)).already)
        assertEquals(listOf("boss@example.com"), people(ms.sentFields.single(), "bccRecipients"))
    }

    @Test
    fun `with Bcc, a 401 and a 429 send once, a 5xx may have gone and is found, and one lost on its way is asked about (#255)`() {
        sync()
        // Every send asked for, the one refused for its expired access token too.
        fun sends() = (ms.requests + ms.refusedRequests).count { it == "POST /me/sendMail" }
        fun bcc(sendId: String) = hello(sendId).copy(bcc = "boss@example.com")
        ms.expireAccess()
        outbox().deliver(acct, bcc("send-id-bcc-401"))
        assertEquals(1 to 2, ms.sentFields.size to sends())
        assertEquals(1, ms.refusedRequests.count { it == "POST /me/sendMail" })

        ms.failOnly = "/sendMail"
        ms.fail = FakeMicrosoft.Fail.THROTTLE
        ms.retryAfter = "1"
        ms.failWrites.set(1)
        outbox().deliver(acct, bcc("send-id-bcc-429"))
        assertEquals(2 to 4, ms.sentFields.size to sends())

        ms.fail = FakeMicrosoft.Fail.ERROR
        ms.failWrites.set(1)
        assertFailsWith<SendUncertainException> { outbox().deliver(acct, bcc("send-id-bcc-500")) }
        assertEquals(SendNode.LEFT, state("send-id-bcc-500"))
        assertTrue(outbox().deliver(acct, bcc("send-id-bcc-500").copy(retry = true)).already)
        assertEquals(3 to 5, ms.sentFields.size to sends())

        ms.fail = FakeMicrosoft.Fail.LOST
        ms.failWrites.set(1)
        assertFailsWith<SendUncertainException> { outbox().deliver(acct, bcc("send-id-bcc-lost")) }
        assertTrue(assertFailsWith<SendUncertainException> { outbox().deliver(acct, bcc("send-id-bcc-lost").copy(retry = true)) }.looked)
        assertEquals(3 to 6, ms.sentFields.size to sends())
        outbox().deliver(acct, bcc("send-id-bcc-lost").copy(retry = true, anyway = true))
        assertEquals(4 to 7, ms.sentFields.size to sends())
        assertTrue(ms.sent.isEmpty(), "never as MIME")
    }

    @Test
    fun `an address that can't be given to Outlook as typed is refused before anything goes, and the message goes once it is put right (#255)`() {
        sync()
        // Reading the message back drops the control character: it would go to another address than the one typed.
        for (typed in listOf(hello().copy(bcc = "eve@example.org, \u0001boss@example.com"), hello().copy(to = "\u0001tess@example.com", bcc = "boss@example.com"),
            // With no Bcc, as MIME: the same (#776).
            hello().copy(to = "te\u0085ss@example.com"), hello().copy(to = "t\u0000ess@example.com"), hello().copy(to = "te\uD83Dss@example.com"))) {
            val e = assertFailsWith<SendRefusedException> { outbox().deliver(acct, typed) }
            assertEquals(GraphOutbox.NOT_AS_TYPED, e.message)
            assertEquals(SendNode.BEGUN, state("send-id-0123456789"))
        }
        assertEquals(0, ms.requests.count { it == "POST /me/sendMail" })
        assertFalse(outbox().deliver(acct, hello().copy(bcc = "boss@example.com")).already)
        assertEquals(listOf("boss@example.com"), people(ms.sentFields.single(), "bccRecipients"))
    }

    @Test
    fun `files up to the limit go with Bcc, to a hundred people whose names hold commas (#255)`() {
        sync()
        val bytes = kotlin.random.Random(5).nextBytes(GraphOutbox.FILES_LIMIT.toInt())
        val file = files.keep("at the limit.bin", bytes.inputStream()).id
        val bcc = (1..100).joinToString("; ") { "\"Person, Zoë $it\" <person$it@example.com>" }
        outbox().deliver(acct, hello("send-id-bcc-limit", file).copy(bcc = bcc))
        val m = ms.sentFields.single()
        assertEquals((1..100).map { "person$it@example.com" to "Person, Zoë $it" },
            m.path("bccRecipients").map { it.path("emailAddress").path("address").asText() to it.path("emailAddress").path("name").asText() })
        assertTrue(bytes.contentEquals(m.path("attachments").single().path("contentBytes").binaryValue()))
    }

    @Test
    fun `a message with Bcc too long as fields is refused before anything goes (#255)`() {
        sync()
        // Each quote is two characters in JSON: within the limit as MIME, over it so.
        val e = assertFailsWith<SendRefusedException> { outbox().deliver(acct, hello().copy(html = "\"".repeat(2_100_000), bcc = "boss@example.com")) }
        assertTrue("nothing was sent" in e.message!!)
        assertTrue("can send 3.8 MB at most" in e.message!!, e.message)
        assertEquals(0, ms.requests.count { it == "POST /me/sendMail" })
    }

    @Test
    fun `a message with Bcc goes as fields as it was written - any address To takes, names and a long subject in any script, no words (#255)`() {
        sync()
        val subject = "Zoë’s \"plans\" 計画 🎉 ".repeat(30).trim()
        outbox().deliver(acct, hello().copy(
            to = "\"Müller, \\\"Zoë\\\" 🎉\" <zoë@exämple.org>, a..b@example.com", cc = "bob@example.com", bcc = "dot.@example.net, bob@example.com",
            subject = subject, text = "", html = "",
        ))
        val m = ms.sentFields.single()
        assertEquals(listOf("zoë@exämple.org", "a..b@example.com"), people(m, "toRecipients"))
        assertEquals("Müller, \"Zoë\" 🎉", m.path("toRecipients")[0].path("emailAddress").path("name").asText())
        assertEquals(listOf("bob@example.com"), people(m, "ccRecipients"))
        assertEquals(listOf("dot.@example.net", "bob@example.com"), people(m, "bccRecipients"))
        assertEquals(subject, m.path("subject").asText())
        assertEquals("", m.path("body").path("content").asText("none"))
    }

    @Test
    fun `files of every kind go with Bcc whole and in order, an HTML one never taken for the body (#255)`() {
        sync()
        val given = listOf(
            Triple("page.html", "<p>Not the body</p>".toByteArray(), "text/html"),
            Triple("latin.txt", byteArrayOf(0x5a, 0x6f, 0xeb.toByte(), 0x0a), "application/octet-stream"),
            Triple("kept.eml", "Subject: Kept\r\n\r\nHello\r\n".toByteArray(), "application/octet-stream"),
            Triple("empty.txt", ByteArray(0), "text/plain"),
            Triple("odd \"name\"; =?a?= 計画.bin", kotlin.random.Random(4).nextBytes(5000), "application/octet-stream"),
        )
        val ids = given.map { (name, bytes) -> files.keep(name, bytes.inputStream()).id }
        outbox().deliver(acct, hello("send-id-0123456789", *ids.toTypedArray()).copy(html = "", bcc = "boss@example.com"))
        val m = ms.sentFields.single()
        assertEquals("", m.path("body").path("content").asText("none"))
        val sent = m.path("attachments").toList()
        assertEquals(given.map { it.first to it.third }, sent.map { it.path("name").asText() to it.path("contentType").asText() })
        given.zip(sent).forEach { (g, s) -> assertTrue(g.second.contentEquals(s.path("contentBytes").binaryValue()), g.first) }
    }

    @Test
    fun `a reply keeps its threading - In-Reply-To and References from the message as Graph holds it - and joins its conversation`() {
        ms.deliver(FakeMicrosoft.Msg("m1", "F-INBOX", "Lunch", Instant.parse("2026-12-01T00:00:00Z"), conversation = "c-lunch", headers = listOf("References" to "<m0@example.com>")))
        sync()
        val answered = store.messages(listOf(Ids.message(acct, "m1"))).single()
        outbox().deliver(acct, hello().copy(subject = "Re: Lunch", inReplyTo = answered.id))
        val mime = ms.sent.single()
        assertEquals("<m1@example.com>", mime.getHeader("In-Reply-To", null))
        assertEquals(listOf("m0@example.com", "m1@example.com"), mime.getHeader("References", " ").split(Regex("\\s+")).map { it.removePrefix("<").removeSuffix(">") })
        // Graph put it in the conversation; the store has it in the same thread at once, and after a sync.
        assertEquals("c-lunch", ms.messages.getValue("sent1").conversation)
        val reply = store.messages(listOf(Ids.message(acct, "sent1"))).single()
        assertEquals(answered.threadId, reply.threadId)
        assertEquals("m1@example.com", reply.inReplyTo)
        sync()
        assertEquals(answered.threadId, store.messages(listOf(Ids.message(acct, "sent1"))).single().threadId)
    }

    @Test
    fun `a send that times out after Graph took it may have gone, and its retry finds it in Sent Items and doesn't send it again`() {
        sync()
        ms.fail = FakeMicrosoft.Fail.SLOW
        ms.failOnly = "/sendMail"
        ms.slowMillis = 6_000
        ms.failWrites.set(1)
        val e = assertFailsWith<SendUncertainException> { outbox(within = Duration.ofSeconds(3)).deliver(acct, hello()) }
        assertFalse(e.looked)
        assertEquals(1, ms.sent.size)
        assertEquals(SendNode.LEFT, state("send-id-0123456789"))
        // Asked again (the Outbox's own retry): looked for first, found, and told as gone.
        val again = outbox().deliver(acct, hello().copy(retry = true))
        assertTrue(again.already)
        assertEquals("sent1", again.id)
        assertEquals(1, ms.sent.size)
        assertEquals(1, ms.requests.count { it == "POST /me/sendMail" })
        assertEquals(SendNode.FILED, state("send-id-0123456789"))
    }

    @Test
    fun `a connection lost after Graph took it, its Message-ID changed there, is found by its send id`() {
        sync()
        ms.rewriteMessageId = true
        ms.fail = FakeMicrosoft.Fail.DROP
        ms.failOnly = "/sendMail"
        ms.failWrites.set(1)
        assertFailsWith<SendUncertainException> { outbox().deliver(acct, hello()) }
        val again = outbox().deliver(acct, hello().copy(retry = true))
        assertTrue(again.already)
        assertEquals(1, ms.sent.size)
        // Its X-Send-ID read from the headers of Sent Items' newest.
        assertTrue(ms.requests.any { it == "GET /me/mailFolders/sentitems/messages" })
    }

    @Test
    fun `one whose answer was lost and isn't found is asked about, and sent again only when the person says so`() {
        sync()
        // Lost on its way: Graph never had it, but Mail can't know that.
        ms.fail = FakeMicrosoft.Fail.LOST
        ms.failOnly = "/sendMail"
        ms.failWrites.set(1)
        assertFailsWith<SendUncertainException> { outbox().deliver(acct, hello()) }
        assertEquals(0, ms.sent.size)
        val asked = assertFailsWith<SendUncertainException> { outbox().deliver(acct, hello().copy(retry = true)) }
        assertTrue(asked.looked)
        assertEquals(0, ms.sent.size)
        outbox().deliver(acct, hello().copy(retry = true, anyway = true))
        assertEquals(1, ms.sent.size)
    }

    @Test
    fun `a 5xx on sendMail may have gone and isn't tried again, and a retry whose look fails stays uncertain, never sent`() {
        sync()
        ms.fail = FakeMicrosoft.Fail.ERROR
        ms.failOnly = "/sendMail"
        ms.failWrites.set(1)
        assertFailsWith<SendUncertainException> { outbox().deliver(acct, hello()) }
        assertEquals(1, ms.requests.count { it == "POST /me/sendMail" })
        assertEquals(SendNode.LEFT, state("send-id-0123456789"))
        // Outlook can't be asked: that says nothing about whether it went.
        ms.offline()
        val asked = assertFailsWith<SendUncertainException> { outbox().deliver(acct, hello().copy(retry = true)) }
        assertTrue("couldn't be asked" in asked.message.orEmpty(), asked.message)
        assertEquals(SendNode.LEFT, state("send-id-0123456789"))
        ms.online()
        graph.retryNow()
        assertTrue(outbox().deliver(acct, hello().copy(retry = true)).already)
        assertEquals(1, ms.sent.size)
        assertEquals(1, ms.requests.count { it == "POST /me/sendMail" })
    }

    @Test
    fun `a 401 on sendMail renews the sign-in once and sends once`() {
        sync()
        ms.expireAccess()
        outbox().deliver(acct, hello())
        assertEquals(1, ms.sent.size)
        // Refused once for the old access token, then taken once with the new.
        assertEquals(1, ms.refusedRequests.count { it == "POST /me/sendMail" })
        assertEquals(1, ms.requests.count { it == "POST /me/sendMail" })
    }

    @Test
    fun `a message over the MIME limit with files under theirs is refused before anything goes`() {
        sync()
        val file = files.keep("at the limit.bin", kotlin.random.Random(3).nextBytes(GraphOutbox.FILES_LIMIT.toInt()).inputStream()).id
        val long = "<p>${"words ".repeat(20_000)}</p>"
        val e = assertFailsWith<SendRefusedException> { outbox().deliver(acct, hello("send-id-long-body-0001", file).copy(html = long, text = long)) }
        assertTrue("Make it shorter or remove a file" in e.message.orEmpty(), e.message)
        assertEquals(0, ms.requests.count { it == "POST /me/sendMail" })
    }

    @Test
    fun `a send Graph refuses says what to do, sent nothing, and goes when tried again`() {
        sync()
        ms.refuseSend = 403 to "ErrorSendAsDenied"
        val e = assertFailsWith<SendRefusedException> { outbox().deliver(acct, hello()) }
        assertTrue("Sign in to it again in Settings › Accounts" in e.message.orEmpty())
        assertEquals(SendNode.BEGUN, state("send-id-0123456789"))
        ms.refuseSend = 400 to "ErrorInvalidRecipients"
        val bad = assertFailsWith<SendRefusedException> { outbox().deliver(acct, hello()) }
        assertTrue("Check them" in bad.message.orEmpty())
        ms.refuseSend = 403 to "ErrorSubmissionQuotaExceeded"
        assertFailsWith<NotSentException> { outbox().deliver(acct, hello()) }
        assertEquals(0, ms.sent.size)
        ms.refuseSend = null
        outbox().deliver(acct, hello())
        assertEquals(1, ms.sent.size)
    }

    @Test
    fun `a 429 on sendMail is waited out and sent once, and offline nothing is sent`() {
        sync()
        ms.fail = FakeMicrosoft.Fail.THROTTLE
        ms.failOnly = "/sendMail"
        ms.retryAfter = "1"
        ms.failWrites.set(1)
        outbox().deliver(acct, hello())
        assertEquals(1, ms.sent.size)
        assertEquals(2, ms.requests.count { it == "POST /me/sendMail" })

        ms.offline()
        val e = assertFailsWith<NotSentException> { outbox().deliver(acct, hello("send-id-offline-000")) }
        assertTrue("Nothing was sent" in e.message.orEmpty())
        assertEquals(SendNode.BEGUN, state("send-id-offline-000"))
        ms.online()
        graph.retryNow()
        outbox().deliver(acct, hello("send-id-offline-000"))
        assertEquals(2, ms.sent.size)
    }

    @Test
    fun `files up to the limit go, and over it nothing is sent and the words say what to do`() {
        sync()
        val limit = GraphOutbox.FILES_LIMIT
        assertTrue(limit in 2_000_000L..2_300_000L, "about 2.1 MB: $limit")
        assertEquals(limit, outbox().filesLimit(acct))
        val at = kotlin.random.Random(1).nextBytes(limit.toInt())
        val fits = files.keep("at the limit.bin", at.inputStream()).id
        outbox().deliver(acct, hello("send-id-at-the-limit", fits))
        val mime = ms.sent.single()
        val part = (mime.content as MimeMultipart).getBodyPart(1)
        assertEquals("at the limit.bin", part.fileName)
        assertTrue(at.contentEquals(part.inputStream.readAllBytes()))

        val over = files.keep("over.bin", kotlin.random.Random(2).nextBytes(limit.toInt() + 1).inputStream()).id
        val e = assertFailsWith<SendRefusedException> { outbox().deliver(acct, hello("send-id-over-the-limit", over)) }
        assertTrue("Remove one, or send it from Outlook" in e.message.orEmpty())
        assertEquals(1, ms.sent.size)
        assertEquals(1, ms.requests.count { it == "POST /me/sendMail" })
        assertNotNull(store.sends("send-id-over-the-limit").singleOrNull()?.takeIf { it.state == SendNode.BEGUN })
    }

    @Test
    fun `an answer to an invitation goes with its calendar part, text-calendar method=REPLY, as Graph takes the MIME`() {
        sync()
        val calendar = "BEGIN:VCALENDAR\r\nMETHOD:REPLY\r\nEND:VCALENDAR\r\n"
        outbox().deliver(acct, hello("send-id-invite-reply").copy(calendar = calendar))
        val mime = ms.sent.single()
        val alternative = mime.content as MimeMultipart
        assertTrue(mime.contentType.startsWith("multipart/alternative"), mime.contentType)
        val part = (0 until alternative.count).map(alternative::getBodyPart).single { it.isMimeType("text/calendar") }
        assertTrue("method=REPLY" in part.contentType, part.contentType)
        assertEquals(calendar, part.inputStream.readAllBytes().toString(Charsets.UTF_8))
        assertEquals(1, ms.requests.count { it == "POST /me/sendMail" })
    }

    @Test
    fun `a new invitation goes once, multipart-mixed with its REQUEST and invite ics, and its Sent copy and a guest's reply link to the event kept`() {
        sync()
        val organised = Organised(store, fileOf = { null }, here = { ZoneId.of("UTC") })
        val asked = SendRequest(to = "Tess <tess@example.com>", subject = "", text = "", html = "", sendId = "send-id-invite-new", account = email,
            event = NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "Australia/Sydney"))
        val plan = organised.plan(asked, asked.event!!, acct, "Ada Lovelace", setOf(email))
        val (request, kept) = plan.send to plan.event
        val sent = outbox().deliver(acct, request)
        // Asked again (the answer lost): found, not sent twice.
        assertTrue(outbox().deliver(acct, request.copy(retry = true)).already)
        assertEquals(1, ms.requests.count { it == "POST /me/sendMail" })
        val mime = ms.sent.single()
        assertTrue(mime.isMimeType("multipart/mixed"), mime.contentType)
        val mixed = mime.content as MimeMultipart
        val alternative = mixed.getBodyPart(0).content as MimeMultipart
        val part = (0 until alternative.count).map(alternative::getBodyPart).single { it.isMimeType("text/calendar") }
        assertTrue("method=REQUEST" in part.contentType, part.contentType)
        assertEquals(request.calendar, part.inputStream.readAllBytes().toString(Charsets.UTF_8))
        val ics = mixed.getBodyPart(1)
        assertEquals("invite.ics", ics.fileName)
        assertEquals(request.calendar, ics.inputStream.readAllBytes().toString(Charsets.UTF_8))
        store.saveOrganisedEvent(kept)

        // Its copy in Sent Items, brought by the sync and its files by Graph's MIME, is known for the event kept, by its UID.
        val tess = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nMETHOD:REPLY\r\nBEGIN:VEVENT\r\nUID:${kept.uid}\r\nSEQUENCE:0\r\nDTSTAMP:20261221T100000Z\r\n" +
            "ORGANIZER:mailto:$email\r\nATTENDEE;PARTSTAT=ACCEPTED:mailto:tess@example.com\r\nSUMMARY:Planning\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        ms.deliver(FakeMicrosoft.Msg("r1", "F-INBOX", "Accepted: Planning", Instant.now(), hasAttachments = true, mime = (
            "From: Tess <tess@example.com>\r\nTo: $email\r\nSubject: Accepted: Planning\r\nMIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=\"b\"\r\n\r\n" +
                "--b\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nYes\r\n--b\r\nContent-Type: text/calendar; method=REPLY; charset=UTF-8\r\n" +
                "Content-Disposition: attachment; filename=\"invite.ics\"\r\n\r\n$tess--b--\r\n").toByteArray()))
        sync()
        val data = ContentFiles(dir.resolve("data"))
        ContentFetcher(GraphContent(graph), store, data, null, concurrency = 1, log = {}).use { content ->
            val copy = Ids.message(acct, sent.id)
            content.bodiesNow(listOf(copy, Ids.message(acct, "r1")))
            val invites = Invites(store, fileOf = { a -> a.localPath?.let(data::file) ?: content.fileNow(a.id)?.second }, addresses = { setOf(email) })
            val banner = assertNotNull(invites.json(copy))
            assertEquals(kept.id, banner.organised)
            assertEquals(listOf("accepted"), banner.guestAnswers?.map { it.answer })
            assertEquals("reply", invites.json(Ids.message(acct, "r1"))?.method)
        }
    }
}
