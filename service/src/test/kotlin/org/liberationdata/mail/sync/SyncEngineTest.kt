package org.liberationdata.mail.sync

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.SignedIn
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.conversationOf
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The sync against a made-up Gmail on localhost: a first sync, one stopped partway and run again, and incremental
 * sync from history. The fake answers only GETs, as the real client only sends them.
 */
class SyncEngineTest {
    private val json = jacksonObjectMapper()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val dir: Path = Files.createTempDirectory("sync-test")
    private val methods = ConcurrentHashMap.newKeySet<String>()
    private val gets = ConcurrentHashMap<String, AtomicInteger>()

    /** The mailbox: id to (thread, labels, internalDate). */
    private val mailbox = LinkedHashMap<String, Triple<String, List<String>, Long>>()
    private var historyId = 500L
    private var history: List<Map<String, Any>> = emptyList()
    private var failOn: String? = null
    private var busy = false
    /** Gmail keeps history from here on; an older startHistoryId is answered 404. */
    private var historyFloor = 0L
    /** A message's own From, and its Authentication-Results headers topmost first, where a test gives them. */
    private val toOf = HashMap<String, String>()
    private val fromOf = HashMap<String, String>()
    private val authOf = HashMap<String, List<String>>()

    init {
        for (i in 1..23) mailbox["m$i"] = Triple("t${(i + 1) / 2}", listOf("INBOX") + if (i % 3 == 0) listOf("UNREAD") else emptyList(), i * 1000L)
        server.createContext("/gmail") { ex -> ex.use { handle(it) } }
        server.start()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun handle(ex: HttpExchange) {
        methods += ex.requestMethod
        val path = ex.requestURI.path.removePrefix("/gmail")
        val q = ex.requestURI.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }
            .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
        val body: Any? = when {
            path == "/profile" -> mapOf("emailAddress" to "me@example.com", "messagesTotal" to mailbox.size, "threadsTotal" to mailbox.values.map { it.first }.toSet().size, "historyId" to historyId.toString())
            path == "/labels" -> mapOf("labels" to listOf(mapOf("id" to "INBOX", "name" to "INBOX", "type" to "system"), mapOf("id" to "Label_1", "name" to "Receipts", "type" to "user")))
            path == "/messages" -> {
                val ids = mailbox.entries.filter { q["labelIds"] == null || q["labelIds"] in it.value.second }.sortedByDescending { it.value.third }.map { it.key }
                val from = q["pageToken"]?.toInt() ?: 0
                val size = q["maxResults"]!!.toInt()
                val page = ids.drop(from).take(size)
                mapOf("messages" to page.map { mapOf("id" to it, "threadId" to mailbox[it]!!.first) }) +
                    if (from + size < ids.size) mapOf("nextPageToken" to (from + size).toString()) else emptyMap()
            }
            path.startsWith("/messages/") -> {
                val id = path.removePrefix("/messages/")
                gets.getOrPut(id) { AtomicInteger() }.incrementAndGet()
                if (busy) return reply(ex, 503, mapOf("error" to mapOf("code" to 503)))
                if (id == failOn) return reply(ex, 403, mapOf("error" to mapOf("code" to 403, "errors" to listOf(mapOf("reason" to "forbidden")))))
                if (id == "m7") return reply(ex, 400, mapOf("error" to mapOf("code" to 400, "errors" to listOf(mapOf("reason" to "failedPrecondition")))))
                val (thread, labels, at) = mailbox[id] ?: return reply(ex, 404, mapOf("error" to mapOf("code" to 404)))
                mapOf(
                    "id" to id, "threadId" to thread, "labelIds" to labels, "snippet" to "snippet $id", "internalDate" to at.toString(), "sizeEstimate" to 100,
                    "payload" to mapOf("mimeType" to "text/plain", "headers" to authOf[id].orEmpty().map { mapOf("name" to "Authentication-Results", "value" to it) } + listOf(
                        mapOf("name" to "From", "value" to (fromOf[id] ?: "Sender ${id.drop(1).toInt() % 4} <s${id.drop(1).toInt() % 4}@example.org>")),
                        mapOf("name" to "To", "value" to (toOf[id] ?: "me@example.com")),
                        mapOf("name" to "Subject", "value" to "Thread $thread"),
                        mapOf("name" to "Message-ID", "value" to "<$id@example.org>"),
                    ) + (id.drop(1).toInt().takeIf { it % 2 == 0 }?.let { listOf(mapOf("name" to "In-Reply-To", "value" to "<m${it - 1}@example.org>")) } ?: emptyList())),
                )
            }
            path == "/history" -> {
                if (q["startHistoryId"]!!.toLong() < historyFloor) return reply(ex, 404, mapOf("error" to mapOf("code" to 404)))
                mapOf("history" to history, "historyId" to historyId.toString())
            }
            else -> return reply(ex, 404, null)
        }
        reply(ex, 200, body)
    }

