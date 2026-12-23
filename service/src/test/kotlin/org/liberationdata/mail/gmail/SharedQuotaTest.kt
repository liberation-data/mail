package org.liberationdata.mail.gmail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The background's own pace when refused ([RateLimiter.refused]), on a clock of its own. */
class RefusedPaceTest {
    private var now = 0L
    private val l = RateLimiter(85.0, burst = 780.0, kept = 680.0, nanoTime = { now }, sleep = { now += it * 1_000_000 })
    private fun at(seconds: Double) { now = (seconds * 1e9).toLong() }

    @Test
    fun `a refusal halves the background's pace, once for the calls already on their way, and again while it goes on`() {
        assertTrue(l.refused())
        assertEquals(42.5, l.rate)
        // Those already on their way, and their tries again a second or two later.
        at(1.0); assertTrue(!l.refused())
        at(3.0); assertTrue(!l.refused())
        assertEquals(42.5, l.rate)
        at(30.0); assertTrue(l.refused())
        assertEquals(21.25, l.rate)
        // Down to the least, and no lower.
        repeat(10) { at(60.0 + 30 * it); l.refused() }
        assertEquals(RateLimiter.BACKGROUND_LEAST, l.rate)
    }

    @Test
    fun `it stays there for minutes after the last refusal, then comes back a little at a time`() {
        l.refused()
        at(299.0); assertEquals(42.5, l.rate)
        // Held for five minutes after the last refusal, not the first.
        l.refused()
        at(299.0 + 299); assertEquals(21.25, l.rate)
        val from = 299.0 + 300
        at(from + 60); assertEquals(21.25 + 42.5 / 4, l.rate, 1e-9)
        at(from + 120); assertEquals(42.5, l.rate, 1e-9)
        at(from + 359); assertTrue(l.rate < 85.0)
        at(from + 360); assertEquals(85.0, l.rate)
        // Won back whole, a refusal halves it again at once.
        at(from + 400); assertTrue(l.refused())
        assertEquals(42.5, l.rate)
    }

    @Test
    fun `refused during the recovery, it halves what it had won back`() {
        l.refused()
        at(300.0 + 120)
        assertEquals(63.75, l.rate, 1e-9)
        l.refused()
        assertEquals(31.875, l.rate, 1e-9)
    }

    @Test
    fun `while the background is held, someone waiting goes at the full pace`() {
        l.refused()
        // The background in its own bucket at 42.5 a second for the five minutes held, after its 10 s stop.
        var units = 0
        while (now < 300_000_000_000) { l.acquire(60, later = true); units += 60 }
        assertTrue(units in 12_250..12_550, "$units units")
        // Someone waiting, meanwhile, at 85: a thread of 40 whole messages in some 20 s, the bucket's 780 first.
        val began = now
        repeat(40) { l.acquire(60, urgent = true) }
        assertTrue(now - began in 19_000_000_000L..21_000_000_000L, "${(now - began) / 1_000_000} ms")
    }

    @Test
    fun `Gmail's Retry-After holds the background, not someone waiting`() {
        // Longer than the background's own 10 s stop.
        l.refused(holdMillis = 30_000)
        l.acquire(100, urgent = true)
        assertEquals(0L, now)
        l.acquire(20)
        assertTrue(now >= 30_000_000_000, "${now / 1_000_000} ms")
    }

    @Test
    fun `refused again and again, the background waits longer each time, and a success ends that`() {
        val waits = (1..5).map {
            l.refused()
            val began = now
            l.acquire(1, later = true)
            (now - began) / 1_000_000_000
        }
        assertEquals(listOf(10L, 20, 40, 64, 64), waits)
        l.speedUp()
        l.refused()
        val began = now
        l.acquire(1, later = true)
        assertEquals(10L, (now - began) / 1_000_000_000)
    }

    @Test
    fun `once its pace is all won back, a refusal starts a new run, though the background had no success`() {
        repeat(4) { l.refused(); l.acquire(1, later = true) }
        // Only someone waiting went meanwhile; the pace is whole again after the hold and the recovery.
        at(now / 1e9 + 300 + 480)
        assertEquals(85.0, l.rate)
        l.refused()
        val began = now
        l.acquire(1, later = true)
        assertEquals(10L, (now - began) / 1_000_000_000)
    }

