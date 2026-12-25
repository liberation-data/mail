package org.liberationdata.mail.sync

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.Parts
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.filesUnder
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Bodies and files from a made-up Gmail on localhost, which answers only GETs, as the real client only sends them. */
class ContentFetcherTest {
    private val json = jacksonObjectMapper()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val dir: Path = Files.createTempDirectory("content-fetch-test")
    private val methods = ConcurrentHashMap.newKeySet<String>()
    /** The message ids asked for in full, in order. */
    private val fullGets = Collections.synchronizedList(mutableListOf<String>())
    /** The threads asked for in full, in order, and the messages Gmail has in each. */
    private val threadGets = Collections.synchronizedList(mutableListOf<String>())
    private val threads = ConcurrentHashMap<String, List<String>>()
    /** Messages, and threads, Gmail answers with an HTTP status, and those whose files it answers with a 503. */
    private val failing = ConcurrentHashMap<String, Int>()
    private val failingFiles = ConcurrentHashMap.newKeySet<String>()
    private val attachmentGets = Collections.synchronizedList(mutableListOf<String>())
    /** Bodies and files asked for, in order: "body <id>", "file <id>". */
    private val events = Collections.synchronizedList(mutableListOf<String>())
    private val day = 86_400_000L
    private val now = 1000 * day
    private val acct = Ids.account("me@example.com")
    /** id to days ago; m1 the oldest. */
    /** A message's file, when it isn't the 3 bytes "PDF" (not a PDF that draws). */
    private val fileBytes = ConcurrentHashMap<String, ByteArray>()
    private val ages = linkedMapOf("m1" to 200L, "m2" to 120L, "m3" to 10L, "m4" to 2L, "m5" to 1L, "m6" to 0L)

    init {
        server.createContext("/gmail") { ex -> ex.use { handle(it) } }
        server.start()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        server.stop(0)
        dir.deleteRecursively()
    }

    /** A message made otherwise than [payload] makes it. */
    private val payloads = ConcurrentHashMap<String, Map<String, Any?>>()

    private fun payload(id: String): Map<String, Any?> = payloads[id] ?: Parts.part(
        "", "multipart/mixed",
        parts = listOf(
            Parts.part("0", "multipart/alternative", parts = listOf(
                Parts.part("0.0", "text/plain", data = "Words of $id"),
                Parts.part("0.1", "text/html", data = "<p>Words of <b>$id</b><img src=\"https://x.example/t.gif\"></p>"),
            )),
            // m6 is a picture when the test gives it one.
            if (id == "m6" && fileBytes.containsKey("m6")) Parts.part("1", "image/jpeg", filename = "$id.jpg", headers = mapOf("Content-Disposition" to "attachment"), attachmentId = "att-$id", size = 3)
            else Parts.part("1", "application/pdf", filename = "$id.pdf", headers = mapOf("Content-Disposition" to "attachment"), attachmentId = "att-$id", size = 3),
        ),
    )

    private fun handle(ex: HttpExchange) {
        methods += ex.requestMethod
        val path = ex.requestURI.path.removePrefix("/gmail")
        val parts = path.split('/').filter { it.isNotEmpty() }
        when {
            parts.size == 2 && parts[0] == "threads" -> {
                threadGets += parts[1]
                assertTrue("format=full" in ex.requestURI.query.split('&'))
                failing[parts[1]]?.let { status -> return reply(ex, status, mapOf("error" to mapOf("code" to status, "errors" to listOf(mapOf("reason" to "backendError"))))) }
                val held = threads[parts[1]] ?: return reply(ex, 404, mapOf("error" to mapOf("code" to 404)))
                reply(ex, 200, mapOf("messages" to held.map { mapOf("id" to it, "payload" to payload(it)) }))
            }
            parts.size == 2 && parts[0] == "messages" -> {
                val id = parts[1]
                fullGets += id
                events += "body $id"
                failing[id]?.let { status -> return reply(ex, status, mapOf("error" to mapOf("code" to status, "errors" to listOf(mapOf("reason" to if (status == 429) "rateLimitExceeded" else "backendError"))))) }
                if (id !in ages) return reply(ex, 404, mapOf("error" to mapOf("code" to 404)))
                // m3's attachmentId changes between fetches, as Gmail's do: the first one handed out stops working.
                val p = payload(id).let { if (id == "m3" && fullGets.count { it == "m3" } > 1) json.readValue(json.writeValueAsString(it).replace("att-m3", "att-m3-new"), Map::class.java) else it }
                reply(ex, 200, mapOf("id" to id, "threadId" to "t$id", "payload" to p))
            }
            parts.size == 4 && parts[2] == "attachments" -> {
                attachmentGets += "${parts[1]}/${parts[3]}"
                if (parts[1] in failingFiles) return reply(ex, 503, mapOf("error" to mapOf("code" to 503)))
                events += "file ${parts[1]}"
                if (parts[3] == "att-m3") return reply(ex, 400, mapOf("error" to mapOf("code" to 400, "errors" to listOf(mapOf("reason" to "invalidArgument")))))
                val bytes = fileBytes[parts[1]] ?: "PDF".toByteArray()
                reply(ex, 200, mapOf("size" to bytes.size, "data" to Parts.b64(bytes)))
            }
            else -> reply(ex, 404, null)
        }
    }

