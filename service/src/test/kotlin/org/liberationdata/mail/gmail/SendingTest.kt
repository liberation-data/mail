package org.liberationdata.mail.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.MailStore
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val ID = "0b5b1a52-6c6e-4c1f"

/** Sending through a made-up Gmail on localhost, which records every request. */
class SendingTest {
    private val json = jacksonObjectMapper()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val dir = Files.createTempDirectory("sending-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val other = Ids.account("someone@example.com")
    /** "METHOD /path" for every request. */
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val sends = Collections.synchronizedList(mutableListOf<Map<String, Any?>>())
    /** The statuses messages.send answers with, in turn; 200 once they run out. */
    private val sendAnswers = Collections.synchronizedList(mutableListOf<Int>())
    private val woken = AtomicInteger()
    private val sent = MadeUpSent()
    /** What a successful messages.send answers, when not Gmail's usual JSON. */
    @Volatile private var sentBody: String? = null
    /** How long the made-up Gmail takes to answer a read of the answered message. */
    @Volatile private var readDelayMillis = 0L
    /** Reads of the answered message the made-up Gmail turns away for the rate, asking for a minute (Retry-After). */
    private val readRefusals = AtomicInteger()
    /** Told when the made-up Gmail is asked for the send-as name (the last read before a new message goes). */
    @Volatile private var onSendAs: () -> Unit = {}

    /** What the made-up Google answers a refresh with: never a token. */
    @Volatile private var tokenError = "invalid_grant"

    init {
        server.createContext("/gmail") { ex -> ex.use { handle(it) } }
        server.createContext("/refresh") { ex ->
            val bytes = """{"error":"$tokenError"}""".toByteArray()
            ex.sendResponseHeaders(if (tokenError == "invalid_grant") 400 else 503, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "someone@example.com"))
        fun gm(account: String, id: String) = GmailMessage(id, "gt1", listOf("INBOX"), "s", 1000, 100, "text/plain", mapOf("from" to "Tess <tess@example.org>", "to" to "me@example.com", "subject" to "Saturday"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm(acct, "gm1"))))
        store.saveFetched(other, listOf(Mapping.parse(other, gm(other, "gm9"))))
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        store.close()
    }

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path.removePrefix("/gmail")
        requests += "${ex.requestMethod} $path"
        if (path == "/messages/gm1" && readRefusals.getAndUpdate { maxOf(0, it - 1) } > 0) {
            val bytes = """{"error":{"code":429,"message":"Too many","errors":[{"reason":"rateLimitExceeded"}]}}""".toByteArray()
            ex.responseHeaders.add("Retry-After", "60")
            ex.sendResponseHeaders(429, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            return
        }
        val (status, body) = when ("${ex.requestMethod} $path") {
            "GET /messages" -> 200 to sent.answer(path, ex.requestURI.rawQuery)!!
            "GET /settings/sendAs" -> onSendAs().let { 200 } to mapOf("sendAs" to listOf(
                mapOf("sendAsEmail" to "alias@example.com", "displayName" to "Alias"),
                mapOf("sendAsEmail" to "me@example.com", "displayName" to "Alex Morgan", "isPrimary" to true),
            ))
            "GET /messages/gm1" -> Thread.sleep(readDelayMillis).let { 200 } to mapOf("id" to "gm1", "threadId" to "gt1", "payload" to mapOf("headers" to listOf(
                mapOf("name" to "Message-ID", "value" to "<c@mail.example.org>"),
                mapOf("name" to "References", "value" to "<a@x.example>\r\n <b@x.example>"),
            )))
            "POST /messages/send" -> {
                sends += json.readValue<Map<String, Any?>>(ex.requestBody.readAllBytes())
                val status = if (sendAnswers.isEmpty()) 200 else sendAnswers.removeAt(0)
                if (status == 200) sent.send("sent${sends.size}", sentMessage(sends.size - 1))
                status to if (status == 200) mapOf("id" to "sent1", "threadId" to "gt1") else mapOf("error" to mapOf("code" to status))
            }
            else -> (if (ex.requestMethod == "GET") sent.answer(path, ex.requestURI.rawQuery) else null)?.let { 200 to it } ?: (404 to mapOf("error" to "no"))
        }
        val bytes = if (path == "/messages/send" && status == 200 && sentBody != null) sentBody!!.toByteArray() else json.writeValueAsBytes(body)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun outbox(within: java.time.Duration = java.time.Duration.ofSeconds(45), expiry: String = "2999-01-01T00:00:00Z"): GmailOutbox {
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:${server.address.port}/refresh","client_id":"c","client_secret":"s","expiry":"$expiry"}""")
        val gmail = GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
        return GmailOutbox(gmail, store, sent = { woken.incrementAndGet() }, within = within)
    }

