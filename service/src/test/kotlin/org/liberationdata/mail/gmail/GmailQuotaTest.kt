package org.liberationdata.mail.gmail

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What each of [GmailClient]'s calls takes of the quota, against a made-up Gmail on localhost that answers them all. */
class GmailCostTest {
    private val dir = Files.createTempDirectory("quota-test")
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/gmail") { ex ->
            val bytes = """{"id":"a1","message":{"id":"b1"}}""".toByteArray()
            ex.requestBody.readAllBytes()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    @Test
    fun `each call takes what Google says its method and format cost`() {
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        // Its clock stands still, so nothing comes back into the bucket.
        val limiter = RateLimiter(1e6, nanoTime = { 0L })
        val gmail = GmailClient(OAuthToken(token), limiter, base = "http://127.0.0.1:${server.address.port}/gmail")
        val mail = Outgoing.written(OutgoingMessage(Address("me@example.com", null), listOf(Address("ada@example.org", null)), subject = "S", text = "T", html = "<p>T</p>"))
        val label = listOf("STARRED")
        // Google's table as published on 2026-12-20, written out here again so that a slip in GmailCall shows.
        val table: List<Triple<String, Int, () -> Any?>> = listOf(
            Triple("getProfile", 1) { gmail.profile() },
            Triple("labels.list", 1) { gmail.labels() },
            Triple("settings.sendAs.list", 1) { gmail.sendAsName("me@example.com") },
            Triple("history.list", 2) { gmail.history("1", null) },
            Triple("messages.list", 5) { gmail.listMessages(null) },
            Triple("messages.list, the sent ones", 5) { gmail.findSent("s", "<m>", 0, System.nanoTime() + 30_000_000_000) },
            Triple("messages.list, a search", 5) { gmail.sentWithMessageId("<m>") },
            Triple("messages.get, metadata", 20) { gmail.message("a1") },
            Triple("messages.get, threading headers", 20) { gmail.threadingHeaders("a1") },
            Triple("messages.get, one header", 20) { gmail.hasHeader("a1", "Bcc") },
            Triple("messages.get, a reply's headers", 20) { gmail.replyHeaders("a1") },
            Triple("messages.get, full", 60) { gmail.messageFull("a1") },
            Triple("messages.attachments.get", 20) { gmail.attachment("a1", "f1") },
            Triple("messages.modify", 5) { gmail.modifyMessage("a1", add = label) },
            Triple("messages.trash", 20) { gmail.trashMessage("a1") },
            Triple("messages.untrash", 5) { gmail.untrashMessage("a1") },
            Triple("messages.send", 100) { gmail.send(mail, null) },
            Triple("threads.get, minimal", 40) { gmail.threadLabels("a1") },
            Triple("threads.modify", 10) { gmail.modifyThread("a1", add = label) },
            Triple("threads.trash", 20) { gmail.trashThread("a1") },
            Triple("threads.untrash", 10) { gmail.untrashThread("a1") },
            Triple("drafts.list", 5) { gmail.findDraft("<m>") },
            Triple("drafts.list, pages", 5) { gmail.draftHolding("b1") },
            Triple("drafts.get, minimal", 20) { gmail.draftMessage("d1") },
            Triple("drafts.create", 10) { gmail.createDraft("cmF3", null) },
            Triple("drafts.update", 15) { gmail.updateDraft("d1", "cmF3", null) },
            Triple("drafts.delete", 10) { gmail.deleteDraft("d1") },
            Triple("drafts.send", 100) { gmail.sendDraft("d1", mail, null) },
        )
        val taken = table.map { (name, _, call) ->
            val before = limiter.units
            call()
            name to (before - limiter.units).toInt()
        }
        assertEquals(table.joinToString("\n") { "${it.first}: ${it.second}" }, taken.joinToString("\n") { "${it.first}: ${it.second}" })
    }