    private fun reply(ex: HttpExchange, status: Int, body: Any?) {
        val bytes = json.writeValueAsBytes(body)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun fetcher(store: MailStore, index: SearchIndex? = null, batch: Int = 2, download: () -> Download = { Download.DEFAULT }, free: Long = Long.MAX_VALUE, limiter: RateLimiter = RateLimiter(1e6, burst = 1e6)): ContentFetcher {
        val token = dir.resolve("token.json")
        if (!Files.exists(token)) Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        val gmail = GmailClient(OAuthToken(token), limiter, base = "http://127.0.0.1:${server.address.port}/gmail")
        return ContentFetcher(GmailContent(gmail), store, ContentFiles(dir.resolve("data")), index, concurrency = 2, batch = batch, log = {}, clock = { now }, download = download, freeSpace = { free })
    }

    private fun seed(store: MailStore) {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        store.saveFetched(acct, ages.map { (id, ago) ->
            Mapping.parse(acct, GmailMessage(id, "t$id", listOf("INBOX"), "snippet", now - ago * day, 100, "multipart/mixed", mapOf("from" to "Ada <ada@example.org>", "subject" to "S $id")))
        } + Mapping.parse(acct, GmailMessage("gone", "tgone", listOf("INBOX"), "s", now, 100, "text/plain", mapOf("from" to "a@example.org"))))
    }

    @Test
    fun `a large text part fetched on its own is unflowed by its Content-Type`() {
        fileBytes["mflow"] = "One \r\ntwo.".toByteArray()
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        val gmail = GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
        val full = json.valueToTree<com.fasterxml.jackson.databind.JsonNode>(mapOf("payload" to Parts.part("", "text/plain", attachmentId = "att-flow", size = 9_000_000, headers = mapOf("Content-Type" to "text/plain; format=flowed"))))
        val m = org.liberationdata.mail.store.MessageNode(id = "x", account = acct, providerId = "mflow", threadId = "t")
        assertEquals("One two.", GmailContent(gmail).content(m, full) { false }.text)
    }

    @Test
    fun `words a message's HTML doesn't show are noted as it is stored, large ones fetched on their own too (#157)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            val html = Parts.part("0", "text/html", data = "<p>Hi</p>")
            fun mixed(second: Map<String, Any?>) = Parts.part("", "multipart/mixed", parts = listOf(html, second))
            payloads["m1"] = mixed(Parts.part("1", "text/plain", data = "A footer"))
            payloads["m2"] = mixed(Parts.part("1", "text/plain", attachmentId = "att-text", size = 9_000_000))
            fetcher(store).use { f -> f.bodiesNow(listOf("m1", "m2", "m4").map { Ids.message(acct, it) }) }
            for ((id, apart) in mapOf("m1" to true, "m2" to true, "m4" to false)) assertEquals(apart, store.bodies(listOf(Ids.message(acct, id))).values.single().textApart, id)
        }
    }

    @Test
    fun `a message opened while the background has it waits for none of the rest, and is fetched once`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            // Nothing comes back into the bucket to speak of: the background's first call goes, and its others would wait for hours.
            fetcher(store, batch = 10, limiter = RateLimiter(0.01, burst = 1000.0, kept = 1000.0)).use { f ->
                Thread { runCatching { f.backfill(acct) } }.apply { isDaemon = true; start() }
                val until = System.currentTimeMillis() + 10_000
                while (fullGets.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(5)
                // One of these waits for its quota, the others for a thread.
                val opened = Thread { f.bodiesNow(ages.keys.map { Ids.message(acct, it) }) }.apply { isDaemon = true; start() }
                opened.join(20_000)
                assertFalse(opened.isAlive, "still waiting behind the background")
                // "gone" isn't opened: the background may have it still.
                assertTrue(store.unbodied(acct, 10).all { it.providerId == "gone" })
                assertEquals(fullGets.toSet().size, fullGets.size)
            }
        }
    }

    @Test
    fun `a message the background has fetched and not yet stored is not fetched again when it is opened`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            // Units for two calls, and the rest of the batch would wait for hours.
            fetcher(store, batch = 10, limiter = RateLimiter(0.01, burst = 1060.0, kept = 1000.0)).use { f ->
                val batch = Thread { runCatching { f.backfill(acct) } }.apply { isDaemon = true; start() }
                // One is answered, and the batch isn't stored until the last is. (Not in yet on a slow machine, it is joined: one fetch too.)
                waitFor { fullGets.any { it in ages && it != "gone" } }
                Thread.sleep(500)
                val first = fullGets.first { it != "gone" }
                val opened = Thread { f.bodiesNow(ages.keys.filter { it == first }.map { Ids.message(acct, it) }) }.apply { isDaemon = true; start() }
                opened.join(20_000)
                assertFalse(opened.isAlive)
                assertEquals(1, fullGets.count { it == first })
                assertTrue(batch.isAlive)
            }
        }
    }

    /** A conversation of [n] messages in Gmail's thread [thread], none of their bodies here; gives their ids there. */
    private fun conversation(store: MailStore, n: Int, thread: String = "long"): List<String> {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        val ids = (1..n).map { "$thread$it" }
        store.saveFetched(acct, ids.mapIndexed { i, id -> Mapping.parse(acct, GmailMessage(id, thread, listOf("INBOX"), "s", now - i * 60_000L, 100, "multipart/mixed", mapOf("from" to "Ada <ada@example.org>"))) })
        ids.forEach { ages[it] = 0 }
        threads[thread] = ids
        return ids
    }

    private fun text(store: MailStore, id: String) = Ids.message(acct, id).let { store.bodies(listOf(it))[it]?.text }

    @Test
    fun `a long conversation opened is read in one answer, for what two of its messages cost (#182)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val ids = conversation(store, 40)
            // Units for the one call: another of any kind would wait for hours.
            fetcher(store, limiter = RateLimiter(0.01, burst = 120.0)).use { f ->
                val opened = Thread { f.bodiesNow(ids.map { Ids.message(acct, it) }) }.apply { isDaemon = true; start() }
                opened.join(30_000)
                assertFalse(opened.isAlive, "still waiting for units")
            }
            assertEquals(listOf("long"), threadGets.toList())
            assertEquals(emptyList(), fullGets.toList())
            for (id in ids) assertEquals("Words of $id", text(store, id))
            assertEquals("long7.pdf", store.attachmentsOf(listOf(Ids.message(acct, "long7"))).values.single().single().name)
        }
    }