    /** Looks for the message sent as [ID], tried since [since]. */
    private fun look(since: Long = System.currentTimeMillis()) = outbox().findSent(acct, reply().copy(sendId = ID), since)

    private fun sentMessage(i: Int = 0) = String(Base64.getUrlDecoder().decode(sends[i]["raw"] as String))

    private fun reply() = SendRequest(
        to = "Tess Calder <tess@example.org>",
        subject = "Re: Saturday",
        text = "Yes!",
        html = "<p>Yes!</p>",
        inReplyTo = Ids.message(acct, "gm1"),
    )

    @Test
    fun `a reply goes in the thread, answering the message by its Message-ID, from the account's name`() {
        assertEquals("sent1", outbox().send(acct, reply()))
        val raw = sentMessage()
        assertEquals("gt1", sends.single()["threadId"])
        assertTrue(raw.startsWith("From: \"Alex Morgan\" <me@example.com>\r\nTo: \"Tess Calder\" <tess@example.org>\r\n"))
        assertTrue("\r\nIn-Reply-To: <c@mail.example.org>\r\n" in raw)
        assertTrue("\r\nReferences: <a@x.example> <b@x.example> <c@mail.example.org>\r\n" in raw.replace("\r\n ", " "))
        assertEquals(1, woken.get())
    }

    @Test
    fun `from an alias, the message says so with the alias's name at Gmail, and its Message-ID is the account's still, so it is found (#275)`() {
        outbox().send(acct, reply().copy(sendId = ID, fromAddress = "alias@example.com"))
        assertTrue(sentMessage().startsWith("From: \"Alias\" <alias@example.com>\r\n"), sentMessage())
        assertTrue("\r\nMessage-ID: ${Outgoing.messageIdFor(ID, "me@example.com")}\r\n" in sentMessage())
        assertEquals("gt1", sends.single()["threadId"])
        assertEquals(Look("sent1"), look())
    }

    @Test
    fun `a message carries its send id, and a Message-ID from it, and is found though Gmail gave it another`() {
        outbox().send(acct, reply().copy(sendId = "0b5b1a52-6c6e-4c1f"))
        assertTrue("\r\nMessage-ID: <0b5b1a52-6c6e-4c1f.mail@example.com>\r\n" in sentMessage())
        assertTrue("\r\nX-Send-ID: 0b5b1a52-6c6e-4c1f\r\n" in sentMessage())
        assertEquals(Look("sent1"), look())
    }

    @Test
    fun `a message sent is looked for page by page, the newest first, the Trash too, and no further back than its first try`() {
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        // The one before the first try isn't it, whatever it carries, and nothing before that is read.
        sent.hold("older", "X-Send-ID: $ID\r\n", at = now - 3 * day)
        sent.hold("before", at = now - 2 * day)
        sent.hold("mine", "X-Send-ID: $ID\r\n", labels = listOf("SENT", "TRASH"), at = now - day / 2)
        repeat(60) { sent.hold("other$it", at = now) }
        assertEquals(Look("mine"), look(now - day))
        assertEquals(61, sent.read.size)
        // A clock an hour out.
        assertEquals(Look("mine"), look(now - day / 2 + 3_000_000))
        sent.vanished += "mine"
        sent.read.clear()
        // Gone as it was read: whether that was it can't be told.
        assertEquals(Look(whole = false), look(now - day))
        assertEquals("before", sent.read.last())
    }