    @Test
    fun `someone waiting getting through doesn't end the refusals in a row, the background's own success does`() {
        l.refused()
        l.acquire(1, later = true)
        // The sync round's small call, say: a few units can fit where the background's don't.
        l.speedUp(urgent = true)
        l.refused()
        var began = now
        l.acquire(1, later = true)
        assertEquals(20L, (now - began) / 1_000_000_000)
        l.speedUp()
        l.refused()
        began = now
        l.acquire(1, later = true)
        assertEquals(10L, (now - began) / 1_000_000_000)
    }

    @Test
    fun `a pause for the background alone lets someone waiting go`() {
        l.pause(2000, everyone = false)
        l.acquire(20, urgent = true)
        assertEquals(0L, now)
        l.acquire(20)
        assertTrue(now >= 2_000_000_000)
    }

    @Test
    fun `the units of the last minute are counted`() {
        repeat(3) { l.acquire(60, urgent = true) }
        assertEquals(180, l.lastMinute)
        at(61.0)
        assertEquals(0, l.lastMinute)
    }
}

/**
 * Two computers on one Gmail account ([MadeUpQuota]: 6,000 units in any minute, refused calls counted): the other one
 * makes its first download, and this one, fetching its bodies one at a time, is refused for what the other takes (#186).
 * Five hours on a made-up clock, each Mail before #181, as #181 left it, or now.
 */
class SharedQuotaTest {
    private val time = FakeTime()
    private val quota = MadeUpQuota(time)
    private val body = GmailCall.MESSAGES_GET_FULL
    private val header = GmailCall.MESSAGES_GET_METADATA

    private enum class Mail { BEFORE_181, BEFORE_186, NOW }

    private class Hours(
        /** This one's tries refused and tried again, and the other's. */
        val retries: Int, val otherRetries: Int, val fetched: Int, val opened: List<Long>, val sends: List<Long?>,
        /** This one's background pace each minute. */
        val paces: List<Double>,
    ) {
        override fun toString() = "$retries retries here, $otherRetries there; $fetched bodies fetched here; ${opened.size} of 29 opened (longest ${opened.max()} ms), " +
            "${sends.count { it != null }} of 29 sent (longest ${sends.filterNotNull().max()} ms); pace here ${paces.min().toInt()} to ${paces.max().toInt()}"
    }

    private fun calls(mail: Mail) = when (mail) {
        // 35 "units" a second, each message counted as 5.
        Mail.BEFORE_181 -> MadeUpCalls(time, RateLimiter(35.0, burst = 25.0, nanoTime = { time.now }, sleep = time::sleep), quota, shared = false) { 5 }
        else -> MadeUpCalls(time, GmailClient.newLimiter(GmailClient.UNITS_PER_SECOND, { time.now }, time::sleep), quota, shared = mail == Mail.NOW)
    }

    /**
     * Five hours: the [other] computer's first download for 40 minutes of each hour (its laptop opened and closed, say),
     * 4 at once; this one ([here]) fetches bodies one at a time throughout, opens a message every 10 minutes and then
     * sends a reply (its two reads, then the send, in 45 s with the send's two tries again).
     */
    private fun fiveHours(here: Mail, other: Mail): Hours {
        val end = 5 * 3_600_000L
        val calls = calls(here)
        val there = calls(other)
        var fetched = 0
        val opened = mutableListOf<Long>()
        val sends = mutableListOf<Long?>()
        val paces = mutableListOf<Double>()
        repeat(4) {
            time.start {
                while (time.millis < end) {
                    if (time.millis % 3_600_000 >= 2_400_000) time.sleep(3_600_000 - time.millis % 3_600_000)
                    else there.call(body, later = true) { false }
                }
            }
        }
        time.start {
            while (time.millis < end) {
                // A body given up (every try refused): the fetcher puts it off a minute, as the sync does.
                if (calls.call(body, later = true) { false }) fetched++ else time.sleep(60_000)
            }
        }
        time.start {
            while (time.millis < end - 600_000) {
                time.sleep(600_000)
                var began = time.millis
                if (calls.call(body)) opened += time.millis - began - MadeUpCalls.LATENCY
                began = time.millis
                val until = time.now + 45_000_000_000
                val sent = calls.call(header, until = until) && calls.call(header, until = until) &&
                    calls.call(GmailCall.MESSAGES_SEND, tries = GmailClient.MAX_WRITE_RETRIES, until = until)
                sends += if (sent) time.millis - began - 3 * MadeUpCalls.LATENCY else null
            }
        }
        time.start { while (time.millis < end) { paces += calls.limiter.rate; time.sleep(60_000) } }
        time.run()
        return Hours(calls.retries, there.retries, fetched, opened, sends, paces)
    }

