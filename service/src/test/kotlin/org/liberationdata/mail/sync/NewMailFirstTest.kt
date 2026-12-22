package org.liberationdata.mail.sync

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.SignedIn
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.HistoryExpiredException
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.ThreadChanges
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A made-up Gmail on localhost that keeps its own history: mail arrives, changes and is deleted while it is listed and
 * fetched. Its clock goes ten minutes on with each change.
 */
private class ChangingGmail(messages: Int, private val email: String = "me@example.com") : AutoCloseable {
    class Message(val id: String, val at: Long, var labels: Set<String>, val arrived: Boolean, /** The historyId before it. */ val since: Long)
    private class Event(val id: Long, val message: String, val kind: String, val labels: Set<String> = emptySet())

    private val json = jacksonObjectMapper()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val threads = Executors.newCachedThreadPool()
    val base = "http://127.0.0.1:${server.address.port}/gmail"
    val mailbox = LinkedHashMap<String, Message>()
    private val events = mutableListOf<Event>()
    private var made = 0
    var now = 1_000_000_000_000L
        private set
    var historyId = 1000L
        private set
    /** Gmail's history goes back to here. */
    private var floor = 0L
    /** It says its history is too old whatever it is asked from. */
    @Volatile var noHistory = false
    /** When its last answer to history.list was made. */
    var historyAt = 0L
        private set
    /**
     * The labels a label's list goes by when [late] says so: those at the last profile, as if the list lagged behind.
     * Asked at a list's first page, for the whole list: one that went back in time between two pages, with [byPlace],
     * would leave out messages that no change made since could account for, every time it was read again.
     */
    private var labelsThen = emptyMap<String, Set<String>>()
    @Volatile var late: () -> Boolean = { false }
    /** Whether each label's list being read now lags. */
    private val lateLists = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    /** Labels asked for by messages.list, a page each. */
    val labelPages = Collections.synchronizedList(mutableListOf<String>())
    /** The messages of the last page of all mail it gave. */
    @Volatile var page = emptyList<String>()
    /** Messages it says aren't there this many times more, though they are. */
    val notYet = Collections.synchronizedMap(mutableMapOf<String, Int>())
    /** A page begins at a place in the list as it is by then, so one before it that goes pushes another past it unseen. */
    @Volatile var byPlace = false
    /** A label its lists refuse, as one Gmail doesn't know. */
    @Volatile var unknown: String? = null
    /** Everything but a read, as "POST /path". */
    val writes = Collections.synchronizedList(mutableListOf<String>())
    val gets = Collections.synchronizedList(mutableListOf<String>())
    /** Run as each request comes, and after its answer is made and before it goes; true of the first refuses the request. */
    @Volatile var before: (path: String) -> Boolean = { false }
    @Volatile var after: (path: String) -> Unit = {}