    @Test
    fun `tried while this computer's clock was ahead, and put right since, it is still found`() {
        val now = System.currentTimeMillis()
        sent.hold("mine", "X-Send-ID: $ID\r\n", at = now - 60_000)
        sent.hold("other", at = now - 30_000)
        assertEquals(Look("mine"), look(now + 86_400_000))
        // Still two days ahead, the message sent a day ago.
        val ahead = 2 * 86_400_000L
        sent.hold("yours", "X-Send-ID: yours\r\n", at = now - 86_400_000)
        repeat(3) { sent.hold("newer$it", at = now - 30_000) }
        outbox()
        val gmail = GmailClient(OAuthToken(dir.resolve("token.json")), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail", clock = { now + ahead })
        assertEquals(Look("yours"), gmail.findSent("yours", "<yours@example.com>", now - 86_400_000 + ahead - 3_600_000, System.nanoTime() + 8_000_000_000))
    }

    @Test
    fun `not there is said only when all that was sent since was read`() {
        repeat(99) { sent.hold("other$it") }
        assertEquals(Look(), look())
        sent.hold("stillDraft", "X-Send-ID: $ID\r\n", labels = listOf("SENT", "DRAFT"))
        assertEquals(Look(), look())
        sent.hold("oneMore")
        assertEquals(Look(whole = false), look())
        assertEquals(GmailClient.SENT_MOST, sent.read.takeLast(100).distinct().size)
    }

    @Test
    fun `what can't be read in time isn't said to be looked through, and not asked at all is a failure`() {
        repeat(9) { sent.hold("other$it") }
        sent.slowMillis = 100
        outbox()
        val gmail = GmailClient(OAuthToken(dir.resolve("token.json")), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
        fun within(millis: Long) = gmail.findSent(ID, "<$ID.mail@example.com>", 0, System.nanoTime() + millis * 1_000_000)
        assertEquals(Look(whole = false), within(400))
        assertFailsWith<SendTooSlowException> { within(0) }
    }

    @Test
    fun `Bcc goes to Gmail as a Bcc header, which Gmail sends to, takes out of what it delivers, and keeps in Sent (#254)`() {
        outbox().send(acct, reply().copy(inReplyTo = null, bcc = "The Boss <boss@example.com>, ana@example.com"))
        val headers = sentMessage().substringBefore("\r\n\r\n").replace("\r\n ", " ")
        assertTrue("\r\nBcc: \"The Boss\" <boss@example.com>, ana@example.com\r\n" in "\r\n$headers\r\n")
        // To Bcc alone: no To at all.
        outbox().send(acct, reply().copy(to = "", inReplyTo = null, bcc = "boss@example.com"))
        val alone = sentMessage(1).substringBefore("\r\n\r\n")
        assertTrue("\r\nBcc: boss@example.com" in "\r\n$alone")
        assertFalse(alone.contains("\r\nTo:") || alone.startsWith("To:"))
    }

    @Test
    fun `an address with a character for private use sends nothing, and says why (#797)`() {
        val e = assertFailsWith<SendRefusedException> { outbox().send(acct, reply().copy(bcc = "a\uE000da@example.org")) }
        assertEquals("Bcc has an address Mail can't send to, so nothing was sent: “a\uE000da@example.org” has a private-use character (U+E000), which computers show differently, so Mail doesn’t send to it. Type the address without it.", e.message)
        // Said after a full stop when an earlier try may have gone, and with no word that nothing was sent.
        assertEquals("Bcc has an address Mail can't send to: “a\uE000da@example.org” has a private-use character (U+E000), which computers show differently, so Mail doesn’t send to it. Type the address without it", whyNotSent(e, "Gmail"))
        // Misread letters are said as misread, whatever else is in the address.
        val misread = assertFailsWith<SendRefusedException> { outbox().send(acct, reply().copy(bcc = "a\u00c3\u00a9\uE000@example.org")) }
        assertTrue(misread.message!!.startsWith("Bcc has an address whose letters Mail read wrongly"), misread.message)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `a Bcc entry that is not an address sends nothing, and says so (#254)`() {
        val e = assertFailsWith<SendRefusedException> { outbox().send(acct, reply().copy(bcc = "boss")) }
        assertEquals("Bcc has something that isn't an email address: boss", e.message)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `a new message goes in no thread`() {
        outbox().send(acct, reply().copy(inReplyTo = null, subject = "Hello"))
        assertEquals(null, sends.single()["threadId"])
        assertTrue("In-Reply-To" !in sentMessage())
    }

    @Test
    fun `sending makes one write, messages send`() {
        outbox().send(acct, reply())
        outbox().send(acct, reply().copy(inReplyTo = null))
        val writes = requests.filter { !it.startsWith("GET ") }.toSet()
        assertEquals(setOf("POST /messages/send"), writes)
        assertTrue(writes.all { w -> GmailClient.WRITES.any { it.matches(w) } })
    }

    @Test
    fun `a send whose answer is a server error is not sent again`() {
        sendAnswers += 500
        assertFailsWith<SendUncertainException> { outbox().send(acct, reply()) }
        assertEquals(1, sends.size)
        assertEquals(0, woken.get())
    }

    @Test
    fun `a send that can't connect surely didn't go, and the next try sends it with nothing looked for or asked`() {
        val inner = outbox()
        inner.send(acct, reply())
        val once = OnceOutbox(inner, find = { _, _, _ -> error("not needed") })
        val request = reply().copy(inReplyTo = null, sendId = "0b5b1a52-6c6e-4c1f")
        val port = server.address.port
        server.stop(0)
        assertFailsWith<java.net.ConnectException> { once.send(acct, request) }
        val back = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0).apply { createContext("/gmail") { ex -> ex.use { handle(it) } }; start() }
        try {
            assertEquals("sent1", once.send(acct, request.copy(retry = true)))
        } finally {
            back.stop(0)
        }
        assertEquals(2, sends.size)
    }

    @Test
    fun `a send Gmail took but whose answer can't be read is uncertain, not a failure to send again`() {
        for (answer in listOf("<html>not json</html>", "{}")) {
            sentBody = answer
            assertFailsWith<SendUncertainException> { outbox().send(acct, reply()) }
        }
        assertEquals(2, sends.size)
    }

    @Test
    fun `a send Gmail turns away for the rate is tried again`() {
        sendAnswers += 429
        assertEquals("sent1", outbox().send(acct, reply()))
        assertEquals(2, sends.size)
    }

    @Test
    fun `a send Gmail keeps turning away gives up within seconds, so it is never still trying after the app gave up`() {
        repeat(8) { sendAnswers += 429 }
        val started = System.nanoTime()
        assertEquals(429, assertFailsWith<GmailException> { outbox().send(acct, reply()) }.status)
        assertEquals(1 + GmailClient.MAX_WRITE_RETRIES, sends.size)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 15_000)
        assertEquals(0, woken.get())
    }

    @Test
    fun `a send whose reads ran past its time is not sent, so it can't go after the app has stopped waiting`() {
        readDelayMillis = 400
        assertFailsWith<SendTooSlowException> { outbox(within = java.time.Duration.ofMillis(200)).send(acct, reply()) }
        assertEquals(0, sends.size)
        assertEquals(0, woken.get())
    }

    @Test
    fun `a send whose read Gmail asks to wait a minute for gives up at its own time, not after Gmail's minute`() {
        readRefusals.set(1)
        val started = System.nanoTime()
        assertFailsWith<SendTooSlowException> { outbox(within = java.time.Duration.ofSeconds(2)).send(acct, reply()) }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000, "${(System.nanoTime() - started) / 1_000_000} ms")
        assertEquals(0, sends.size)
        assertEquals(0, woken.get())
    }

    @Test
    fun `a send whose sign-in refresh ran past its time is not sent, so it can't go after the app has stopped waiting`() {
        // The access token expires just as the send goes (after the reads), and refreshing it is slow.
        val later = java.util.concurrent.atomic.AtomicBoolean(false)
        server.createContext("/token") { ex ->
            ex.use {
                Thread.sleep(400)
                val bytes = json.writeValueAsBytes(mapOf("access_token" to "t2", "expires_in" to 3600))
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.use { out -> out.write(bytes) }
            }
        }
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:${server.address.port}/token","client_id":"c","client_secret":"s","expiry":"2030-01-01T00:00:00Z"}""")
        val clock = { if (later.get()) java.time.Instant.parse("2031-01-01T00:00:00Z") else java.time.Instant.parse("2029-01-01T00:00:00Z") }
        val gmail = GmailClient(OAuthToken(token, clock = clock), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
        val box = GmailOutbox(gmail, store, sent = { woken.incrementAndGet() }, within = java.time.Duration.ofMillis(300))
        onSendAs = { later.set(true) }
        assertFailsWith<SendTooSlowException> { box.send(acct, reply().copy(inReplyTo = null)) }
        assertEquals(0, sends.size)
        assertEquals(0, woken.get())
    }

    @Test
    fun `a send Mail can't keep a note of isn't handed over - a restart could send it again`() {
        val outcomes = OnceOutbox.Outcomes(MailStore(dir.resolve("closed.db")).apply { close() })
        val token = dir.resolve("token.json").also { outbox() }
        val gmail = GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
        val e = assertFailsWith<NotSentException> { GmailOutbox(gmail, store, outcomes = outcomes).send(acct, reply().copy(sendId = "0b5b1a52-6c6e-4c1f")) }
        assertTrue(e.message!!.startsWith("Nothing was sent: Mail couldn't write to its store"))
        assertEquals(0, sends.size)
    }

    @Test
    fun `what can't be sent says why, and sends nothing`() {
        val box = outbox()
        assertEquals(
            "To has something that isn't an email address: Bo Smith",
            assertFailsWith<SendRefusedException> { box.send(acct, reply().copy(to = "tess@example.org, Bo Smith")) }.message,
        )
        assertEquals("Add someone to send this to, in To, Cc or Bcc.", assertFailsWith<SendRefusedException> { box.send(acct, reply().copy(to = " ")) }.message)
        // A message of another account's can't be answered from this one.
        assertFailsWith<SendRefusedException> { box.send(acct, reply().copy(inReplyTo = Ids.message(other, "gm9"))) }
        assertFailsWith<SendRefusedException> { box.send(acct, reply().copy(inReplyTo = Ids.message(acct, "nope"))) }
        assertEquals(0, sends.size)
    }

    @Test
    fun `an address with a control character or half a letter is refused in words, and nothing goes (#776)`() {
        val box = outbox()
        for (bad in listOf("t\u0000ess@example.org", "te\u0085ss@example.org", "te\u0001ss@example.org", "tess@exa\u009bmple.org", "te\uD83Dss@example.org")) {
            val e = assertFailsWith<SendRefusedException>(bad) { box.send(acct, reply().copy(to = "Tess <$bad>")) }
            assertEquals("The address ${bad.filterNot(Char::isISOControl)} has a character Mail can't send, so nothing was sent. Type it again.", e.message)
        }
        assertEquals(0, sends.size)
    }

    @Test
    fun `Send again with the sign-in withdrawn says nothing was sent only of a message whose every try is known`() {
        val request = SendRequest(to = "tess@example.org", subject = "Hi", text = "Hello", html = "<p>Hello</p>", sendId = "0b5b1a52-6c6e-4c1f")
        val inner = outbox(expiry = "2020-01-01T00:00:00Z")
        val once = OnceOutbox(inner, inner::findSent)
        assertFailsWith<SignInEndedException> { once.send(acct, request) }
        assertFailsWith<SignInEndedException> { once.send(acct, request.copy(retry = true)) }
        // After a restart nothing is known of the earlier try: it may have gone.
        val restarted = OnceOutbox(inner, inner::findSent)
        repeat(2) {
            val e = assertFailsWith<SendUncertainException> { restarted.send(acct, request.copy(retry = true)) }
            assertEquals("to look for it, Mail needs you to sign in to ${Ids.emailOf(acct)} again in Settings › Accounts", e.message)
        }
        // With Google only down, too, every try made here is known not to have gone: nothing to look for.
        tokenError = "internal_failure"
        assertFailsWith<IllegalStateException> { once.send(acct, request.copy(retry = true)) }
        assertTrue(sends.isEmpty())
    }
}