    private fun run(here: Mail, other: Mail) = SharedQuotaTest().fiveHours(here, other).also { println("here $here, there $other: $it") }

    @Test
    fun `with both Mails as now, each slows down for the other, few tries are refused, and someone waiting here gets through`() {
        val then = run(Mail.BEFORE_186, Mail.BEFORE_186)
        val now = run(Mail.NOW, Mail.NOW)
        assertTrue(now.retries + now.otherRetries < (then.retries + then.otherRetries) / 4, "$now; before: $then")
        // Every message opened, and every reply sent within its 45 s.
        assertEquals(29, now.opened.size)
        assertEquals(29, now.sends.count { it != null && it < 45_000 })
        assertTrue(now.paces.min() <= GmailClient.UNITS_PER_SECOND / 2)
    }

    @Test
    fun `against a first download before #181 there, far fewer of this one's tries are refused`() {
        val then = run(Mail.BEFORE_186, Mail.BEFORE_181)
        val now = run(Mail.NOW, Mail.BEFORE_181)
        assertTrue(now.retries * 2 < then.retries, "$now; before: $then")
        // That one has the account's quota nearly to itself while it downloads: what this one can do is not to waste tries.
        assertTrue(now.opened.size >= then.opened.size, "$now; before: $then")
    }

    @Test
    fun `against a first download there as #181 left it, too`() {
        val then = run(Mail.BEFORE_186, Mail.BEFORE_186)
        val now = run(Mail.NOW, Mail.BEFORE_186)
        assertTrue(now.retries * 2 < then.retries, "$now; before: $then")
        assertEquals(29, now.opened.size)
    }
}