    init {
        repeat(messages) { add(setOf("INBOX") + (if (it % 3 == 0) setOf("UNREAD") else emptySet()) + if (it % 4 == 0) KEPT else emptySet(), arrived = false) }
        server.executor = threads
        server.createContext("/gmail") { ex -> ex.use { handle(it) } }
        server.start()
    }

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }

    private fun add(labels: Set<String>, arrived: Boolean): Message {
        now += TEN_MINUTES
        return Message("m${++made}", now, labels, arrived, historyId).also { mailbox[it.id] = it }
    }

    @Synchronized
    fun arrive(labels: Set<String> = setOf("INBOX", "UNREAD")): String = add(labels, arrived = true).id.also { events += Event(++historyId, it, "messagesAdded") }

    /** As [arrive], received [at]. */
    @Synchronized
    fun arriveAt(at: Long): String = Message("m${++made}", at, setOf("INBOX", "UNREAD"), true, historyId).also { mailbox[it.id] = it }.id.also { events += Event(++historyId, it, "messagesAdded") }

    @Synchronized
    fun label(id: String, add: Set<String> = emptySet(), remove: Set<String> = emptySet()) {
        val m = mailbox.getValue(id)
        now += TEN_MINUTES
        m.labels = m.labels + add - remove
        if (add.isNotEmpty()) events += Event(++historyId, id, "labelsAdded", add)
        if (remove.isNotEmpty()) events += Event(++historyId, id, "labelsRemoved", remove)
    }

    @Synchronized
    fun delete(id: String) {
        now += TEN_MINUTES
        mailbox.remove(id)
        events += Event(++historyId, id, "messagesDeleted")
    }

    /** Days go by: its history goes back no further than now. */
    @Synchronized
    fun forgetHistory() {
        floor = ++historyId
    }

    @Synchronized
    fun <T> look(block: () -> T): T = block()

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path.removePrefix("/gmail")
        val q = ex.requestURI.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
        val (status, body) = if (ex.requestMethod != "GET") {
            writes += "${ex.requestMethod} $path"
            modify(path, json.readTree(ex.requestBody))
        } else if (before(path)) 403 to error(403) else answer(path, q).also { after(path) }
        val bytes = json.writeValueAsBytes(body)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun error(code: Int) = mapOf("error" to mapOf("code" to code, "errors" to listOf(mapOf("reason" to "forbidden"))))

    /** threads.modify: a thread is one message here. */
    @Synchronized
    private fun modify(path: String, body: JsonNode): Pair<Int, Any> {
        val id = path.removePrefix("/threads/t").removeSuffix("/modify")
        if (id !in mailbox) return 404 to error(404)
        val labels = mailbox.getValue(id).labels
        val add = body.path("addLabelIds").map { it.asText() }.toSet() - labels
        val remove = body.path("removeLabelIds").map { it.asText() }.toSet().intersect(labels)
        if (add.isNotEmpty() || remove.isNotEmpty()) label(id, add, remove)
        return 200 to emptyMap<String, Any>()
    }

    @Synchronized
    private fun answer(path: String, q: Map<String, String>): Pair<Int, Any> = when {
        path == "/profile" -> {
            labelsThen = mailbox.mapValues { it.value.labels }
            200 to mapOf("emailAddress" to email, "messagesTotal" to mailbox.size, "threadsTotal" to mailbox.size, "historyId" to "$historyId")
        }
        path == "/labels" -> 200 to mapOf("labels" to emptyList<Any>())
        path == "/messages" && q["labelIds"] != null && q["labelIds"] == unknown -> 400 to error(400)
        path == "/messages" -> {
            // From a place in time, as a page after it stays right while mail comes and goes.
            val from = q["pageToken"]?.toLong()?.takeIf { !byPlace } ?: Long.MAX_VALUE
            val skip = q["pageToken"]?.takeIf { byPlace }?.toInt() ?: 0
            val label = q["labelIds"]
            if (label != null) labelPages += label
            val late = label != null && (if (q["pageToken"] == null) late().also { lateLists[label] = it } else lateLists[label] == true)
            val rest = mailbox.values.filter { it.at < from && (label == null || label in (if (late) labelsThen[it.id].orEmpty() else it.labels)) }.sortedByDescending { it.at }.drop(skip)
            val page = rest.take(q["maxResults"]!!.toInt())
            if (label == null) this.page = page.map { it.id }
            200 to mapOf("messages" to page.map { mapOf("id" to it.id, "threadId" to "t${it.id}") }) + if (rest.size > page.size) mapOf("nextPageToken" to if (byPlace) "${skip + page.size}" else "${page.last().at}") else emptyMap()
        }
        path.startsWith("/threads/") -> {
            val id = path.removePrefix("/threads/t")
            mailbox[id]?.let { 200 to mapOf("messages" to listOf(mapOf("id" to id, "labelIds" to it.labels.toList()))) } ?: (404 to error(404))
        }
        path.startsWith("/messages/") -> {
            val id = path.removePrefix("/messages/")
            if (q["format"] == "metadata") gets += id
            val hidden = q["format"] == "metadata" && (notYet[id] ?: 0) > 0
            if (hidden) notYet.merge(id, -1, Int::plus)
            mailbox[id]?.takeIf { !hidden }?.let { m ->
                200 to mapOf(
                    "id" to id, "threadId" to "t$id", "labelIds" to m.labels.toList(), "snippet" to "words of $id", "internalDate" to "${m.at}", "sizeEstimate" to 100,
                    "payload" to mapOf(
                        "mimeType" to "text/plain", "headers" to mapOf("From" to "Ada <ada@example.org>", "Subject" to "About $id", "Message-ID" to "<$id@example.org>").map { (k, v) -> mapOf("name" to k, "value" to v) },
                        "body" to mapOf("size" to 4, "data" to "dGVzdA"),
                    ),
                )
            } ?: (404 to error(404))
        }
        path == "/history" -> {
            val start = q["startHistoryId"]!!.toLong()
            if (start < floor || noHistory) {
                404 to error(404)
            } else {
                // Two records to a page.
                val from = q["pageToken"]?.toLong() ?: start
                val rest = events.filter { it.id > from }
                val page = rest.take(2)
                if (rest.size <= 2) historyAt = now
                200 to mapOf(
                    "history" to page.map { e -> mapOf("id" to "${e.id}", e.kind to listOf(mapOf("message" to mapOf("id" to e.message, "threadId" to "t${e.message}"), "labelIds" to e.labels.toList()))) },
                    "historyId" to "$historyId",
                ) + if (rest.size > 2) mapOf("nextPageToken" to "${page.last().id}") else emptyMap()
            }
        }
        else -> 404 to error(404)
    }

    companion object {
        const val TEN_MINUTES = 600_000L
        /** Labels Mail keeps and never lists by. */
        val KEPT = setOf("IMPORTANT", "Label_1")
    }
}

/**
 * New mail during a Gmail account's first sync (#200): looked for between its pages and batches, in any order of
 * arrivals, changes, deletions, stops and failures. MAIL_SEEDS runs more of them.
 */