    private fun reply(ex: HttpExchange, status: Int, body: Any?) {
        val bytes = json.writeValueAsBytes(body)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    /** Every message the engine said arrived, in the order told. */
    private val arrived = Collections.synchronizedList(mutableListOf<String>())

    private fun client(): GmailClient {
        val token = dir.resolve("token.json")
        if (!Files.exists(token)) Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        return GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
    }

    private fun engine(store: MailStore, stop: () -> Boolean = { false }, threadingPerRun: Int = 1000, log: (String) -> Unit = {}, number: Int = 1, logEvery: Int = 2000, clock: () -> Long = System::currentTimeMillis): SyncEngine {
        val gmail = client()
        return SyncEngine(gmail, store, concurrency = 3, batchSize = 5, log = log, pageSize = 4, stop = stop, arrived = { _, ms -> arrived += ms.map { it.node.providerId } }, threadingPerRun = threadingPerRun, forget = ForgetsBeside(store), number = { number }, logEvery = logEvery, clock = clock)
    }

    private val acct = Ids.account("me@example.com")

    @Test
    fun `a first sync keeps each message's Message-ID and links a reply to what it answers`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            engine(store).run()
            assertEquals(listOf(Ids.message(acct, "m5")), store.copiesOf("m5@example.org"))
            assertEquals("m5@example.org", store.answers("m6@example.org"))
            assertEquals(0L, store.threadingUnreadCount(acct))
        }
    }

    @Test
    fun `a signed-in Gmail account's new mail is told as arrived, never its first sync's`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val told = Collections.synchronizedList(mutableListOf<String>())
            store.changes.listen { kind, ids -> if (kind == Changes.Kind.ARRIVED) told += ids }
            // Received as the first sync runs, but brought by it.
            mailbox["m23"] = mailbox["m23"]!!.copy(second = listOf("INBOX", "UNREAD"), third = System.currentTimeMillis())
            val accounts = Accounts(
                store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
                gmailFor = { GmailClient(OAuthToken(it), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail") },
                signIn = null, log = {},
            )
            accounts.migrate(dir.resolve("no-token.json"))
            val token = json.createObjectNode().put("token", "t").put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("account", "me@example.com")
            accounts.add(SignedIn("me@example.com", token))
            val run = accounts.run(acct)!!
            fun synced(historyId: String) {
                val until = System.currentTimeMillis() + 10_000
                while (store.account(acct)?.historyId != historyId || run.engine.progress.running) {
                    assertTrue(System.currentTimeMillis() < until, "not synced to $historyId: ${run.engine.progress.lastError}")
                    Thread.sleep(20)
                }
            }
            try {
                synced("500")
                assertEquals(emptyList(), told.toList())
                mailbox["m24"] = Triple("t12", listOf("INBOX", "UNREAD"), System.currentTimeMillis())
                history = listOf(mapOf("id" to "501", "messagesAdded" to listOf(mapOf("message" to mapOf("id" to "m24", "threadId" to "t12")))))
                historyId = 501
                run.syncSoon()
                synced("501")
                assertEquals(listOf(Ids.thread(acct, "t12")), told.toList())
            } finally {
                assertTrue(accounts.remove(acct))
            }
        }
    }

    @Test
    fun `messages stored before Mail kept threading headers have them read again, a capped number a run`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            // Messages as an older Mail stored them: fetched, no threading headers read; the account is in step.
            val old = storeAsBefore(store)
            assertEquals(old.size.toLong(), store.threadingUnreadCount(acct))
            // Gmail's message 3 is gone since, and it refuses message 7: each is marked read, so it isn't asked for again.
            mailbox.remove("m3")
            val engine = engine(store, threadingPerRun = 12)
            assertEquals(null, engine.progress.threadingLeft, "not counted before a run")
            engine.run()
            assertEquals(old.size - 12L, store.threadingUnreadCount(acct), "a run reads at most its cap")
            assertEquals(old.size - 12L, engine.progress.threadingLeft, "the status's count, kept by the run")
            engine.run()
            assertEquals(0L, store.threadingUnreadCount(acct))
            assertEquals(0L, engine.progress.threadingLeft)
            assertEquals("m1@example.org", store.answers("m2@example.org"))
            assertEquals(emptyList(), store.copiesOf("m3@example.org"))
            assertEquals(emptyList(), store.copiesOf("m7@example.org"))
            assertEquals(1, gets["m7"]!!.get())
            assertEquals(setOf("GET"), methods, "read-only")
            // Once every message has them, a run asks Gmail for none.
            val before = gets.values.sumOf { it.get() }
            engine(store).run()
            assertEquals(before, gets.values.sumOf { it.get() })
        }
    }

    @Test
    fun `drafts stored before Mail kept the message they answer have their headers read again, and no other mail`() {
        mailbox["m2"] = mailbox["m2"]!!.copy(second = listOf("DRAFT"))
        MailStore(dir.resolve("mail.db")).use { store ->
            engine(store).run()
            // As a Mail from before answersId left it, and the next start's check finds it (#362).
            store.execForTest("MATCH (m:Message) SET m.answersId = null")
            store.keepReads()
            fun answers(id: String) = store.messages(listOf(Ids.message(acct, id))).single().answersId
            val before = gets.mapValues { it.value.get() }
            engine(store).run()
            assertEquals("m1@example.org", answers("m2"))
            assertEquals(null, answers("m4"))
            assertEquals(setOf("m2"), gets.filter { it.value.get() != before[it.key] }.keys)
            // Gone from Gmail, or refused: not asked for again.
            store.execForTest("MATCH (m:Message) SET m.answersId = null")
            store.keepReads()
            mailbox.remove("m2")
            engine(store).run()
            assertEquals(0L, store.threadingUnreadCount(acct))
        }
    }

    @Test
    fun `a run stopped while reading threading headers keeps the batches it wrote, and the next run carries on`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val old = storeAsBefore(store)
            // Stopped once the second batch of five is asked for: the first is written, the second is not.
            assertFailsWith<SyncStoppedException> { engine(store, stop = { gets.size > 5 }).run() }
            assertEquals(old.size - 5L, store.threadingUnreadCount(acct))
            engine(store).run()
            assertEquals(0L, store.threadingUnreadCount(acct))
            assertTrue(gets.values.all { it.get() <= 2 }, "asked again: $gets")
        }
    }

    @Test
    fun `once every message's headers are read, a run logs how conversations differ from Gmail's threads, counts only, once`() {
        // m24 answers m23 from a thread of its own (Gmail split it off); m25 is in t1 and answers nothing there.
        mailbox["m24"] = Triple("t99", listOf("INBOX"), 24_000L)
        mailbox["m25"] = Triple("t1", listOf("INBOX"), 25_000L)
        val lines = Collections.synchronizedList(mutableListOf<String>())
        MailStore(dir.resolve("mail.db")).use { store ->
            val engine = engine(store, log = lines::add)
            engine.run()
            engine.run()
            val compared = lines.filter { "against Gmail's" in it }
            assertEquals(listOf("Threads from headers against Gmail's: of 13 threads, 2 are joined with another of this account's, 1 hold messages no header links"), compared)
        }
    }

    @Test
    fun `an account stored before subjects were keyed has its replies joined by subject once`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            storeAsBefore(store)
            val lines = Collections.synchronizedList(mutableListOf<String>())
            engine(store, log = lines::add).run()
            assertEquals(true, store.account(acct)!!.subjectsJoined)
            assertEquals(1, lines.count { "by their subjects" in it })
            engine(store, log = lines::add).run()
            assertEquals(1, lines.count { "by their subjects" in it }, "once")
        }
    }

    @Test
    fun `a sync round of mixed mail - only domains Gmail's own header passed are looked up, at most 25 a round`() {
        // m1 passed; m2 failed; m3 has no header; m4 failed at Gmail with a forged pass below it; m5 passed for
        // another domain than its From; m6 is a pass from a header that isn't Gmail's; m8 the user sent.
        val gmail = { d: String, r: String -> "mx.google.com; dkim=pass header.i=@$d; dmarc=$r (p=REJECT) header.from=$d" }
        fromOf += mapOf("m1" to "a@pass.example", "m2" to "b@fail.example", "m3" to "c@none.example", "m4" to "d@spoof.example", "m5" to "e@from.example", "m6" to "f@other.example", "m8" to "g@sent.example")
        authOf += mapOf(
            "m1" to listOf(gmail("pass.example", "pass")),
            "m2" to listOf(gmail("fail.example", "fail")),
            "m4" to listOf(gmail("spoof.example", "fail"), gmail("spoof.example", "pass")),
            "m5" to listOf(gmail("elsewhere.example", "pass")),
            "m6" to listOf("mx.example.net; dmarc=pass header.from=other.example"),
            "m8" to listOf(gmail("sent.example", "pass")),
        )
        mailbox["m8"] = mailbox["m8"]!!.copy(second = listOf("SENT"))
        // Thirty more that passed, each its own domain: more than one round looks up.
        for (i in 30 until 60) {
            mailbox["m$i"] = Triple("t$i", listOf("INBOX"), i * 1000L)
            fromOf["m$i"] = "news@brand$i.example"
            authOf["m$i"] = listOf(gmail("brand$i.example", "pass"))
        }
        MailStore(dir.resolve("mail.db")).use { store ->
            engine(store).run()
            val asked = Collections.synchronizedList(mutableListOf<String>())
            val files = org.liberationdata.mail.store.ContentFiles(dir)
            val ca = org.liberationdata.mail.pictures.TestMarks()
            val pictures = org.liberationdata.mail.pictures.SenderPictures(
                store, files, enabled = { true },
                dns = { name -> asked += name; org.liberationdata.mail.pictures.TxtAnswer.None },
                marks = { error("never fetched: no policy") },
                certificates = org.liberationdata.mail.pictures.MarkCertificates(ca.anchors, ca.crls()), log = {},
            )
            val domains = (30 until 60).map { "brand$it.example" } + "pass.example"
            assertEquals(domains.sorted(), store.dmarcDomains(acct).sorted())
            assertEquals(25, pictures.refresh(acct))
            assertEquals(6, pictures.refresh(acct))
            assertEquals(0, pictures.refresh(acct))
            assertEquals(domains.map { "_dmarc.$it" }.sorted(), asked.sorted())
        }
    }

    @Test
    fun `a stop within a batch of headers ends it there, storing none of it`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            assertFailsWith<SyncStoppedException> { engine(store, stop = { gets.size >= 2 }).run() }
            assertTrue(gets.size < 5, "the batch of five went on: $gets")
            assertEquals(0, store.counts(acct).fetched)
            engine(store).run()
            assertEquals(0L, store.threadingUnreadCount(acct))
        }
    }

    /** Every message in the mailbox as an older Mail stored it: fetched, no threading headers read; the account in step. */
    private fun storeAsBefore(store: MailStore): List<MessageNode> {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com", phase = "ready", historyId = historyId.toString()))
        val old = mailbox.entries.mapIndexed { i, (id, m) ->
            MessageNode(id = Ids.message(acct, id), account = acct, providerId = id, threadId = Ids.thread(acct, m.first), fetched = true, listOrder = i.toLong(), at = m.third, labelIds = m.second, subject = "Thread ${m.first}")
        }
        store.saveStubs(acct, old)
        store.saveFetched(acct, old.map { ParsedMessage(it, null, emptyList(), emptyList()) })
        return old
    }

    @Test
    fun `a stop (signing out) ends the run between pages, writing no more and recording no error`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            // Stopped once the first page of 4 is listed: the next page isn't asked for, and nothing is fetched.
            val engine = engine(store, stop = { store.counts(acct).messages >= 4 })
            assertFailsWith<SyncStoppedException> { engine.run() }
            assertEquals(4, store.counts(acct).messages)
            assertEquals(0, store.counts(acct).fetched)
            assertEquals(null, engine.progress.lastError)
            assertTrue(gets.isEmpty(), "no message fetched: $gets")
            // Run again without the stop: it carries on to the whole mailbox.
            engine(store).run()
            assertEquals(23, store.counts(acct).messages)
        }
    }

    @Test
    fun `the log says how far a first sync is by the clock since the run began, and whose by a number`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val logged = Collections.synchronizedList(mutableListOf<String>())
            // Each message asked for takes a second.
            val engine = engine(store, log = { logged += it }, number = 2, logEvery = 10, clock = { gets.values.sumOf { it.get() } * 1000L })
            fun lines() = logged.filter { it.startsWith("Fetched") }.also { logged.clear() }
            fun line(n: Int, left: Long) = "Fetched $n headers of account 2 this run (%.1f/s since it began), $left left; quota rate 1000000 units/s".format(1.0)
            for (i in 24..40) mailbox["m$i"] = Triple("t$i", listOf("INBOX"), i * 1000L)
            // The newest eight came with the listing. The last of its batch: none of this run's requests is still on its way when it ends, to be counted by the next one's clock.
            failOn = "m18"
            assertFailsWith<Exception> { engine.run() }
            assertEquals(listOf(line(10, 22)), lines())
            // Carried on by the same engine and counted afresh: not what the run before fetched, over this one's time.
            failOn = null
            // The last batch that came may still be on its way into the store.
            val until = System.currentTimeMillis() + 10_000
            while (store.unfetchedCount(acct) > 22) {
                assertTrue(System.currentTimeMillis() < until)
                Thread.sleep(5)
            }
            engine.run()
            assertEquals(listOf(line(10, 12), line(20, 2)), lines())
        }
    }

    @Test
    fun `a message Gmail refuses among the newest is asked for once, whatever is listed again, and an empty mailbox is done at once`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            // m7 is on the first page of three.
            mailbox.keys.removeAll((10..23).map { "m$it" }.toSet())
            engine(store).run()
            assertEquals(9, gets.size)
            assertEquals(1, store.counts(acct).unfetchable)
            historyId = 700
            historyFloor = 700
            engine(store).run()
            assertTrue(gets.values.all { it.get() == 1 }, "$gets")
            assertEquals("ready", store.account(acct)!!.phase)
            assertEquals(emptyList(), arrived.toList())
        }
        mailbox.clear()
        MailStore(dir.resolve("empty.db")).use { store ->
            engine(store).run()
            assertEquals("ready", store.account(acct)!!.phase)
            assertEquals(0, store.counts(acct).messages)
        }
    }

    @Test
    fun `first sync, stopped partway and run again, then incremental`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            // Stopped partway: one message fails to fetch, after some batches were written.
            failOn = "m4"
            assertFailsWith<Exception> { engine(store).run() }
            val partial = store.counts(acct)
            assertEquals(23, partial.messages)
            assertTrue(partial.fetched in 1..22, "some fetched: ${partial.fetched}")
            assertEquals("fetching", store.account(acct)!!.phase)

            // Run again: it carries on, and fetches nothing twice but the batch that failed.
            failOn = null
            engine(store).run()
            val c = store.counts(acct)
            assertEquals(23, c.messages)
            // m7, which Gmail refuses for good, is skipped and kept as a stub, not asked for again.
            assertEquals(22, c.fetched)
            assertEquals(1, c.unfetchable)
            assertEquals(12, c.threads)
            assertTrue(gets.filterKeys { it != "m4" }.values.all { it.get() <= 2 }, "refetched: $gets")
            val a = store.account(acct)!!
            assertEquals("ready", a.phase)
            assertEquals("500", a.historyId)

            val inbox = store.threads(acct, Place.INBOX, 100, null)
            assertEquals(12, inbox.size)
            assertEquals("t12", inbox.first().providerId) // newest first
            assertEquals(1, inbox.first().messageCount) // m23 alone
            assertEquals(2, inbox.last().messageCount)

            // Incremental: a new message, one archived, one deleted, one read.
            mailbox["m24"] = Triple("t1", listOf("INBOX", "UNREAD"), 24_000L)
            mailbox["m22"] = mailbox["m22"]!!.copy(second = emptyList())
            mailbox.remove("m1")
            historyId = 600
            history = listOf(
                mapOf("id" to "501", "messagesAdded" to listOf(mapOf("message" to mapOf("id" to "m24", "threadId" to "t1")))),
                mapOf("id" to "502", "labelsRemoved" to listOf(mapOf("message" to mapOf("id" to "m22", "threadId" to "t11"), "labelIds" to listOf("INBOX")))),
                mapOf("id" to "503", "messagesDeleted" to listOf(mapOf("message" to mapOf("id" to "m1", "threadId" to "t1")))),
                mapOf("id" to "504", "labelsRemoved" to listOf(mapOf("message" to mapOf("id" to "m21", "threadId" to "t11"), "labelIds" to listOf("UNREAD", "INBOX")))),
            )
            engine(store).run()
            assertEquals("600", store.account(acct)!!.historyId)
            val after = store.threads(acct, Place.INBOX, 100, null).associateBy { it.providerId }
            assertEquals(listOf("t1"), after.keys.take(1)) // m24 is the newest now
            assertEquals(2, after["t1"]!!.messageCount) // m1 gone, m2 and m24
            assertEquals(true, after["t1"]!!.unread)
            assertTrue("t11" !in after) // both its messages left the inbox
            assertEquals(listOf("t11"), store.threads(acct, Place.ARCHIVE, 100, null).map { it.providerId })
            assertEquals(22, store.counts(acct).fetched)
            // Only the incremental sync's new message was told of, never the first sync's, nor a label change.
            assertEquals(listOf("m24"), arrived)
            // Incremental sync keeps the threading headers too.
            assertEquals(listOf(Ids.message(acct, "m24")), store.copiesOf("m24@example.org"))
            assertEquals("m23@example.org", store.answers("m24@example.org"))

            // Gmail's history too old: everything again, matched to what is stored, nothing added twice, and what
            // is no longer in the mailbox (m23, gone with no history to say so) is gone from the store too.
            mailbox.remove("m23")
            historyId = 700
            historyFloor = 700
            history = emptyList()
            val before = gets.values.sumOf { it.get() }
            engine(store).run()
            assertEquals("ready", store.account(acct)!!.phase)
            assertEquals(22, store.counts(acct).messages)
            assertEquals(21, store.counts(acct).fetched)
            assertTrue(store.threads(acct, Place.INBOX, 100, null).none { it.providerId == "t12" } || store.thread(Ids.thread(acct, "t12")) == null)
            // Fetched messages are not fetched again by a resync: their labels are listed instead.
            assertEquals(before, gets.values.sumOf { it.get() })
            assertEquals("700", store.account(acct)!!.historyId)
            assertEquals(listOf("m24"), arrived) // a resync is a first sync again
        }
        // Only ever GETs.
        assertEquals(setOf("GET"), methods)
    }

    @Test
    fun `labels Gmail's history changed, more than one write sets, are all changed whatever sets some between two`() {
        for (i in 24..2 * SHORT_WRITE) mailbox["m$i"] = Triple("t$i", listOf("INBOX"), i * 1000L)
        MailStore(dir.resolve("mail.db")).use { store ->
            engine(store).run()
            val changed = (8..2 * SHORT_WRITE).map { "m$it" }
            val last = Ids.message(acct, changed.last())
            // Set here once the first of them are written, from labels that don't have Gmail's change yet.
            var between = false
            store.changes.listen { kind, _ ->
                if (kind == Changes.Kind.MAIL && !between) {
                    between = true
                    store.setLabels(acct, mapOf(last to store.labelsOf(listOf(last)).getValue(last) + "UNREAD"))
                }
            }
            history = listOf(mapOf("id" to "501", "labelsAdded" to changed.map { mapOf("message" to mapOf("id" to it, "threadId" to mailbox[it]!!.first), "labelIds" to listOf("STARRED")) }))
            historyId = 501
            engine(store).run()
            assertTrue(between)
            assertEquals("501", store.account(acct)!!.historyId)
            val now = store.labelsOf(changed.map { Ids.message(acct, it) })
            assertEquals(changed.size, now.size)
            assertEquals(emptySet(), now.filterValues { "STARRED" !in it }.keys)
            assertEquals(setOf("INBOX", "UNREAD", "STARRED"), now[last])
        }
    }

    @Test
    fun `new mail stored before a stop between two writes is told as arrived, and the rest by the next run`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            engine(store).run()
            val new = (101..100 + SHORT_WRITE + 10).map { "m$it" }
            for (id in new) mailbox[id] = Triple("t$id", listOf("INBOX", "UNREAD"), id.drop(1).toLong() * 1000)
            history = listOf(mapOf("id" to "501", "messagesAdded" to new.map { mapOf("message" to mapOf("id" to it, "threadId" to "t$it")) }))
            historyId = 501
            var stopped = false
            val told = ArrayList<List<String>>()
            fun run() = SyncEngine(client(), store, stop = { stopped }, arrived = { _, ms -> told += ms.map { it.node.providerId } }, log = {}).run()
            store.changes.listen { kind, _ -> if (kind == Changes.Kind.MAIL && told.isEmpty()) stopped = true }
            assertFailsWith<SyncStoppedException> { run() }
            assertEquals(listOf(SHORT_WRITE), told.map { it.size })
            stopped = false
            run()
            assertEquals(listOf(SHORT_WRITE, 10), told.map { it.size })
            assertEquals(new.toSet(), told.flatten().toSet())
        }
    }

    @Test
    fun `names read again aren't stored on a message that has moved meanwhile`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            engine(store).run()
            store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
            val m = store.unnamed(acct, 1).single()
            store.saveNames(listOf(Triple(m.copy(providerId = "elsewhere"), listOf("X"), emptyList())))
            assertEquals(m, store.unnamed(acct, 1).single())
        }
    }

    @Test
    fun `mail stored before Mail kept what it calls those it went to has its To and Cc read again, once, and never in a round (#104, #376)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            engine(store).run()
            store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
            val all = store.unnamed(acct, 1000)
            assertEquals(store.held(acct).filter { it.fetched }.size, all.size)
            toOf["m1"] = "Me at work <me@example.com>"
            mailbox.remove("m3")
            gets.clear()
            engine(store).run()
            assertTrue(gets.isEmpty(), "never in a round")
            val names = NamesAgain(store, acct, GmailNames(client()))
            // Stopped (signed out of) while it asks: nothing of that is stored.
            assertFailsWith<SyncStoppedException> { names.run({ gets.isNotEmpty() }) {} }
            assertEquals(all.size, store.unnamed(acct, 1000).size)
            gets.clear()
            // Before every question it waits for the sync to rest.
            var rests = 0
            names.run({ false }) { rests++ }
            assertEquals(0, store.unnamed(acct, 1000).size)
            assertTrue(rests >= all.size, "$rests")
            assertEquals(listOf("Me at work"), store.messages(listOf(Ids.message(acct, "m1"))).single().toNames)
            assertEquals(listOf(""), store.messages(listOf(Ids.message(acct, "m2"))).single().toNames)
            assertTrue(gets.values.all { it.get() == 1 }, "each asked for once")
            assertEquals(setOf("GET"), methods, "read-only")
        }
    }

    @Test
    fun `Gmail failing is asked three times for a message's names, not on into the next round (#376)`() {
        busy = true
        assertEquals(503, assertFailsWith<GmailException> { client().recipientHeaders("m1") }.status)
        assertEquals(3, gets["m1"]?.get())
    }

    @Test
    fun `names that can't be stored (the disk is full) are tried again, then passed over until the next start (#376)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            engine(store).run()
            store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
            // As one that went to nobody: stored without asking.
            store.execForTest("MATCH (m:Message {id: \$id}) SET m.toEmails = null, m.ccEmails = null", mapOf("id" to Ids.message(acct, "m1")))
            val all = store.unnamed(acct, 1000).size
            val logged = mutableListOf<String>()
            fun read() = NamesAgain(store, acct, GmailNames(client()), log = { logged += it }, retryMillis = 1).run({ false }) {}
            var failing = Int.MAX_VALUE
            store.arriving = { if (failing-- > 0) throw IllegalStateException("the disk is full") }
            read()
            assertEquals(all, store.unnamed(acct, 1000).size)
            assertEquals(2 * all, logged.size, "each tried twice")
            failing = 1
            read()
            assertEquals(0, store.unnamed(acct, 1000).size)
        }
    }

    @Test
    fun `signing out that stopped partway, wherever, and signed in to again, ends with exactly Gmail's mail (#678)`() {
        // Stopped with how far the sync had got forgotten and nothing deleted yet; then after one part, and after three.
        for (parts in listOf(0, 1, 3)) MailStore(dir.resolve("mail-$parts.db")).use { store ->
            engine(store).run()
            store.splitOff(Ids.message(acct, "m4"))
            store.splitOff(Ids.message(acct, "m22"))
            var n = 0
            assertFailsWith<IllegalStateException> {
                store.removeMessages(acct, batch = 4, named = { if (parts == 0) error("stopped") }) { _, _ -> if (++n == parts) error("stopped") }
            }
            val before = mailbox.toMap()
            // Meanwhile, in no history Mail asks for: one read, one deleted, one come.
            mailbox["m3"] = mailbox["m3"]!!.copy(second = listOf("INBOX"))
            mailbox.remove("m10")
            mailbox["m24"] = Triple("t9", listOf("INBOX", "UNREAD"), 24_000L)
            historyId++
            try {
                engine(store).run()
                // In the same run, its sums not put right yet, the pages and the sync's own reads are.
                assertEquals(store.threadsScanned(acct, Place.INBOX, 100, null).map { it.id }, store.threads(acct, Place.INBOX, 100, null).map { it.id })
                assertEquals(store.unbodiedScanned(acct, 100).map { it.id }, store.unbodied(acct, 100).map { it.id })
                store.correspondents(acct)
                store.keepListings(); store.keepPeople(); store.keepReads()
                assertEquals((mailbox.keys - "m7").sorted(), store.labelsOf(store.held(acct).map { it.id }).keys.map { it.substringAfterLast(':') }.sorted())
                for ((id, m) in mailbox) if (id != "m7") assertEquals(m.second.toSet(), store.labelsOf(listOf(Ids.message(acct, id))).values.single(), "$parts: $id")
                assertEquals(store.placeCountScanned(acct, Place.INBOX), store.placeCount(acct, Place.INBOX))
                assertEquals(store.threadsScanned(acct, Place.INBOX, 100, null).size.toLong(), store.placeCount(acct, Place.INBOX))
                assertEquals(mailbox.size - 1L, store.correspondents(acct).first.sumOf { it.count }.toLong())
                // What the person split off is apart still.
                for ((a, b) in listOf("m3" to "m4", "m21" to "m22")) {
                    val (x, y) = listOf(a, b).map { store.messages(listOf(Ids.message(acct, it))).single().threadId }
                    assertTrue(x != y && store.thread(x)!!.conversationOf != store.thread(y)!!.conversationOf, "$parts: $a and $b")
                }
            } finally {
                mailbox.clear()
                mailbox += before
            }
        }
    }
}