    @Test
    fun `opening a draft made elsewhere doesn't wait behind the background, a send being held up meanwhile`() {
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        // 80 units in hand, all kept for someone waiting: the background's next call is half an hour away.
        val limiter = RateLimiter(0.01, burst = 100.0, kept = 100.0).apply { acquire(20, urgent = true) }
        val gmail = GmailClient(OAuthToken(token), limiter, base = "http://127.0.0.1:${server.address.port}/gmail")
        val asked = Thread { gmail.hasHeader("a1", "Bcc") }.apply { isDaemon = true; start() }
        asked.join(20_000)
        assertFalse(asked.isAlive)
    }
}

/** The default rate against a made-up Gmail that turns away what is over its 6,000 units a minute ([MadeUpQuota]). */
class DefaultRateTest {
    private val time = FakeTime()
    private val quota = MadeUpQuota(time)
    private fun atDefault() = MadeUpCalls(time, GmailClient.newLimiter(GmailClient.UNITS_PER_SECOND, { time.now }, time::sleep), quota)

    @Test
    fun `a sync at the default rate is never refused, whatever someone does meanwhile`() {
        val calls = atDefault()
        var ended = 0L
        calls.background(GmailCall.MESSAGES_GET_METADATA, 1000, batch = 200) {
            calls.background(GmailCall.MESSAGES_GET_FULL, 600, batch = 40) { ended = time.millis }
        }
        time.start {
            // Every 20 s a thread of 8 is opened, flagged and answered; and 25 are archived at once, halfway.
            repeat(30) { n ->
                repeat(8) { calls.call(GmailCall.MESSAGES_GET_FULL) }
                calls.call(GmailCall.THREADS_MODIFY)
                calls.call(GmailCall.THREADS_GET_MINIMAL)
                calls.call(GmailCall.MESSAGES_SEND)
                if (n == 15) repeat(25) {
                    calls.call(GmailCall.THREADS_MODIFY)
                    calls.call(GmailCall.THREADS_GET_MINIMAL)
                }
                time.sleep(20_000)
            }
        }
        time.run()
        assertEquals(0, quota.refused)
        // Just under the limit at its busiest, not far under.
        assertTrue(quota.most in 5_500..6_000, "${quota.most} units in a minute")
        assertTrue(ended > 0)
    }

    @Test
    fun `a sync alone goes at the default rate`() {
        val calls = atDefault()
        var ended = 0L
        calls.background(GmailCall.MESSAGES_GET_FULL, 600, batch = 40) { ended = time.millis }
        time.run()
        assertEquals(0, quota.refused)
        // 36,000 units at 85 a second: 7 minutes.
        assertTrue(ended in 415_000L..430_000L, "$ended ms")
    }

    @Test
    fun `the old rate and costs were refused over and over`() {
        // 35 a second, each message counted as 5: the made-up Gmail does turn a pool away.
        val calls = MadeUpCalls(time, RateLimiter(35.0, burst = 25.0, nanoTime = { time.now }, sleep = time::sleep), quota) { 5 }
        calls.background(GmailCall.MESSAGES_GET_FULL, 600, batch = 40)
        time.run()
        assertTrue(quota.refused > 50, "${quota.refused} refused")
    }

    @Test
    fun `someone waiting goes first while bodies are fetched, and finds units there`() {
        val calls = atDefault()
        var fetching = true
        calls.background(GmailCall.MESSAGES_GET_FULL, 400, batch = 40) { fetching = false }
        val waited = mutableListOf<Long>()
        time.start {
            time.sleep(120_000)
            for (doing in listOf(
                List(5) { GmailCall.MESSAGES_GET_FULL }, // a thread of five opened
                listOf(GmailCall.THREADS_MODIFY, GmailCall.THREADS_GET_MINIMAL), // a flag
                listOf(GmailCall.THREADS_TRASH, GmailCall.THREADS_GET_MINIMAL), // a move
                listOf(GmailCall.MESSAGES_GET_METADATA, GmailCall.MESSAGES_SEND), // a reply sent
            )) {
                val began = time.millis
                doing.forEach { calls.call(it) }
                waited += time.millis - began - doing.size * MadeUpCalls.LATENCY
                time.sleep(15_000)
            }
            assertTrue(fetching)
        }
        time.run()
        assertEquals(listOf(0L, 0L, 0L, 0L), waited)
    }
}