class NewMailFirstTest {
    private val dir: Path = Files.createTempDirectory("new-mail-first-test")
    private val token = dir.resolve("token.json").also {
        Files.writeString(it, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() = dir.deleteRecursively()

    /** Looks whenever [due] is set. */
    private open class Asked : Looks {
        @Volatile var due = false
        val worked = AtomicInteger()
        override fun due() = due
        override fun began() {
            due = false
        }
        override fun worked() {
            worked.incrementAndGet()
        }
    }

    private val told = Collections.synchronizedList(mutableListOf<String>())

    private val logged = Collections.synchronizedList(mutableListOf<String>())

    private fun engine(gmail: ChangingGmail, store: MailStore, stop: () -> Boolean = { false }, arrived: (List<org.liberationdata.mail.gmail.ParsedMessage>) -> Unit = {}) = SyncEngine(
        GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = gmail.base), store, concurrency = 3, batchSize = 5, pageSize = 4, log = { logged += it }, stop = stop,
        arrived = { _, ms -> told += ms.map { it.node.providerId }; arrived(ms) },
    )

    private fun ids(acct: String, ids: Collection<String>) = ids.associateBy { Ids.message(acct, it) }

    private fun assertAsOnServer(gmail: ChangingGmail, store: MailStore, acct: String) {
        val stored = store.labelsOf(ids(acct, (1..500).map { "m$it" }).keys)
        val there = gmail.mailbox.values.associateBy { Ids.message(acct, it.id) }
        assertEquals(there.keys, stored.keys)
        assertEquals(there.size, store.counts(acct).messages.toInt())
        assertEquals(there.mapValues { it.value.labels }, stored)
    }

    private val acct = Ids.account("me@example.com")

    @Test
    fun `mail that comes while the mailbox is listed is there at once, told of once, and not taken for gone at the listing's end`() {
        ChangingGmail(30).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                val looks = Asked()
                var came: String? = null
                var seen: Boolean? = null
                gmail.before = { path ->
                    if (path == "/messages") {
                        if (came == null && store.account(acct)?.listed == 8L) {
                            came = gmail.arrive()
                            looks.due = true
                        } else if (came != null && seen == null && !looks.due) seen = Ids.message(acct, came!!) in store.labelsOf(listOf(Ids.message(acct, came!!)))
                    }
                    false
                }
                engine(gmail, store).run(looks)
                assertEquals(true, seen, "here before the next page but one")
                assertEquals(listOf(came), told.toList())
                assertAsOnServer(gmail, store, acct)
            }
        }
    }

    @Test
    fun `mail that comes after the listing began and is listed too is told of, before its headers could come with the old ones`() {
        ChangingGmail(12).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                var came: String? = null
                // Between the run's first look and the first page.
                gmail.before = { path -> if (path == "/messages" && came == null) came = gmail.arrive(); false }
                engine(gmail, store).run()
                assertEquals(listOf(came), told.toList())
                assertEquals(1, gmail.gets.count { it == came })
            }
        }
    }

    @Test
    fun `while old headers are fetched a look cuts the batch short, and asks for nothing that they will say themselves`() {
        ChangingGmail(40).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                val looks = Asked()
                var came: String? = null
                var left = -1L
                gmail.before = { path ->
                    if (path == "/messages/m25" && came == null) {
                        came = ""
                        // Old ones read, archived and deleted elsewhere, two fetched and three not; and one new.
                        gmail.label("m40", remove = setOf("INBOX"))
                        gmail.delete("m39")
                        for (id in listOf("m3", "m4")) gmail.label(id, add = setOf("STARRED"))
                        gmail.delete("m2")
                        came = gmail.arrive()
                        looks.due = true
                    }
                    if (path == "/messages/$came") left = store.unfetchedCount(acct)
                    false
                }
                engine(gmail, store).run(looks)
                assertEquals(listOf(came), told.toList())
                // Eight came with the listing and ten more at most were in by then, and m2's stub is gone.
                assertTrue(left in 21..26, "$left old ones still to come")
                assertEquals(0, gmail.gets.count { it == "m2" })
                assertTrue(gmail.gets.groupingBy { it }.eachCount().values.all { it == 1 }, "each asked for once: ${gmail.gets}")
                assertAsOnServer(gmail, store, acct)
            }
        }
    }

    @Test
    fun `a look waits for the batch being written, so that a message deleted since it was read isn't put back`() {
        ChangingGmail(30).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                val looks = Asked()
                val sync = Thread.currentThread()
                val deleted = AtomicBoolean()
                val held = AtomicBoolean()
                val on = CountDownLatch(1)
                // Of the second batch: deleted once its headers are read, and before they are written.
                gmail.after = { path -> if (path == "/messages/m24" && deleted.compareAndSet(false, true)) { gmail.delete("m24"); looks.due = true } }
                // That batch's write is slow: it comes after whatever the sync goes on to meanwhile, a look and the next headers.
                store.arriving = { if (deleted.get() && Thread.currentThread() !== sync && held.compareAndSet(false, true)) on.await(1, TimeUnit.SECONDS) }
                gmail.before = { path -> if (held.get() && path.startsWith("/messages/")) on.countDown(); false }
                engine(gmail, store).run(looks)
                assertTrue(held.get())
                assertAsOnServer(gmail, store, acct)
            }
        }
    }

    @Test
    fun `a look due all the time keeps no old mail from coming`() {
        ChangingGmail(30).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                engine(gmail, store).run(object : Asked() { override fun due() = true })
                assertAsOnServer(gmail, store, acct)
            }
        }
    }

    @Test
    fun `a first sync taken up after Gmail's history has run out lists again, fetches nothing twice and tells of nothing old`() {
        ChangingGmail(40).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                assertFailsWith<SyncStoppedException> { engine(gmail, store, stop = { gmail.gets.size >= 15 }).run() }
                val had = store.counts(acct).fetched
                assertTrue(had in 1..20, "$had")
                val came = gmail.arrive()
                gmail.delete("m40")
                gmail.forgetHistory()
                val before = gmail.gets.size
                engine(gmail, store).run()
                assertAsOnServer(gmail, store, acct)
                assertTrue(came in gmail.gets)
                assertEquals(emptyList(), told.toList())
                assertTrue(gmail.gets.size - before <= 41 - had, "${gmail.gets.size - before} asked for, $had here")
            }
        }
    }

    @Test
    fun `a Gmail that says its history is too old every time keeps no old mail from coming`() {
        ChangingGmail(30).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                gmail.noHistory = true
                // The rounds one after another: the sync says what is wrong once the mail is here.
                repeat(3) { assertFailsWith<HistoryExpiredException> { engine(gmail, store).run(object : Asked() { override fun due() = true }) } }
                assertAsOnServer(gmail, store, acct)
                assertEquals(30, gmail.gets.size, "each asked for once")
                val came = gmail.arrive()
                gmail.noHistory = false
                engine(gmail, store).run()
                assertEquals(listOf(came), told.toList())
                assertAsOnServer(gmail, store, acct)
            }
        }
    }

    @Test
    fun `a first sync an older Mail began is carried on, and what changed since it began is applied once`() {
        ChangingGmail(40).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                var listed: String? = null
                gmail.before = { path -> if (path == "/messages" && listed == null) listed = gmail.arrive(); false }
                assertFailsWith<SyncStoppedException> { engine(gmail, store, stop = { gmail.gets.size >= 15 }).run() }
                // The older Mail kept no historyId until the end, and never looked: what it listed or fetched since is in the history.
                val a = store.account(acct)!!
                assertEquals("fetching", a.phase)
                store.saveAccount(a.copy(historyId = null))
                told.clear()
                gmail.label("m40", remove = setOf("INBOX"))
                gmail.label("m2", add = setOf("STARRED"))
                gmail.delete("m39")
                val came = gmail.arrive()
                val before = gmail.gets.size
                engine(gmail, store).run()
                assertAsOnServer(gmail, store, acct)
                assertEquals(listOf(came), told.toList())
                assertTrue(listed !in gmail.gets.drop(before))
            }
        }
    }

    @Test
    fun `an account already here that is listed again gets its new mail meanwhile too`() {
        ChangingGmail(20).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                engine(gmail, store).run()
                gmail.forgetHistory()
                val looks = Asked()
                var came: String? = null
                var listed = -1L
                gmail.before = { path ->
                    if (path == "/messages" && came == null) {
                        came = gmail.arrive()
                        gmail.label("m20", add = setOf("STARRED"))
                        looks.due = true
                    }
                    if (path == "/messages/$came") listed = store.account(acct)!!.listed!!
                    false
                }
                engine(gmail, store).run(looks)
                assertEquals(0L, listed, "before the second page: it is on the first, and a look brings it all the same")
                assertEquals(listOf(came), told.toList())
                assertAsOnServer(gmail, store, acct)
            }
        }
    }

    /** A mailbox read whole, then Mail closed until its history has run out, with [meanwhile] done elsewhere. */
    private fun away(messages: Int = 30, meanwhile: (ChangingGmail) -> Unit, back: (ChangingGmail, MailStore) -> Unit) = ChangingGmail(messages).use { gmail ->
        MailStore(dir.resolve("mail.db")).use { store ->
            engine(gmail, store).run()
            assertEquals(emptyList(), gmail.labelPages.toList(), "nothing to read again in a first sync")
            gmail.gets.clear()
            meanwhile(gmail)
            gmail.forgetHistory()
            back(gmail, store)
        }
    }

    @Test
    fun `back after Gmail's history ran out, what was read, archived, flagged or moved elsewhere shows so, without fetching it again`() = away(meanwhile = { gmail ->
        gmail.label("m1", remove = setOf("UNREAD", "INBOX"))
        gmail.label("m2", add = setOf("UNREAD", "STARRED"))
        gmail.label("m3", add = setOf("TRASH"), remove = setOf("INBOX"))
        gmail.label("m5", add = setOf("SPAM"), remove = setOf("INBOX"))
        gmail.label("m6", add = setOf("CATEGORY_PROMOTIONS"))
        gmail.label("m8", add = setOf("CATEGORY_FORUMS"))
        gmail.delete("m9")
    }) { gmail, store ->
        val heard = Collections.synchronizedList(mutableListOf<Set<String>>())
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.MAIL) heard += ids }
        engine(gmail, store).run()
        assertAsOnServer(gmail, store, acct)
        assertEquals(emptyList(), gmail.gets.toList())
        assertEquals(emptyList(), told.toList())
        assertEquals(emptyList(), gmail.writes.toList())
        assertEquals("newsletter", store.thread(Ids.thread(acct, "tm6"))!!.quiet)
        assertEquals("trash", store.thread(Ids.thread(acct, "tm3"))!!.mailbox)
        // The window hears of the one deleted, and of the six that changed in two batches.
        assertEquals(listOf(1, 5, 1), heard.map { it.size })
        assertEquals(null, store.account(acct)!!.relabel)
        val pages = gmail.labelPages.size
        engine(gmail, store).run()
        assertEquals(pages, gmail.labelPages.size, "once")
    }

    @Test
    fun `back after Gmail's history ran out, the mail that came meanwhile is there before the rest is listed, newest first, and not told of`() = away(meanwhile = { gmail ->
        repeat(10) { gmail.arrive() }
        gmail.label("m30", remove = setOf("INBOX"))
    }) { gmail, store ->
        // Each request for a page, with the headers asked for before it.
        val before = Collections.synchronizedList(mutableListOf<List<String>>())
        var shown: List<String>? = null
        gmail.before = { path ->
            if (path == "/messages") {
                before += gmail.gets.toList()
                if (before.size == 2) shown = store.threads(acct, Place.INBOX, 5, null).map { it.providerId!! }
            }
            false
        }
        engine(gmail, store).run()
        assertEquals(listOf("tm40", "tm39", "tm38", "tm37", "tm30"), shown, "in the Inbox before the second page")
        assertEquals(setOf("m37", "m38", "m39", "m40"), before[1].toSet())
        assertEquals(8, before[2].size)
        // The two past the second page come when all is listed, as the rest of a first sync does.
        assertTrue(before.drop(3).all { it == before[2] }, "$before")
        assertEquals((31..40).map { "m$it" }.toSet(), gmail.gets.toSet())
        assertEquals(10, gmail.gets.size)
        assertEquals(emptyList(), told.toList())
        assertAsOnServer(gmail, store, acct)
    }

    @Test
    fun `stopped or refused among the newest headers, the page is listed again and only what isn't here is fetched`() = away(meanwhile = { gmail -> repeat(10) { gmail.arrive() } }) { gmail, store ->
        // The second page's: the first one's four are written.
        gmail.before = { path -> path.startsWith("/messages/") && gmail.gets.size >= 5 }
        assertFailsWith<Exception> { engine(gmail, store).run() }
        assertEquals(4L, store.account(acct)!!.listed)
        gmail.before = { false }
        val n = gmail.gets.size
        assertFailsWith<SyncStoppedException> { engine(gmail, store, stop = { gmail.gets.size >= n + 2 }).run() }
        assertEquals(4L, store.account(acct)!!.listed)
        val came = gmail.arrive()
        val first = gmail.gets.take(4).toSet()
        engine(gmail, store).run()
        assertTrue(first.all { id -> gmail.gets.count { it == id } == 1 }, "${gmail.gets}")
        assertEquals(listOf(came), told.toList())
        assertAsOnServer(gmail, store, acct)
    }

    @Test
    fun `a label changed, or a message deleted, once its headers came with the listing is so here at the end`() = away(meanwhile = { gmail -> repeat(6) { gmail.arrive() } }) { gmail, store ->
        val done = AtomicBoolean()
        gmail.before = { path ->
            // The first page's headers are in, and more is to be listed.
            if (path == "/messages" && gmail.gets.size == 4 && done.compareAndSet(false, true)) {
                gmail.label("m36", remove = setOf("INBOX", "UNREAD"))
                gmail.label("m35", add = setOf("STARRED", "Label_1"))
                gmail.delete("m34")
            }
            false
        }
        gmail.late = { true }
        engine(gmail, store).run()
        assertTrue(done.get())
        assertEquals(6, gmail.gets.size, "${gmail.gets}")
        assertEquals(emptyList(), told.toList())
        assertAsOnServer(gmail, store, acct)
    }

    @Test
    fun `reading the labels again, stopped or refused anywhere, is done again`() = away(meanwhile = { gmail ->
        for (i in 1..20) gmail.label("m$i", add = setOf("STARRED"), remove = setOf("INBOX"))
    }) { gmail, store ->
        gmail.before = { path -> path == "/messages" && gmail.labelPages.size >= 3 }
        assertFailsWith<Exception> { engine(gmail, store).run() }
        assertEquals(true, store.account(acct)!!.relabel)
        assertEquals("fetching", store.account(acct)!!.phase)
        gmail.before = { false }
        // Stopped with one batch of five written.
        fun flagged() = store.labelsOf(ids(acct, (1..30).map { "m$it" }).keys).count { "STARRED" in it.value }
        assertFailsWith<SyncStoppedException> { engine(gmail, store, stop = { flagged() >= 5 }).run() }
        assertEquals(5, flagged())
        gmail.label("m1", remove = setOf("STARRED"))
        engine(gmail, store).run()
        assertAsOnServer(gmail, store, acct)
        assertEquals(emptyList(), told.toList())
    }

    @Test
    fun `mail that came since the listing began keeps its labels though Gmail's lists don't have it yet`() = away(meanwhile = {}) { gmail, store ->
        gmail.late = { true }
        var came: String? = null
        gmail.before = { path ->
            if (path == "/messages" && came == null) {
                came = gmail.arrive()
                gmail.label("m4", remove = setOf("INBOX", "UNREAD"))
            }
            false
        }
        val heard = Collections.synchronizedList(mutableListOf<Set<String>>())
        store.changes.listen { kind, _ -> if (kind == Changes.Kind.MAIL) heard += store.labelsOf(listOf(Ids.message(acct, "m4"))).values.single() }
        engine(gmail, store).run()
        assertAsOnServer(gmail, store, acct)
        assertEquals(listOf(came), told.toList())
        // Archived by the look; the lists from before it never put it back.
        val archived = heard.indexOfFirst { "INBOX" !in it }
        assertTrue(archived >= 0 && heard.drop(archived).none { "INBOX" in it }, "$heard")
    }

    @Test
    fun `a message that falls between two pages of a label's list keeps the label`() = away(meanwhile = { gmail ->
        gmail.label("m1", remove = setOf("INBOX"))
    }) { gmail, store ->
        gmail.byPlace = true
        // Archived once the Inbox's first page is read, each of the first two times: m26 would open the next page, then m25.
        var firsts = 0
        gmail.after = { path ->
            if (path == "/messages") gmail.look {
                // Seven pages the first time.
                if (gmail.labelPages.count { it == "INBOX" } == listOf(1, 8, -1)[firsts]) gmail.label("m${30 - firsts++}", remove = setOf("INBOX"))
            }
        }
        val heard = Collections.synchronizedList(mutableListOf<Set<String>>())
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.MAIL) heard += ids }
        engine(gmail, store).run()
        assertAsOnServer(gmail, store, acct)
        assertEquals(2, firsts)
        assertEquals(setOf("m1", "m29", "m30").map { Ids.thread(acct, "t$it") }.toSet(), heard.flatten().toSet(), "no other seen to leave")
    }

    @Test
    fun `a message that falls between two pages of the mailbox's list isn't taken for gone, nor left out of a first sync`() {
        for (again in listOf(false, true)) ChangingGmail(30).use { gmail ->
            MailStore(dir.resolve("between$again.db")).use { store ->
                if (again) {
                    engine(gmail, store).run()
                    gmail.forgetHistory()
                }
                gmail.gets.clear()
                gmail.byPlace = true
                val deleted = AtomicBoolean()
                // Deleted for good once the first page is read: m26 would open the second.
                gmail.after = { path -> if (path == "/messages" && deleted.compareAndSet(false, true)) gmail.delete("m29") }
                engine(gmail, store).run()
                assertAsOnServer(gmail, store, acct)
                assertEquals(if (again) 0 else 29, gmail.gets.size, "its headers stayed here")
                assertEquals(emptyList(), told.toList())
            }
        }
    }

    @Test
    fun `mail missed by every reading of the mailbox's list, with others going all the while, is asked for before it is deleted here`() = away(meanwhile = { it.delete("m2") }) { gmail, store ->
        gmail.byPlace = true
        var readings = 0
        var pages = 0
        gmail.before = { path ->
            // Each reading begins with m26 fifth, one more having come; and one goes before it once the first page is read.
            if (path == "/messages" && gmail.labelPages.isEmpty()) gmail.look { if (store.account(acct)!!.listPageToken == null && pages++ > 0) gmail.arrive() }
            false
        }
        gmail.after = { path -> if (path == "/messages" && gmail.labelPages.isEmpty() && store.account(acct)!!.listPageToken == null) gmail.look { gmail.delete(if (readings++ == 0) "m30" else gmail.mailbox.keys.last()) } }
        var went = false
        store.changes.listen { kind, _ -> if (kind == Changes.Kind.MAIL && Ids.message(acct, "m26") !in store.labelsOf(listOf(Ids.message(acct, "m26")))) went = true }
        engine(gmail, store).run()
        assertEquals(5, readings)
        assertTrue(!went, "m26 was deleted here")
        // It, and the one gone while Mail was closed: not those the history says are gone.
        assertEquals(listOf("m2", "m26"), gmail.gets.filter { it.drop(1).toInt() <= 30 }.sorted())
        assertAsOnServer(gmail, store, acct)
    }

    @Test
    fun `an old message that wasn't there at first is not told as new when it is`() {
        ChangingGmail(12).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                gmail.notYet["m3"] = 2
                engine(gmail, store).run()
                repeat(2) { engine(gmail, store).run() }
                assertAsOnServer(gmail, store, acct)
                assertEquals(null, store.account(acct)!!.notYet)
                assertEquals(emptyList(), told.toList())
            }
        }
    }

    @Test
    fun `a label Gmail won't list is left as it is here`() = away(meanwhile = { it.label("m2", add = setOf("STARRED")) }) { gmail, store ->
        gmail.unknown = "INBOX"
        engine(gmail, store).run()
        assertAsOnServer(gmail, store, acct)
    }

    @Test
    fun `what the user does here while the labels are read again is never put back by an older answer`() {
        for (undone in listOf(false, true)) ChangingGmail(30).use { gmail ->
            MailStore(dir.resolve("here$undone.db")).use { store ->
                engine(gmail, store).run()
                // Flagged elsewhere, so it is among those to be written.
                gmail.label("m7", add = setOf("STARRED"))
                gmail.forgetHistory()
                val here = ThreadChanges(store, GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = gmail.base))
                val thread = Ids.thread(acct, "tm7")
                val done = AtomicBoolean()
                val since = Collections.synchronizedList(mutableListOf<Boolean>())
                store.changes.listen { kind, ids -> if (kind == Changes.Kind.MAIL && done.get() && thread in ids) since += store.thread(thread)!!.mailbox == "inbox" }
                val began = AtomicBoolean()
                val answered = AtomicBoolean()
                val archived = CountDownLatch(1)
                // Archived after the Inbox's list says it is there; or before, and taken back after the list says it isn't.
                gmail.before = { path ->
                    if (undone && path == "/messages" && store.account(acct)!!.phase == "fetching") {
                        if (began.compareAndSet(false, true)) {
                            here.apply(thread, ThreadChange(mailbox = "archive"))
                            archived.countDown()
                        } else archived.await(5, TimeUnit.SECONDS)
                    }
                    false
                }
                gmail.after = { path ->
                    if (path == "/messages" && "INBOX" in gmail.labelPages && answered.compareAndSet(false, true)) {
                        here.apply(thread, ThreadChange(mailbox = if (undone) "inbox" else "archive"))
                        done.set(true)
                    }
                }
                engine(gmail, store).run()
                assertTrue(done.get())
                assertTrue(since.all { it == undone }, "$since")
                assertAsOnServer(gmail, store, acct)
            }
        }
    }

    @Test
    fun `a change made here as the labels are about to be written stays`() = away(meanwhile = { it.label("m7", add = setOf("STARRED")) }) { gmail, store ->
        val here = ThreadChanges(store, GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = gmail.base))
        val thread = Ids.thread(acct, "tm7")
        val done = AtomicBoolean()
        store.arriving = { if (gmail.labelPages.isNotEmpty() && done.compareAndSet(false, true)) here.apply(thread, ThreadChange(mailbox = "archive")) }
        val since = Collections.synchronizedList(mutableListOf<String>())
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.MAIL && thread in ids) since += store.thread(thread)!!.mailbox }
        engine(gmail, store).run()
        assertTrue(done.get())
        assertTrue(since.isNotEmpty() && since.all { it == "archive" }, "$since")
        assertAsOnServer(gmail, store, acct)
    }

    @Test
    fun `a new message Gmail can't give at first is asked for again at the next two rounds, also after a restart`() {
        for (times in 1..3) ChangingGmail(5).use { gmail ->
            MailStore(dir.resolve("late$times.db")).use { store ->
                engine(gmail, store).run()
                told.clear()
                logged.clear()
                val came = gmail.arrive()
                gmail.notYet[came] = times
                // Each by an engine of its own, as after a restart, and nothing new in the history but the first time.
                repeat(5) { engine(gmail, store).run() }
                assertEquals(minOf(times + 1, 3), gmail.gets.count { it == came })
                assertEquals(if (times < 3) listOf(came) else emptyList(), told.toList())
                assertEquals(if (times < 3) 1 else 0, logged.count { it == "1 of 1 messages Gmail couldn't give at first are there, asked for again" })
                assertEquals(null, store.account(acct)!!.notYet)
                if (times < 3) assertAsOnServer(gmail, store, acct)
            }
        }
    }

    @Test
    fun `a draft saved again and again elsewhere is asked for once a copy, however often its earlier one was gone`() {
        ChangingGmail(5).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                engine(gmail, store).run()
                gmail.gets.clear()
                var copy = gmail.arrive(setOf("DRAFT"))
                repeat(4) {
                    // Saved again as its copy's headers are asked for: gone by then.
                    val old = copy
                    gmail.before = { path -> if (path == "/messages/$old" && old == copy) { gmail.delete(old); copy = gmail.arrive(setOf("DRAFT")) }; false }
                    engine(gmail, store).run()
                    assertEquals(1, store.account(acct)!!.notYet?.size)
                }
                gmail.before = { false }
                engine(gmail, store).run()
                assertEquals(null, store.account(acct)!!.notYet)
                assertEquals(5, gmail.gets.size)
                assertEquals(5, gmail.gets.toSet().size, "each once: ${gmail.gets}")
                assertAsOnServer(gmail, store, acct)
            }
        }
    }

    @Test
    fun `a round that fails, or an old message's headers on their way, loses no message to be asked for again`() {
        ChangingGmail(30).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                assertFailsWith<SyncStoppedException> { engine(gmail, store, stop = { gmail.gets.size >= 8 }).run() }
                val came = gmail.arrive()
                gmail.notYet[came] = 1
                // The look the run begins with is told it isn't there, and the next thing asked for is refused.
                gmail.before = { path -> path != "/messages/$came" && came in gmail.gets }
                assertFailsWith<Exception> { engine(gmail, store).run() }
                assertEquals(1, store.account(acct)!!.notYet?.size)
                gmail.before = { false }
                engine(gmail, store).run()
                assertEquals(listOf(came), told.toList())
                assertAsOnServer(gmail, store, acct)
            }
        }
    }

    @Test
    fun `Get new mail during a first sync brings what is new, its words and its sound within seconds, and is answered then`() {
        ChangingGmail(400).use { gmail ->
            MailStore(dir.resolve("mail.db")).use { store ->
                val sounds = Collections.synchronizedList(mutableListOf<String>())
                store.changes.listen { kind, ids -> if (kind == Changes.Kind.ARRIVED) sounds += ids }
                // Some ten headers a second: most of a minute for all of them.
                val accounts = Accounts(
                    store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), ContentFiles(dir.resolve("data")), null,
                    gmailFor = { GmailClient(OAuthToken(it), RateLimiter(200.0, burst = 200.0), base = gmail.base) }, signIn = null, everyMillis = 600_000, log = {},
                )
                accounts.migrate(dir.resolve("no-token.json"))
                accounts.add(SignedIn("me@example.com", jacksonObjectMapper().createObjectNode().put("token", "t").put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z")))
                try {
                    fun until(what: String, test: () -> Boolean) {
                        val end = System.nanoTime() + 20_000_000_000
                        while (!test()) {
                            assertTrue(System.nanoTime() < end, what)
                            Thread.sleep(10)
                        }
                    }
                    until("headers on their way") { gmail.gets.size > 8 }
                    // Received now by this computer's clock, which the sound goes by.
                    val came = gmail.arriveAt(System.currentTimeMillis())
                    val began = System.nanoTime()
                    assertEquals(emptyMap(), accounts.checkNow())
                    val took = (System.nanoTime() - began) / 1_000_000
                    assertTrue(took < 8_000, "$took ms")
                    assertEquals("listing", store.account(acct)!!.phase)
                    assertTrue(store.unfetchedCount(acct) > 300)
                    assertEquals(listOf(Ids.thread(acct, "t$came")), sounds.toList())
                    until("its words") { assertNotNull(store.messages(listOf(Ids.message(acct, came))).firstOrNull()).bodyFetched != null }
                    assertTrue(store.unfetchedCount(acct) > 200)
                } finally {
                    accounts.remove(acct)
                }
            }
        }
    }

    @Test
    fun `whatever comes, changes, stops or fails during a first sync, the store ends as the server and each new message is told of once`() {
        // A store for every ten, as each account in one slows the rest.
        for (seeds in (1L..(System.getenv("MAIL_SEEDS")?.toLong() ?: 12)).chunked(10)) MailStore(dir.resolve("seeds${seeds.first()}.db")).use { store ->
            for (seed in seeds) try {
                seeded(seed, store)
            } catch (e: Throwable) {
                throw AssertionError("seed $seed: ${e.message}", e)
            }
        }
    }

    private fun seeded(seed: Long, store: MailStore) = ChangingGmail(10 + (seed % 5).toInt() * 8, "seed$seed@example.com").use { gmail ->
        val acct = Ids.account("seed$seed@example.com")
        val random = Random(seed)
        told.clear()
        var chaos = 60
        val touched = HashSet<String>()
        gmail.byPlace = seed % 2 == 0L
        // Old ones that aren't there at first too.
        for (i in 1..2) gmail.notYet["m${1 + random.nextInt(10)}"] = i
        /** Not there the first time they are asked for: told of a look later. */
        val hidden = HashSet<String>()
        fun change() = gmail.look {
            if (chaos <= 0) return@look
            chaos--
            val any = gmail.mailbox.keys.toList().let { if (it.isEmpty()) null else it[random.nextInt(it.size)] }
            when (random.nextInt(10)) {
                in 0..4 -> gmail.arrive().let { if (random.nextInt(4) == 0) { gmail.notYet[it] = 1; hidden += it } }
                in 5..7 -> any?.let {
                    touched += it
                    when (random.nextInt(5)) {
                        0, 1 -> gmail.label(it, remove = setOf("UNREAD", "INBOX"))
                        2 -> gmail.label(it, add = setOf("STARRED", "INBOX"), remove = setOf("TRASH", "SPAM"))
                        3 -> gmail.label(it, add = setOf(listOf("TRASH", "SPAM")[random.nextInt(2)]), remove = setOf("INBOX", "TRASH", "SPAM"))
                        else -> gmail.label(it, add = setOf(listOf("CATEGORY_PROMOTIONS", "CATEGORY_UPDATES")[random.nextInt(2)], "UNREAD"), remove = setOf("CATEGORY_PROMOTIONS", "CATEGORY_UPDATES"))
                    }
                }
                else -> any?.let(gmail::delete)
            }
        }
        var failure: Throwable? = null
        fun chance(one: Int) = gmail.look { chaos > 0 && random.nextInt(one) == 0 }
        // Before the server answers (so a listed message may be gone as it is asked for), or with an answer on its way.
        gmail.before = { path ->
            // The newest eight have their headers before more is listed.
            if (path == "/messages" && store.account(acct)?.let { it.phase == "listing" && it.listed in 1L..8L } == true) {
                val left = store.messages(gmail.page.map { Ids.message(acct, it) }).filter { it.fetched == null }.map { it.providerId }
                if (left.isNotEmpty()) failure = AssertionError("listing on without $left")
            }
            if (chance(6)) change()
            chance(60)
        }
        // Or a change made here, at Gmail and in the store before that answer comes.
        val here = ThreadChanges(store, GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = gmail.base))
        val changing = AtomicBoolean()
        gmail.after = {
            if (chance(6)) change()
            if (chance(12) && changing.compareAndSet(false, true)) try {
                val id = gmail.look { gmail.mailbox.keys.toList().let { if (it.isEmpty()) "none" else it[random.nextInt(it.size)] }.also { touched += it } }
                val what = gmail.look { if (random.nextBoolean()) ThreadChange(mailbox = if (random.nextBoolean()) "archive" else "inbox") else ThreadChange(unread = false, flagged = false) }
                // Not here yet, or gone since.
                runCatching { here.apply(Ids.thread(acct, "t$id"), what) }
            } finally {
                changing.set(false)
            }
        }
        gmail.late = { chance(3) }

        // What the window hears, as NewMail has it; a new one with each start of Mail.
        val changes = Changes()
        val sounds = Collections.synchronizedList(mutableListOf<String>())
        changes.listen { kind, ids -> if (kind == Changes.Kind.ARRIVED) sounds += ids }
        var newMail = NewMail(changes) { emptySet() }
        var since: Long? = null

        val looks = object : Asked() {
            private var at = 0L
            override fun due() = due || chance(12).also { if (it) due = true }
            override fun began() {
                super.began()
                at = gmail.look { gmail.now }
            }
            override fun worked() {
                // All that came since Mail's first look, up to what history had, has been told of; but for mail listed
                // again after it ran out, which the listing brings, and mail read or moved elsewhere before it was seen.
                val began = store.account(acct)?.startHistoryId?.toLong() ?: 0
                val due = since?.let { from -> gmail.look { gmail.mailbox.values.filter { it.arrived && it.id !in touched && it.id !in hidden && it.at > from && it.since >= began && it.at <= gmail.historyAt }.map { it.id } } }.orEmpty()
                val missed = due.filter { Ids.thread(acct, "t$it") !in sounds }
                if (missed.isNotEmpty()) failure = AssertionError("not told of: $missed")
                newMail.roundDone(at)
                // The first look is silent about all it finds, also what came as it began.
                since = maxOf(at, since ?: gmail.historyAt)
            }
        }
        var runs = 0
        while (true) {
            assertTrue(++runs < 200, "never done")
            val checks = AtomicInteger(if (chance(3)) 1_000_000 else gmail.look { random.nextInt(120) })
            val quiet = gmail.look { chaos <= 0 }
            val over = try {
                looks.began()
                gmail.page = emptyList()
                engine(gmail, store, stop = { !quiet && checks.decrementAndGet() < 0 }, arrived = { newMail.arrived(it) }).run(looks)
                looks.worked()
                // One more round for a message that wasn't there yet.
                quiet && store.account(acct)!!.notYet == null
            } catch (_: SyncStoppedException) {
                false
            } catch (e: Exception) {
                // Refused: the round ends, as with no network.
                if (quiet) throw e
                false
            }
            failure?.let { throw it }
            if (over) break
            // Closed, for days perhaps, and opened again; or the next round of the same start.
            if (chance(3)) {
                newMail = NewMail(changes) { emptySet() }
                since = null
            }
            repeat(gmail.look { random.nextInt(4) }) { change() }
            if (chance(4)) gmail.forgetHistory()
            // Few are left for rounds in which nothing happens.
            gmail.look { if (runs > 60) chaos = 0 }
        }
        assertAsOnServer(gmail, store, acct)
        assertEquals(told.toSet().size, told.size, "told of twice: $told")
        assertEquals(sounds.toSet().size, sounds.size, "two sounds: $sounds")
        assertTrue(told.all { it.drop(1).toInt() > 10 + (seed % 5).toInt() * 8 }, "old mail told of: $told")
    }
}