/** [GmailClient] against a made-up Gmail on localhost that turns it away for the rate, then answers. */
class RefusedClientTest {
    private val dir = java.nio.file.Files.createTempDirectory("refused-test")
    /** What each answer is, in turn: a refusal's status, Retry-After and message, or null for an answer. */
    private val answers = java.util.concurrent.ConcurrentLinkedQueue<Triple<Int, String?, String>?>()
    private val asked = java.util.concurrent.CopyOnWriteArrayList<Long>()
    /** The reason a refusal gives. */
    @Volatile private var reason = "rateLimitExceeded"
    private val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/gmail") { ex ->
            asked += System.nanoTime()
            val refusal = answers.poll()
            val bytes = (if (refusal == null) """{"emailAddress":"me@example.com","historyId":"1"}"""
                else """{"error":{"code":${refusal.first},"message":"${refusal.third}","errors":[{"reason":"$reason"}]}}""").toByteArray()
            ex.requestBody.readAllBytes()
            refusal?.second?.let { ex.responseHeaders.add("Retry-After", it) }
            ex.sendResponseHeaders(refusal?.first ?: 200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val limiter = GmailClient.newLimiter()
    private val gmail = run {
        val token = dir.resolve("token.json")
        java.nio.file.Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        GmailClient(OAuthToken(token), limiter, base = "http://127.0.0.1:${server.address.port}/gmail", log = { logged += it })
    }

    @kotlin.test.AfterTest
    fun stop() = server.stop(0)

    @Test
    fun `a rate limit halves the background's pace and says how much this Mail took in the last minute`() {
        answers += Triple(403, null, "Rate Limit Exceeded")
        gmail.profile()
        assertEquals(GmailClient.UNITS_PER_SECOND / 2, limiter.rate)
        assertTrue(logged.any { it.startsWith("Gmail refused at 1 units of this Mail's in the last minute, of 6000") }, "$logged")
    }

    @Test
    fun `a 403 for permission isn't a rate limit, so it isn't retried and the pace stays`() {
        reason = "insufficientPermissions"
        answers += Triple(403, "30", "Insufficient Permission")
        val e = kotlin.test.assertFailsWith<GmailException> { gmail.profile() }
        assertEquals(403, e.status)
        assertEquals(1, asked.size)
        assertEquals(GmailClient.UNITS_PER_SECOND, limiter.rate)
        assertTrue(logged.none { it.startsWith("Gmail refused") }, "$logged")
    }

    @Test
    fun `a Retry-After past a send's deadline ends its read at once, as too slow`() {
        answers += Triple(429, "30", "Too many")
        val started = System.nanoTime()
        kotlin.test.assertFailsWith<SendTooSlowException> { gmail.draftMessage("d", started + 5_000_000_000) }
        assertTrue(System.nanoTime() - started < 3_000_000_000, "${(System.nanoTime() - started) / 1_000_000} ms")
        assertEquals(1, asked.size)
    }

    @Test
    fun `a gateway's 502 slows the pace as before, and isn't taken for another's use of the quota`() {
        answers += Triple(502, "30", "Bad gateway")
        gmail.profile()
        // Three quarters, and a little back for the success after.
        assertEquals(GmailClient.UNITS_PER_SECOND * 0.75 + 0.25, limiter.rate)
        assertTrue(logged.none { it.startsWith("Gmail refused") }, "$logged")
    }

    @Test
    fun `a Retry-After that makes no sense is none, and a long one is cut to two minutes`() {
        fun words(text: String) = "{\"error\":{\"message\":\"$text\"}}"
        assertEquals(0L, gmail.retryAfter("soon", "{}"))
        assertEquals(0L, gmail.retryAfter("-5", "{}"))
        assertEquals(0L, gmail.retryAfter(null, "not json"))
        assertEquals(0L, gmail.retryAfter(null, words("Retry after yesterday")))
        assertEquals(7_000L, gmail.retryAfter(" 7 ", "{}"))
        assertEquals(GmailClient.RETRY_AFTER_MOST, gmail.retryAfter("86400", "{}"))
        // So many seconds that their millis would overflow.
        assertEquals(GmailClient.RETRY_AFTER_MOST, gmail.retryAfter("9300000000000000", "{}"))
        val http = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
        val utc = java.time.ZoneOffset.UTC
        val now = java.time.Instant.now()
        assertEquals(0L, gmail.retryAfter(http.format(now.minusSeconds(30).atZone(utc)), "{}"))
        assertEquals(GmailClient.RETRY_AFTER_MOST, gmail.retryAfter(http.format(now.plusSeconds(86_400).atZone(utc)), "{}"))
        assertTrue(gmail.retryAfter(http.format(now.plusSeconds(30).atZone(utc)), "{}") in 25_000L..30_000L)
        assertEquals(0L, gmail.retryAfter(null, words("Retry after ${now.minusSeconds(30)}")))
        assertEquals(GmailClient.RETRY_AFTER_MOST, gmail.retryAfter(null, words("Retry after ${now.plusSeconds(86_400)}")))
        // The header first.
        assertEquals(2_000L, gmail.retryAfter("2", words("Retry after ${now.plusSeconds(60)}")))
    }

    @Test
    fun `Gmail's Retry-After is waited for, in seconds or in its own words`() {
        answers += Triple(429, "3", "Too many")
        gmail.profile()
        assertTrue(asked[1] - asked[0] >= 3_000_000_000, "${(asked[1] - asked[0]) / 1_000_000} ms")
        asked.clear()
        val at = java.time.Instant.now().plusMillis(3_500)
        answers += Triple(429, null, "User-rate limit exceeded.  Retry after $at")
        gmail.profile()
        assertTrue(asked[1] - asked[0] >= 3_000_000_000, "${(asked[1] - asked[0]) / 1_000_000} ms")
    }
}