    @Test
    fun `one Gmail leaves out of its conversation is asked for alone, a large text too, and those here already are left (#182)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val ids = conversation(store, 6)
            fileBytes["long2"] = "Very long.".toByteArray()
            payloads["long2"] = Parts.part("", "text/plain", attachmentId = "att-large", size = 9_000_000)
            fetcher(store).use { f ->
                f.bodiesNow(listOf(Ids.message(acct, "long1")))
                assertEquals(listOf("long1"), fullGets.toList())
                payloads["long1"] = Parts.part("", "text/plain", data = "Not read again")
                threads["long"] = ids - "long6"
                f.bodiesNow(ids.map { Ids.message(acct, it) })
            }
            assertEquals(listOf("long"), threadGets.toList())
            assertEquals(listOf("long1", "long6"), fullGets.toList())
            assertEquals(listOf("Words of long1", "Very long.") + (3..6).map { "Words of long$it" }, ids.map { text(store, it) })
        }
    }

    @Test
    fun `a conversation Gmail won't give whole comes a message at a time, and a short one always does (#182)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val refused = conversation(store, 3, "refused").also { failing["refused"] = 400 }
            val gone = conversation(store, 3, "gone").also { threads.remove("gone") }
            val down = conversation(store, 3, "down").also { failing["down"] = 503 }
            val short = conversation(store, 2, "short")
            fetcher(store).use { f -> for (ids in listOf(refused, gone, down, short)) f.bodiesNow(ids.map { Ids.message(acct, it) }) }
            // One that Gmail fails to give is tried a few times, someone waiting or not: there is another way.
            assertEquals(listOf("refused", "gone") + List(1 + GmailClient.PUT_OFF_RETRIES) { "down" }, threadGets.toList())
            assertEquals((refused + gone + down + short).sorted(), fullGets.sorted())
            for (id in refused + gone + down + short) assertEquals("Words of $id", text(store, id))
        }
    }

    @Test
    fun `the background reads a conversation in one answer too, once though it is opened meanwhile (#182)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val ids = conversation(store, 8)
            val other = conversation(store, 1, "other")
            // No units for the background: it waits for hours, unless someone comes to wait for what it has.
            val asleep = java.util.concurrent.CountDownLatch(1)
            val limiter = RateLimiter(0.01, burst = 1000.0, kept = 1000.0, sleep = { asleep.countDown(); Thread.sleep(it) }).apply { acquire(1, urgent = true) }
            fetcher(store, batch = 20, limiter = limiter).use { f ->
                val batch = Thread { runCatching { f.backfill(acct) } }.apply { isDaemon = true; start() }
                assertTrue(asleep.await(20, java.util.concurrent.TimeUnit.SECONDS))
                // Its whole batch is begun once it waits for the first of it.
                waitFor { batch.state == Thread.State.TIMED_WAITING }
                val opened = Thread { f.bodiesNow(ids.map { Ids.message(acct, it) }) }.apply { isDaemon = true; start() }
                opened.join(20_000)
                assertFalse(opened.isAlive, "still waiting behind the background")
                assertEquals(listOf("long"), threadGets.toList())
                assertEquals(emptyList(), fullGets.filter { it in ids })
            }
            for (id in ids) assertEquals("Words of $id", text(store, id))
            fetcher(store, batch = 20).use { it.runOnce(acct) }
            assertEquals("Words of other1", text(store, other.single()))
            assertEquals(listOf("long"), threadGets.toList())
        }
    }

    @Test
    fun `a conversation Gmail is too slow to give is asked for once, not tried again (#182)`() {
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val over = java.util.concurrent.CountDownLatch(1)
        val slow = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        slow.createContext("/gmail") { ex -> ex.use { asked.incrementAndGet(); over.await(60, java.util.concurrent.TimeUnit.SECONDS) } }
        // Its own thread for each, or a second one would never be seen while the first is held.
        slow.executor = java.util.concurrent.Executors.newCachedThreadPool()
        slow.start()
        try {
            val token = dir.resolve("token.json")
            Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
            val gmail = GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${slow.address.port}/gmail", answersWithin = java.time.Duration.ofSeconds(2))
            assertFailsWith<java.net.http.HttpTimeoutException> { gmail.threadFull("long") { true } }
            assertEquals(1, asked.get())
        } finally {
            over.countDown()
            slow.stop(0)
        }
    }

    @Test
    fun `the parts of a conversation split here are read by the Gmail thread they are of (#182)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val ids = conversation(store, 3)
            assertTrue(store.splitOff(Ids.message(acct, "long1")) is MailStore.SplitResult.Done)
            assertEquals(2, store.messages(ids.map { Ids.message(acct, it) }).map { it.threadId }.distinct().size)
            fetcher(store, batch = 20).use { it.backfill(acct) }
            assertEquals(listOf("long"), threadGets.toList())
            assertEquals(emptyList(), fullGets.toList())
            for (id in ids) assertEquals("Words of $id", text(store, id))
        }
    }

    @Test
    fun `what the background was to ask for alone comes with the conversation when that is opened (#182)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val ids = conversation(store, 8)
            conversation(store, 2, "other")
            // The batch is the newest two of each: one of each waits for units, which never come, and the others for a thread.
            val asleep = ConcurrentHashMap.newKeySet<Thread>()
            val limiter = RateLimiter(0.01, burst = 1000.0, kept = 1000.0, sleep = { asleep += Thread.currentThread(); Thread.sleep(it) }).apply { acquire(1, urgent = true) }
            fetcher(store, batch = 4, limiter = limiter).use { f ->
                val batch = Thread { runCatching { f.backfill(acct) } }.apply { isDaemon = true; start() }
                waitFor { asleep.size == 2 }
                // Its whole batch is begun once it waits for the first of it.
                waitFor { batch.state == Thread.State.TIMED_WAITING }
                val opened = Thread { f.bodiesNow(ids.map { Ids.message(acct, it) }) }.apply { isDaemon = true; start() }
                opened.join(20_000)
                assertFalse(opened.isAlive, "still waiting behind the background")
                assertEquals(listOf("long"), threadGets.toList())
                assertEquals(listOf("long1"), fullGets.filter { it in ids })
            }
            for (id in ids) assertEquals("Words of $id", text(store, id))
        }
    }

    @Test
    fun `new mail's body goes before the rest of a batch of older ones, each still fetched once`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            fun message(id: String, at: Long) = Mapping.parse(acct, GmailMessage(id, "t$id", listOf("INBOX"), "s", at, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>")))
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
            store.saveFetched(acct, (1..10).map { message("old$it", now - it * day) })
            var f: ContentFetcher? = null
            val source = MadeUp { id ->
                if (id == "old3") {
                    store.saveFetched(acct, listOf(message("new", now)))
                    f!!.newMail()
                }
                false
            }
            f = ContentFetcher(source, store, ContentFiles(dir.resolve("data")), null, concurrency = 1, batch = 10, log = {}, clock = { now })
            f.use { it.runOnce(acct) }
            assertEquals(listOf("old1", "old2", "old3", "new") + (4..10).map { "old$it" }, source.asked.toList())
        }
    }

    @Test
    fun `signing out ends a batch at once, and nobody waits for ever for what it had`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            // A call every 0.6 s: the batch's seven take 4 s and more.
            var stop = false
            fetcher(store, batch = 10, limiter = RateLimiter(100.0, burst = 60.0)).use { f ->
                val run = Thread { f.run({ acct }, { stop }) }.apply { isDaemon = true; start() }
                waitFor { fullGets.isNotEmpty() }
                stop = true
                f.wake()
                run.join(20_000)
                assertFalse(run.isAlive)
                assertTrue(fullGets.size <= 4, "$fullGets")
            }
            // Closed while the batch waits for its quota.
            val asleep = java.util.concurrent.CountDownLatch(2)
            val limiter = RateLimiter(0.01, burst = 1.0, sleep = { asleep.countDown(); Thread.sleep(it) }).apply { acquire(1) }
            val f = fetcher(store, batch = 10, limiter = limiter)
            val batch = Thread { runCatching { f.backfill(acct) } }.apply { isDaemon = true; start() }
            assertTrue(asleep.await(20, java.util.concurrent.TimeUnit.SECONDS))
            f.close()
            batch.join(20_000)
            assertFalse(batch.isAlive, "still waiting for a fetch that will never be made")
        }
    }

    /** A made-up provider: each message's content, or what it fails with; asked in [asked]'s order. */
    private class MadeUp(val fails: (String) -> Boolean) : ContentSource {
        val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun fetch(m: org.liberationdata.mail.store.MessageNode, urgent: () -> Boolean): org.liberationdata.mail.gmail.MessageContent {
            asked += m.providerId
            if (fails(m.providerId)) throw java.io.IOException("lost")
            return org.liberationdata.mail.gmail.MessageContent("Words", null, emptyList())
        }
        override fun download(m: org.liberationdata.mail.store.MessageNode, a: org.liberationdata.mail.store.AttachmentNode, urgent: () -> Boolean): ByteArray? = null
    }

    @Test
    fun `one message that always fails holds up none of the rest, waits longer each time, and is tried at once when opened`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            var time = now
            var bad = true
            val source = MadeUp { bad && it == "m5" }
            ContentFetcher(source, store, ContentFiles(dir.resolve("data")), null, concurrency = 1, batch = 3, log = {}, clock = { time }, download = { Download.OPENED }).use { f ->
                f.runOnce(acct)
                assertEquals(listOf("m5"), store.unbodied(acct, 10).map { it.providerId })
                assertEquals(7, source.asked.size)
                // Tried again a minute after, then two, then four.
                for (minutes in listOf(1, 2, 4)) {
                    val before = source.asked.size
                    // The sync's rounds work meanwhile.
                    f.serverAnswered()
                    time += minutes * 60_000L - 1
                    f.runOnce(acct)
                    assertEquals(before, source.asked.size, "too soon, at $minutes")
                    time += 1
                    f.runOnce(acct)
                    assertEquals(before + 1, source.asked.size, "not tried after $minutes")
                }
                // Opened while it waits: asked for at once, and kept.
                assertFailsWith<java.io.IOException> { f.bodiesNow(listOf(Ids.message(acct, "m5"))) }
                bad = false
                f.bodiesNow(listOf(Ids.message(acct, "m5")))
                assertTrue(store.unbodied(acct, 10).isEmpty())
            }
        }
    }

    @Test
    fun `what is put off is forgotten once its message is deleted, and the rest still wait (#279)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            failingFiles += "m6"
            failing["m5"] = 500
            failing["m1"] = 500
            fetcher(store, batch = 10).use { f ->
                f.runOnce(acct)
                val (m1, m5, m6) = listOf("m1", "m5", "m6").map { Ids.message(acct, it) }
                assertEquals(setOf(m1, m5, "$m6:a:1"), f.putOff.ids)
                store.deleteMessages(listOf(m5))
                f.runOnce(acct)
                assertEquals(setOf(m1, "$m6:a:1"), f.putOff.ids)
                store.deleteMessages(listOf(m6))
                f.runOnce(acct)
                assertEquals(setOf(m1), f.putOff.ids)
            }
        }
    }

    @Test
    fun `a conversation opened with one message that fails has the others`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            ContentFetcher(MadeUp { it == "m6" }, store, ContentFiles(dir.resolve("data")), null, log = {}, clock = { now }).use { f ->
                assertFailsWith<java.io.IOException> { f.bodiesNow(ages.keys.map { Ids.message(acct, it) }) }
                assertEquals(listOf("gone", "m6"), store.unbodied(acct, 10).map { it.providerId }.sorted())
            }
        }
    }

    @Test
    fun `a server that doesn't answer ends the round, and all it failed is tried at once when it does`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            var down = true
            val source = MadeUp { down }
            ContentFetcher(source, store, ContentFiles(dir.resolve("data")), null, concurrency = 1, batch = 10, log = {}, clock = { now }, download = { Download.OPENED }).use { f ->
                assertFailsWith<java.io.IOException> { f.runOnce(acct) }
                assertEquals(PutOff.DOWN, source.asked.size)
                // Back before any of those is due: the first that comes says so.
                down = false
                f.runOnce(acct)
                assertTrue(store.unbodied(acct, 10).isEmpty())
            }
        }
    }

    @Test
    fun `after hours offline, what failed all the while comes in the first round that can have it`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            var time = now
            var down = true
            // Fewer than say by themselves that the server is down.
            store.markBodyless(store.unbodied(acct, 10).map { it.id }.filter { !it.endsWith("m5") && !it.endsWith("m6") })
            ContentFetcher(MadeUp { down }, store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {}, clock = { time }, download = { Download.OPENED }).use { f ->
                repeat(180) {
                    f.runOnce(acct)
                    time += 61_000
                }
                down = false
                f.runOnce(acct)
                assertTrue(store.unbodied(acct, 10).isEmpty())
            }
        }
    }

    @Test
    fun `four newest that never come, and nothing known to work, keep none of the rest from coming`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            var time = now
            val bad = setOf("gone", "m6", "m5", "m4")
            ContentFetcher(MadeUp { it in bad }, store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {}, clock = { time }, download = { Download.OPENED }).use { f ->
                repeat(3) {
                    runCatching { f.runOnce(acct) }
                    time += 61_000
                }
                assertEquals(bad, store.unbodied(acct, 10).map { it.providerId }.toSet())
            }
        }
    }

    @Test
    fun `however many of the newest never come, the rest do, while the account's sync works`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            val bad = List(300) { "bad$it" }
            store.saveFetched(acct, bad.map { Mapping.parse(acct, GmailMessage(it, "t$it", listOf("INBOX"), "s", now + day, 100, "text/plain", mapOf("from" to "a@example.org"))) })
            var time = now
            val source = MadeUp { it.startsWith("bad") }
            ContentFetcher(source, store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {}, clock = { time }, download = { Download.OPENED }).use { f ->
                var rounds = 0
                while (store.unbodied(acct, 400).any { !it.providerId.startsWith("bad") }) {
                    assertTrue(++rounds <= 80, "still waiting after $rounds rounds")
                    val before = source.asked.size
                    runCatching { f.runOnce(acct) }
                    assertTrue(source.asked.size - before <= 60, "round $rounds asked ${source.asked.size - before} times")
                    f.serverAnswered()
                    time += 64_000
                }
            }
        }
    }

    @Test
    fun `a message whose HTML is gone from the disk is fetched again as it is opened, once, and is whole then`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, batch = 10).use { f ->
                f.runOnce(acct)
                val files = ContentFiles(dir.resolve("data"))
                val ids = listOf("m1", "m2").map { Ids.message(acct, it) }
                fun html(id: String) = store.bodies(listOf(id))[id]?.htmlFile?.let(files::html)
                val was = ids.map(::html)
                dir.resolve("data/bodies").toFile().deleteRecursively()
                fullGets.clear()
                val openers = List(4) { Thread { f.bodiesNow(ids) }.apply { start() } }
                openers.forEach { it.join(20_000) }
                assertEquals(was, ids.map(::html))
                assertEquals(listOf("m1", "m2"), fullGets.sorted())
                f.bodiesNow(ids)
                assertEquals(2, fullGets.size)

                // Not to be had now: its words stay, and the background fetches it once it can.
                dir.resolve("data/bodies").toFile().deleteRecursively()
                failing["m1"] = 400
                f.bodiesNow(listOf(ids[0]))
                assertEquals("Words of m1", store.bodies(listOf(ids[0]))[ids[0]]!!.text)
                assertEquals(false, store.messages(listOf(ids[0])).single().bodyFetched)
            }
        }
    }

    @Test
    fun `a file or a thumbnail gone from the disk comes again when it is asked for`() {
        fileBytes["m6"] = org.liberationdata.mail.store.Samples.picture(800, 600)
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, batch = 10).use { f ->
                f.runOnce(acct)
                val root = dir.resolve("data")
                val was = fileOf(store, "m6")
                // The thumbnail alone: drawn again from the file.
                Files.delete(root.resolve(was.thumbPath!!))
                assertTrue(Files.exists(assertNotNull(f.thumbAgain(was))))
                // Both, and the file is opened: both come.
                Files.delete(root.resolve(was.thumbPath!!))
                Files.delete(root.resolve(was.localPath!!))
                assertEquals(fileBytes["m6"]!!.toList(), Files.readAllBytes(f.fileNow(was.id)!!.second).toList())
                waitFor { Files.exists(root.resolve(was.thumbPath!!)) }
                // Both, and only the thumbnail is asked for: the background fetches the file again, and it comes with that.
                Files.delete(root.resolve(was.thumbPath!!))
                Files.delete(root.resolve(was.localPath!!))
                assertNull(f.thumbAgain(was))
                f.runOnce(acct)
                assertTrue(Files.exists(root.resolve(fileOf(store, "m6").localPath!!)) && Files.exists(root.resolve(fileOf(store, "m6").thumbPath!!)))
            }
        }
    }

    @Test
    fun `a thumbnail gone from the disk whose file can't be drawn any more is tried once, not each time it is shown`() {
        fileBytes["m6"] = org.liberationdata.mail.store.Samples.picture(800, 600)
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, batch = 10).use { f ->
                f.runOnce(acct)
                val root = dir.resolve("data")
                val was = fileOf(store, "m6")
                Files.delete(root.resolve(was.thumbPath!!))
                Files.write(root.resolve(was.localPath!!), byteArrayOf(1, 2, 3))
                assertNull(f.thumbAgain(was))
                // Nothing to ask for from now on.
                assertNull(fileOf(store, "m6").thumbPath)
                assertEquals(true, fileOf(store, "m6").noThumb)
            }
        }
    }

    @Test
    fun `openings that fail in a row during a round end it, rather than have it go round with nothing asked for`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            val source = MadeUp { it in setOf("m1", "m2", "m3", "m4") }
            ContentFetcher(source, store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {}, clock = { now }).use { f ->
                assertFailsWith<java.io.IOException> { f.bodiesNow(listOf("m1", "m2", "m3", "m4").map { Ids.message(acct, it) }) }
                assertFailsWith<java.io.IOException> { f.backfill(acct) }
            }
        }
    }

    @Test
    fun `files that come but can't be kept end the round, rather than each be fetched again and again`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            // Four files in the last three months.
            fetcher(store, batch = 10).use { f ->
                while (f.backfill(acct) > 0) Unit
                Files.delete(dir.resolve("data/files"))
                Files.createFile(dir.resolve("data/files"))
                assertFailsWith<java.io.IOException> { f.runOnce(acct) }
            }
        }
    }

    @Test
    fun `the window is told of a batch once, though each message is stored as it comes`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            val told = Collections.synchronizedList(mutableListOf<Set<String>>())
            store.changes.listen { kind, ids -> if (kind == org.liberationdata.mail.store.Changes.Kind.CONTENT) told += ids }
            fetcher(store, batch = 3).use { f ->
                f.backfill(acct)
                assertEquals(1, told.size)
                f.bodiesNow(listOf("m1", "m2").map { Ids.message(acct, it) })
                assertEquals(setOf("m1", "m2").map { Ids.thread(acct, "t$it") }.toSet(), told.last())
                assertEquals(2, told.size)
            }
        }
    }

    @Test
    fun `a file that can't be fetched ahead is put off, and the rest are`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            failingFiles += "m6"
            fetcher(store, batch = 10).use { f ->
                f.runOnce(acct)
                assertEquals(3, store.contentCounts(acct).files)
                assertNull(store.attachment("${Ids.message(acct, "m6")}:a:1")!!.localPath)
                assertEquals(1 + org.liberationdata.mail.gmail.GmailClient.PUT_OFF_RETRIES, attachmentGets.count { it.startsWith("m6/") })
                failingFiles.clear()
                assertNotNull(f.fileNow("${Ids.message(acct, "m6")}:a:1"))
            }
        }
    }

    @Test
    fun `opened while its background fetch waits to try again, it is tried at once`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            failing["m1"] = 429
            fetcher(store).use { f ->
                val m1 = Ids.message(acct, "m1")
                store.markBodyless(store.unbodied(acct, 10).map { it.id }.filter { it != m1 })
                Thread { runCatching { f.backfill(acct) } }.apply { isDaemon = true; start() }
                // Turned away, the background waits 10 s and more (#186).
                waitFor { fullGets.size == 1 }
                Thread.sleep(100)
                failing.clear()
                val from = System.nanoTime()
                f.bodiesNow(listOf(m1))
                // Someone waiting isn't held by the background's wait.
                assertTrue(System.nanoTime() - from < 2_000_000_000, "waited ${(System.nanoTime() - from) / 1_000_000} ms")
                assertEquals(2, fullGets.size)
                assertNotNull(store.bodies(listOf(m1))[m1])
            }
        }
    }

    /** Bodies' HTML on the disk, as paths the store gives. */
    private fun htmlFiles(): Set<String> = filesUnder(dir.resolve("data/bodies"))
        .filter { it.toString().endsWith(".html.gz") }.map { dir.resolve("data").relativize(it).joinToString("/") }.toSet()

    @Test
    fun `a batch that signing out ends stores what it had fetched, so that goes with the account`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            // Ended by its stop check, the rest of the batch 0.6 s a call.
            seed(store)
            var stop = false
            fetcher(store, batch = 10, limiter = RateLimiter(100.0, burst = 60.0)).use { f ->
                val run = Thread { f.run({ acct }, { stop }) }.apply { isDaemon = true; start() }
                waitFor { htmlFiles().isNotEmpty() }
                stop = true
                f.wake()
                run.join(20_000)
                assertFalse(run.isAlive)
            }
            assertTrue(store.unbodied(acct, 10).isNotEmpty())
            assertEquals(htmlFiles(), store.removeAccount(acct).filter { it.startsWith("bodies/") }.toSet())
            dir.resolve("data/bodies").toFile().deleteRecursively()
            Files.createDirectories(dir.resolve("data/bodies"))

            // Ended by closing, as when a call takes longer than signing out waits: units for three, "gone" one of them.
            seed(store)
            val f = fetcher(store, batch = 10, limiter = RateLimiter(0.01, burst = 180.0))
            val run = Thread { f.run({ acct }, { stop }) }.apply { isDaemon = true }
            stop = false
            run.start()
            waitFor { htmlFiles().size == 2 }
            Thread.sleep(300)
            stop = true
            f.close()
            f.wake()
            run.join(20_000)
            assertFalse(run.isAlive)
            assertNull(f.progress.lastError)
            assertEquals(htmlFiles(), store.removeAccount(acct).filter { it.startsWith("bodies/") }.toSet())
        }
    }

    @Test
    fun `a fetch that ends just after closing leaves no files behind, the account gone already or not`() {
        for (goneFirst in listOf(false, true)) MailStore(dir.resolve("late-$goneFirst.db")).use { store ->
            seed(store)
            val fetching = java.util.concurrent.CountDownLatch(1)
            val answer = java.util.concurrent.CountDownLatch(1)
            // As an IMAP server's: an interrupt doesn't end a read.
            val source = object : ContentSource {
                override fun fetch(m: org.liberationdata.mail.store.MessageNode, urgent: () -> Boolean): org.liberationdata.mail.gmail.MessageContent {
                    fetching.countDown()
                    while (true) try { answer.await(); break } catch (_: InterruptedException) { }
                    val note = org.liberationdata.mail.gmail.MimeAttachment(partId = "1", name = "note.txt", mimeType = "text/plain", size = 4, contentId = null, inline = false, attachmentId = null, data = "note".toByteArray())
                    return org.liberationdata.mail.gmail.MessageContent(null, "<p>Hello</p>", listOf(note))
                }
                override fun download(m: org.liberationdata.mail.store.MessageNode, a: org.liberationdata.mail.store.AttachmentNode, urgent: () -> Boolean): ByteArray? = null
            }
            val files = ContentFiles(dir.resolve("late-$goneFirst"))
            var stop = false
            val f = ContentFetcher(source, store, files, null, concurrency = 1, batch = 10, log = {})
            val run = Thread { f.run({ acct }, { stop }) }.apply { isDaemon = true; start() }
            assertTrue(fetching.await(20, java.util.concurrent.TimeUnit.SECONDS))
            stop = true
            f.close()
            f.wake()
            if (goneFirst) files.delete(store.removeAccount(acct))
            answer.countDown()
            run.join(20_000)
            assertFalse(run.isAlive)
            Thread.sleep(300)
            // As signing out does once the work has ended (Accounts.forgetAccount).
            files.delete(store.removeAccount(acct))
            assertEquals(emptyList(), Files.walk(files.root).use { all -> all.filter(Files::isRegularFile).map { it.toString() }.toList() }, "account gone first: $goneFirst")
        }
    }

    private fun waitFor(what: () -> Boolean) {
        val until = System.currentTimeMillis() + 20_000
        while (!what()) {
            check(System.currentTimeMillis() < until) { "it never came" }
            Thread.sleep(5)
        }
    }

    @Test
    fun `bodies newest first, resumable, someone waiting first, and the last three months' files ahead`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            SearchIndex(dir.resolve("search.db")).use { index ->
                fetcher(store, index).use { f ->
                    // One batch, then stopped: the newest two, and a run again carries on from there.
                    assertEquals(2, f.backfill(acct))
                    assertEquals(setOf("gone", "m6"), fullGets.toSet())
                    assertEquals(listOf("m5", "m4", "m3", "m2", "m1"), store.unbodied(acct, 10).map { it.providerId })

                    // Opening m1, the oldest: fetched now, not after the rest.
                    f.bodiesNow(listOf(Ids.message(acct, "m1")))
                    assertEquals("m1", fullGets.last())
                    assertEquals(listOf("m5", "m4", "m3", "m2"), store.unbodied(acct, 10).map { it.providerId })

                    f.runOnce(acct)
                    assertTrue(store.unbodied(acct, 10).isEmpty())
                    assertEquals(listOf("gone", "m6", "m1", "m5", "m4", "m3", "m2").toSet(), fullGets.take(7).toSet())
                    assertEquals(7, fullGets.distinct().size)
                    // Gmail no longer has one: never asked again.
                    assertEquals(false, store.messages(listOf(Ids.message(acct, "gone"))).single().bodyFetched)

                    // Bodies: text, HTML on disk, attachments' names for every message, found by search.
                    val m2 = Ids.message(acct, "m2")
                    val body = store.bodies(listOf(m2))[m2]!!
                    assertEquals("Words of m2", body.text)
                    assertEquals(true, body.plain)
                    assertTrue(ContentFiles(dir.resolve("data")).html(body.htmlFile!!)!!.contains("<b>m2</b>"))
                    assertEquals(listOf("m2.pdf"), store.attachmentsOf(listOf(m2))[m2]!!.map { it.name })
                    assertEquals(listOf(Ids.message(acct, "m4")), index.search("m4", 5).map { it.messageId })
                    assertEquals(6, store.threads(acct, Place.MEDIA, 10, null).size)

                    // Files ahead: those of the last three months (m3 to m6), not m1's or m2's. m3's first attachmentId had
                    // stopped working, so its message was read again for a fresh one.
                    val files = store.contentCounts(acct).files
                    assertEquals(4, files)
                    for (id in listOf("m3", "m4", "m5", "m6")) assertNotNull(store.attachment("${Ids.message(acct, id)}:a:1")!!.localPath, id)
                    for (id in listOf("m1", "m2")) assertNull(store.attachment("${Ids.message(acct, id)}:a:1")!!.localPath, id)
                    assertTrue("m3/att-m3-new" in attachmentGets)

                    // An older file, opened: fetched then, and kept.
                    val (a, path) = f.fileNow("${Ids.message(acct, "m1")}:a:1")!!
                    assertEquals("m1.pdf", a.name)
                    assertEquals("PDF", Files.readString(path))
                    val asked = attachmentGets.size
                    f.fileNow("${Ids.message(acct, "m1")}:a:1")
                    assertEquals(asked, attachmentGets.size)
                }
            }
        }
        assertEquals(setOf("GET"), methods)
    }

    @Test
    fun `a stop ends the files ahead between files, as on signing out`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, batch = 10).use { f ->
                while (f.backfill(acct) > 0) Unit
                attachmentGets.clear()
                f.preload(acct, stop = { attachmentGets.isNotEmpty() })
                assertEquals(1, attachmentGets.size)
            }
        }
    }

    @Test
    fun `the search index is built again from the graph when it is missing`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, null, batch = 10).use { it.runOnce(acct) }
            SearchIndex(dir.resolve("fresh.db")).use { index ->
                assertEquals(0, index.count())
                fetcher(store, index).use { it.runOnce(acct) }
                assertEquals(6, index.count())
            }
        }
    }

    @Test
    fun `a search index stopped part way through being built is built in full the next time`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, null, batch = 10).use { it.runOnce(acct) }
            // As a build stopped after its first page: some bodies in, the rest not.
            SearchIndex(dir.resolve("fresh.db")).use { it.index(store.bodies(store.bodyIds().take(2)).values) }
            SearchIndex(dir.resolve("fresh.db")).use { index ->
                assertEquals(2, index.count())
                fetcher(store, index).use { it.runOnce(acct) }
                assertEquals(6, index.count())
            }
        }
    }

    @Test
    fun `an index built again has every file, though one was indexed before it began (#610)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, null, batch = 10).use { it.runOnce(acct) }
            SearchIndex(dir.resolve("fresh.db")).use { index ->
                val f = fetcher(store, index)
                // As a message opened in the first moments has its own.
                f.searchedBy(store.bodies(listOf(Ids.message(acct, "m6"))).values.toList())
                assertEquals(1, index.fileCount())
                f.use { it.runOnce(acct) }
                assertEquals(6, index.fileCount())
                assertEquals(listOf("${Ids.message(acct, "m2")}:a:1"), index.searchFiles("m2", 5, null, null).map { it.attachmentId })
            }
        }
    }

    @Test
    fun `an index built again has the file of a message with no words (#610)`() {
        // As a scanner sends one: the file, and nothing else.
        payloads["m2"] = Parts.part("", "application/pdf", filename = "scan.pdf", headers = mapOf("Content-Disposition" to "attachment"), attachmentId = "att-m2", size = 3)
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            // By their name, and by their message's sender.
            fun found(index: SearchIndex) = listOf("scan", "ada").map { q -> index.searchFiles(q, 10, null, null).map { it.copy(score = 0.0) }.toSet() }
            val fetched = SearchIndex(dir.resolve("search.db")).use { index ->
                fetcher(store, index, batch = 10).use { it.runOnce(acct) }
                found(index)
            }
            assertEquals(listOf(1, 5), fetched.map { it.size })
            assertTrue(store.bodies(listOf(Ids.message(acct, "m2"))).isEmpty())
            SearchIndex(dir.resolve("fresh.db")).use { index ->
                fetcher(store, index).use { it.runOnce(acct) }
                assertEquals(fetched, found(index))
                assertEquals(6, index.fileCount())
            }
        }
    }

    @Test
    fun `an index from before messages' times were kept is searched while it is dated again (#285)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, null, batch = 10).use { it.runOnce(acct) }
            val file = dir.resolve("old.db")
            SearchIndex(file).use { it.index(store.bodies(store.bodyIds()).values) }
            // As the index was: no `at`.
            java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
                c.createStatement().use { st ->
                    st.execute("CREATE TABLE old AS SELECT rowid, mid, tid FROM doc")
                    st.execute("DROP TABLE doc")
                    st.execute("CREATE TABLE doc (rowid INTEGER PRIMARY KEY, mid TEXT NOT NULL UNIQUE, tid TEXT NOT NULL)")
                    st.execute("INSERT INTO doc SELECT * FROM old")
                    st.execute("DROP TABLE old")
                    st.execute("PRAGMA user_version = 0")
                }
            }
            SearchIndex(file).use { index ->
                // Opened, before it is built again: still found.
                assertEquals(6, index.count())
                assertEquals(listOf(Ids.message(acct, "m4")), index.ranking("m4", now).next(5)!!.map { it.messageId })
                fetcher(store, index).use { it.runOnce(acct) }
                // Dated again: of the six alike, the newest first.
                assertEquals(listOf("m6", "m5", "m4", "m3", "m2", "m1").map { Ids.message(acct, it) }, index.ranking("words", now).next(10)!!.map { it.messageId })
            }
        }
    }

    private fun fileOf(store: MailStore, id: String) = store.attachment("${Ids.message(acct, id)}:a:1")!!

    @Test
    fun `Download all fetches every file ahead, only when opened none`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            var choice = Download.OPENED
            fetcher(store, batch = 10, download = { choice }).use { f ->
                f.runOnce(acct)
                assertTrue(store.unbodied(acct, 10).isEmpty())
                assertTrue(attachmentGets.isEmpty())
                assertEquals(0, store.contentCounts(acct).files)

                choice = Download.ALL
                f.runOnce(acct)
                assertEquals(6, store.contentCounts(acct).files)
                // Newest first.
                assertEquals(listOf("m6", "m5", "m4", "m3", "m2", "m1"), attachmentGets.map { it.substringBefore('/') }.distinct())
            }
        }
    }

    @Test
    fun `Download all fetches the recent files ahead as soon as the bodies reach past them, as Recent does`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, batch = 2, download = { Download.ALL }).use { f ->
                f.runOnce(acct)
                assertEquals(6, store.contentCounts(acct).files)
                // m1's body, the oldest, comes after the recent files, not after every body.
                assertTrue(events.indexOf("file m6") in 0 until events.indexOf("body m1"), events.toString())
            }
        }
    }

    @Test
    fun `nothing is fetched ahead while the disk is nearly full`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, batch = 10, download = { Download.ALL }, free = Preload.FREE_FLOOR_BYTES - 1).use { f ->
                f.runOnce(acct)
                assertTrue(attachmentGets.isEmpty())
                // Opened, it is still fetched.
                assertNotNull(f.fileNow(fileOf(store, "m6").id))
            }
        }
    }

    @Test
    fun `files fetched ahead get their thumbnails, and with only when opened a file gets its own when first opened`() {
        fileBytes["m6"] = org.liberationdata.mail.store.Samples.picture(800, 600)
        fileBytes["m1"] = org.liberationdata.mail.store.Samples.pdf()
        MailStore(dir.resolve("mail.db")).use { store ->
            seed(store)
            fetcher(store, batch = 10).use { it.runOnce(acct) }
            // m6's picture: fetched ahead, with a thumbnail. m5's "PDF" won't draw: marked, not tried again.
            assertNotNull(fileOf(store, "m6").thumbPath)
            assertEquals(true, fileOf(store, "m5").noThumb)
            assertNull(fileOf(store, "m1").localPath)

            fetcher(store, batch = 10, download = { Download.OPENED }).use { f ->
                f.runOnce(acct)
                assertNull(fileOf(store, "m1").thumbPath)
                assertNotNull(f.fileNow(fileOf(store, "m1").id))
                // Made just after the file is given.
                val until = System.currentTimeMillis() + 15_000
                while (fileOf(store, "m1").thumbPath == null && System.currentTimeMillis() < until) Thread.sleep(20)
                assertNotNull(fileOf(store, "m1").thumbPath)
            }
        }
    }
}
