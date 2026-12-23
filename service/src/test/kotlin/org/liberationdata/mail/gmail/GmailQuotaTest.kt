package org.liberationdata.mail.gmail

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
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
            Triple("messages.get, one header", 20) { gmail.header("a1", "Bcc") },
            Triple("messages.get, a reply's headers", 20) { gmail.replyHeaders("a1") },
            Triple("messages.get, full", 60) { gmail.messageFull("a1") },
            Triple("messages.attachments.get", 20) { gmail.attachment("a1", "f1") },
            Triple("messages.modify", 5) { gmail.modifyMessage("a1", add = label) },
            Triple("messages.trash", 20) { gmail.trashMessage("a1") },
            Triple("messages.untrash", 5) { gmail.untrashMessage("a1") },
            Triple("messages.send", 100) { gmail.send(mail, null) },
            Triple("threads.get, minimal", 40) { gmail.threadLabels("a1") },
            Triple("threads.get, full", 120) { gmail.threadFull("a1") },
            Triple("threads.modify", 10) { gmail.modifyThread("a1", add = label) },
            Triple("threads.trash", 20) { gmail.trashThread("a1") },
            Triple("threads.untrash", 10) { gmail.untrashThread("a1") },
            Triple("drafts.list", 5) { gmail.findDraft("<m>") },
            Triple("drafts.list, pages", 5) { gmail.draftHolding("b1") },
            Triple("drafts.get, minimal", 20) { gmail.draftMessage("d1") },
            Triple("drafts.create", 10) { gmail.createDraft(mail, null) },
            Triple("drafts.update", 15) { gmail.updateDraft("d1", mail, null) },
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
        val asked = Thread { gmail.header("a1", "Bcc") }.apply { isDaemon = true; start() }
        asked.join(20_000)
        assertFalse(asked.isAlive)
    }

    @Test
    fun `a message's headers go before bodies, files and older mail's threading headers that came first`() {
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        // A unit a second, on a clock that goes only when told; none in hand.
        val seconds = AtomicLong()
        val limiter = RateLimiter(1.0, burst = 200.0, nanoTime = { seconds.get() * 1_000_000_000 }).apply { acquire(200) }
        val gmail = GmailClient(OAuthToken(token), limiter, base = "http://127.0.0.1:${server.address.port}/gmail")
        val until = System.currentTimeMillis() + 20_000
        fun waitFor(what: () -> Boolean) {
            while (!what()) {
                assertTrue(System.currentTimeMillis() < until)
                Thread.sleep(5)
            }
        }
        val asked = listOf<() -> Any?>({ gmail.messageFull("a1") }, { gmail.attachment("a1", "f1") }, { gmail.threadingHeaders("a1") }, { gmail.message("a1") }).map { call ->
            Thread { call() }.apply { isDaemon = true; start() }.also { t -> waitFor { t.state == Thread.State.TIMED_WAITING } }
        }
        seconds.set(20)
        waitFor { !asked.last().isAlive }
        assertEquals(0.0, limiter.units)
        assertTrue(asked.dropLast(1).all { it.isAlive })
        seconds.set(120)
        waitFor { asked.none { it.isAlive } }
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
        val calls = MadeUpCalls(time, RateLimiter(35.0, burst = 25.0, nanoTime = { time.now }, sleep = time::sleep), quota, shared = false) { 5 }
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

/** Headers before bodies in an account's first download, at the default pace ([RateLimiter]'s `later`). */
class FirstDownloadTest {
    private val time = FakeTime()
    private val quota = MadeUpQuota(time)
    private val limiter = GmailClient.newLimiter(GmailClient.UNITS_PER_SECOND, { time.now }, time::sleep)
    private val calls = MadeUpCalls(time, limiter, quota)
    private val header = GmailCall.MESSAGES_GET_METADATA
    private val body = GmailCall.MESSAGES_GET_FULL

    /** When each was done, in ms, and the longest an opening waited for its units. */
    private class Times(val headers: Long, val newest: Long, val all: Long, val opening: Long)

    /**
     * [n] messages, headers 200 at a time and bodies 40, which start once the first headers are in. [later] false: they
     * take turns with them, as before. With [opening], a conversation of that many messages is opened every ten minutes.
     */
    private fun download(n: Int, later: Boolean, opening: Int = 0): Times {
        var headers = 0L
        var newest = 0L
        var all = 0L
        var longest = 0L
        calls.background(header, 200, batch = 200) {
            calls.background(header, n - 200, batch = 200) { headers = time.millis }
            calls.background(body, 500, batch = 40, later) {
                newest = time.millis
                calls.background(body, n - 500, batch = 40, later) { all = time.millis }
            }
        }
        if (opening > 0) time.start {
            while (true) {
                time.sleep(600_000)
                if (all > 0) break
                var waited = -opening * MadeUpCalls.LATENCY - time.millis
                repeat(opening) { calls.call(body) }
                waited += time.millis
                longest = maxOf(longest, waited)
            }
        }
        time.run()
        assertEquals(0, quota.refused)
        return Times(headers, newest, all, longest)
    }

    @Test
    fun `headers have four fifths of the units until they are done, and then bodies have all`() {
        val t = download(3000, later = true)
        // 60,000 units of headers: 12 minutes alone, 14 and a half with a fifth left to bodies.
        assertTrue(t.headers in 855_000L..885_000L, "${t.headers} ms")
        // All 240,000 units at 85 a second, none left unused on the way.
        assertTrue(t.all in 2_810_000L..2_850_000L, "${t.all} ms")
    }

    @Test
    fun `someone waiting waits no longer than when headers and bodies took turns`() {
        val before = FirstDownloadTest().download(1500, later = false, opening = 15)
        val now = download(1500, later = true, opening = 15)
        // 900 units where 680 are kept, a background call perhaps into them: some 3 s for a conversation of 15.
        assertTrue(before.opening in 500L..3_500L, "${before.opening} ms")
        assertTrue(now.opening <= before.opening, "${now.opening} ms, ${before.opening} before")
        assertEquals(0L, FirstDownloadTest().download(1500, later = true, opening = 8).opening)
    }

    @Test
    fun `neither headers nor bodies wait for long`() {
        val went = mutableListOf<Pair<Long, GmailCall>>()
        for (call in listOf(header, body)) repeat(4) {
            time.start { while (time.millis < 600_000) { limiter.acquire(call.units, later = call == body); went += time.millis to call; time.sleep(150) } }
        }
        time.run()
        for ((call, most) in listOf(header to 1_000L, body to 3_700L)) {
            val gaps = went.filter { it.second == call }.map { it.first }.zipWithNext { a, b -> b - a }
            assertTrue(gaps.max() <= most, "$call: ${gaps.max()} ms")
        }
        val units = went.sumOf { it.second.units }
        val bodies = went.count { it.second == body } * body.units
        assertTrue(bodies * 1.0 / units in 0.195..0.205, "$bodies of $units")
    }

    @Test
    fun `while headers wait to try again, bodies have every unit, and the headers go on at once after`() {
        val bodies = mutableListOf<Long>()
        val headers = mutableListOf<Long>()
        repeat(4) { time.start { while (time.millis < 300_000) { limiter.acquire(body.units, later = true); bodies += time.millis; time.sleep(150) } } }
        // Headers come for a minute and a half, are turned away for a minute, and go on.
        repeat(4) {
            time.start {
                while (time.millis < 300_000) {
                    if (time.millis in 90_000..150_000) time.sleep(150_000 - time.millis + 1)
                    limiter.acquire(header.units)
                    headers += time.millis
                    time.sleep(150)
                }
            }
        }
        time.run()
        // 85 bodies' units in the minute.
        assertTrue(bodies.count { it in 91_000..150_000 } in 82..86, "${bodies.count { it in 91_000..150_000 }}")
        assertTrue(headers.first { it > 150_000 } < 151_500, "${headers.first { it > 150_000 }}")
        assertTrue(bodies.count { it in 200_000..260_000 } in 16..18, "${bodies.count { it in 200_000..260_000 }}")
    }

    @Test
    fun `new mail's headers and body go soon while the older bodies are fetched`() {
        var went = 0L
        calls.background(body, 400, batch = 40, later = true)
        time.start {
            time.sleep(120_000)
            val came = time.millis
            calls.call(header) { false }
            went = time.millis - came
        }
        time.run()
        assertTrue(went <= 1_100, "$went ms")
    }

    /** How long new mail waited for its place in the list, and for its body, at most and on average, and when the old headers were done, in ms. */
    private class Waits(val headers: Long, val list: List<Long>, val body: List<Long>)

    /**
     * [n] old messages as [SyncEngine][org.liberationdata.mail.sync.SyncEngine] fetches them, a new one coming every
     * seven minutes. With [looks], the batch of headers is cut short every two minutes to ask for what is new, whose
     * headers go next and whose bodies go before the rest of a batch of older ones; without, all that is after the old headers.
     */
    private fun newMail(n: Int, looks: Boolean): Waits {
        val came = generateSequence(60_000L) { it + 420_000 }.iterator().let { i -> ArrayDeque<Long>().also { q -> repeat(200) { _ -> q += i.next() } } }
        val list = mutableListOf<Long>()
        val bodies = mutableListOf<Long>()
        val fresh = ArrayDeque<Long>()
        var left = n
        var todo = 0
        var out = 0
        var done = 0L
        fun look() {
            calls.call(GmailCall.HISTORY_LIST)
            val now = time.millis
            while (came.first() <= now) {
                val at = came.removeFirst()
                calls.call(header) { false }
                list += time.millis - at
                fresh += at
            }
        }
        repeat(4) {
            time.start {
                while (left > 0) {
                    if (todo == 0) {
                        time.sleep(20)
                        continue
                    }
                    todo--
                    out++
                    calls.call(header) { false }
                    left--
                    out--
                }
            }
            time.start {
                while (done == 0L || fresh.isNotEmpty()) {
                    val at = fresh.removeFirstOrNull()
                    calls.call(body, later = true) { false }
                    if (at != null) bodies += time.millis - at
                }
            }
        }
        time.start {
            var looked = 0L
            while (left > 0) {
                if (looks && time.millis - looked >= 120_000) {
                    todo = 0
                    while (out > 0) time.sleep(20)
                    looked = time.millis
                    look()
                }
                if (todo == 0 && out == 0) todo = minOf(200, left)
                time.sleep(50)
            }
            val ended = time.millis
            look()
            done = ended
        }
        time.run()
        assertEquals(0, quota.refused)
        return Waits(done, list, bodies)
    }

    @Test
    fun `new mail shows within a round during a first download, which takes no longer for it`() {
        val before = FirstDownloadTest().newMail(3000, looks = false)
        val now = newMail(3000, looks = true)
        assertTrue(before.list.max() > 800_000, "${before.list.max()} ms")
        assertTrue(now.list.max() <= 125_000, "${now.list}")
        assertTrue(now.body.max() <= 150_000, "${now.body}")
        // The looks, and the new mail's own headers: under one part in a hundred.
        assertTrue(now.headers <= before.headers * 1.01, "${now.headers} ms, ${before.headers} before")
    }

    /** The times of a whole first download: MAIL_MESSAGES=30000 prints them. */
    @Test
    fun `a first download by the clock`() {
        val n = System.getenv("MAIL_MESSAGES")?.toInt() ?: return
        for (later in listOf(false, true)) {
            val t = FirstDownloadTest().download(n, later)
            val opened = FirstDownloadTest().download(n, later, opening = 15)
            val new = FirstDownloadTest().newMail(n, looks = later)
            println("$n messages, looking for new mail ${if (later) "meanwhile" else "after"}: headers ${new.headers / 1000} s; new mail listed after ${new.list.average().toInt() / 1000} s, ${new.list.max() / 1000} at most, its body after ${new.body.average().toInt() / 1000} s, ${new.body.max() / 1000} at most")
            println("$n messages, bodies ${if (later) "later" else "in turns"}: headers ${t.headers / 60_000} min, newest 500 bodies ${t.newest / 60_000} min, all ${t.all / 60_000} min; a conversation of 15 waits ${opened.opening} ms at most")
        }
    }
}

/**
 * How soon the newest mail shows when a whole mailbox is listed (#210), at the default pace: as
 * [SyncEngine][org.liberationdata.mail.sync.SyncEngine] does it, and as it did, with every header after all the listing.
 */
class NewestFirstTest {
    /** When each header was in the list, in ms, and when all was listed and its labels read. */
    private class Shown(val at: List<Long>, val listed: Long) {
        fun first(n: Int) = at[n - 1]
    }

    /**
     * [n] messages of which the newest [fresh] aren't here, listed [readings] times; then the lists of labels, as many
     * [labelPages] each, twice. No more than 2,000 headers are followed.
     */
    private fun listing(n: Int, fresh: Int, readings: Int, labelPages: List<Int>, newestFirst: Boolean): Shown {
        val time = FakeTime()
        val quota = MadeUpQuota(time)
        val calls = MadeUpCalls(time, GmailClient.newLimiter(GmailClient.UNITS_PER_SECOND, { time.now }, time::sleep), quota)
        val shown = mutableListOf<Long>()
        var listed = 0L

        /** Four at once through [jobs]; waits for them all. */
        fun four(jobs: List<() -> Unit>) {
            val todo = ArrayDeque(jobs)
            var going = 4
            repeat(4) {
                time.start {
                    while (true) (todo.removeFirstOrNull() ?: break)()
                    going--
                }
            }
            while (going > 0) time.sleep(5)
        }
        fun background(call: GmailCall) = calls.call(call) { false }
        fun headers(count: Int, batch: Int) {
            var left = count
            while (left > 0) {
                val take = minOf(batch, left)
                four(List(take) { { background(GmailCall.MESSAGES_GET_METADATA) } })
                // Written while the next are fetched.
                repeat(take) { shown += time.millis + WRITE_FEW + take }
                left -= take
            }
        }
        time.start {
            background(GmailCall.HISTORY_LIST)
            var toCome = minOf(fresh, 2000)
            repeat(readings) { reading ->
                repeat((n + 499) / 500) { page ->
                    background(GmailCall.MESSAGES_LIST)
                    time.sleep(WRITE_PAGE)
                    if (newestFirst && reading == 0 && page < 2 && toCome > 0) {
                        background(GmailCall.HISTORY_LIST)
                        val here = minOf(toCome, 500)
                        headers(here, batch = 25)
                        toCome -= here
                    }
                }
            }
            background(GmailCall.HISTORY_LIST)
            repeat(2) { four(labelPages.map { pages -> { repeat(pages) { background(GmailCall.MESSAGES_LIST) } } }) }
            listed = time.millis
            headers(toCome, batch = 200)
        }
        time.run()
        assertEquals(0, quota.refused)
        assertEquals(minOf(fresh, 2000), shown.size)
        return Shown(shown, listed)
    }

    /** Inbox, Unread, Sent, the four categories, and the four others, in pages of 500. */
    private val labels = mapOf(30_000 to listOf(10, 10, 10, 10, 10, 10, 10, 1, 1, 1, 1), 100_000 to listOf(10, 120, 20, 40, 40, 40, 40, 1, 1, 1, 1))

    @Test
    fun `back after Gmail's history ran out, the first mail that came meanwhile shows in seconds, whatever the mailbox's size`() {
        for ((n, pages) in labels) {
            val before = listing(n, 300, readings = 2, pages, newestFirst = false)
            val now = listing(n, 300, readings = 2, pages, newestFirst = true)
            tell("back to $n messages, 300 new", before, now, 300)
            assertTrue(before.first(50) > n * 2L, "${before.first(50)} ms")
            assertTrue(now.first(25) <= 7_000, "${now.first(25)} ms")
            assertTrue(now.first(50) <= 13_000, "${now.first(50)} ms")
            assertTrue(now.first(300) < before.first(300))
            // The old mail's labels wait for those headers, a quarter of a second each.
            assertTrue(now.listed - before.listed <= 72_000, "${now.listed - before.listed} ms")
        }
    }

    @Test
    fun `a first download shows its newest messages in seconds, and has as many headers later on`() {
        for (n in labels.keys) {
            val before = listing(n, n, readings = 1, emptyList(), newestFirst = false)
            val now = listing(n, n, readings = 1, emptyList(), newestFirst = true)
            tell("a first download of $n", before, now, 2000)
            assertTrue(before.first(50) > 60_000, "${before.first(50)} ms")
            assertTrue(now.first(25) <= 7_000, "${now.first(25)} ms")
            assertTrue(now.first(50) <= 13_000, "${now.first(50)} ms")
            assertTrue(now.first(2000) <= before.first(2000), "${now.first(2000)} ms, ${before.first(2000)} before")
        }
    }

    /** MAIL_MESSAGES set prints the times. */
    private fun tell(what: String, before: Shown, now: Shown, all: Int) {
        if (System.getenv("MAIL_MESSAGES") == null) return
        fun of(s: Shown) = "first 25 after ${s.first(25) / 1000} s, 50 after ${s.first(50) / 1000} s, $all after ${s.first(all) / 1000} s, all listed and labelled after ${s.listed / 1000} s"
        println("$what: ${of(now)}; before, ${of(before)}")
    }

    private companion object {
        /** A page's 500 stubs written, and a batch of headers but for a millisecond each: as measured, in a store of 100,000. */
        const val WRITE_PAGE = 250L
        const val WRITE_FEW = 25L
    }
}
