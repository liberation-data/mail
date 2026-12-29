package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.Parts
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.OutgoingFiles
import org.liberationdata.mail.store.SendNode
import org.liberationdata.mail.store.filesUnder
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Signing out of an account at each moment its mail is coming in, against a made-up Gmail that holds its answers as the
 * test says: none of it is left, in the store, the search index or on the disk, then or once everything still on its way has
 * come, and another account's mail, drafts and unsent messages are as they were. MAIL_SEEDS runs more; the 18 have each
 * moment twice, and whoever is kept late at most of them.
 */
class SignOutSeededTest {
    private val json = jacksonObjectMapper()
    private val dir: Path = Files.createTempDirectory("sign-out-seeds-test")
    private val threads = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = threads }
    private val day = 86_400_000L
    private val now = System.currentTimeMillis()

    /** Where the account is signed out of. */
    private enum class Moment(val call: String?) {
        /** A batch of headers is on its way. */
        HEADERS("headers"),
        /** A batch of headers is being stored. */
        STORING_HEADERS("headers"),
        /** Bodies are on their way, and being stored. */
        BODIES("body"),
        STORING_BODIES("body"),
        /** A conversation is being opened. */
        OPENING("body"),
        STORING_OPENED("body"),
        /** A file is fetched ahead, or as it is opened. */
        FILE("file"),
        STORING_FILE("file"),
        ANY(null),
    }

    /** What the made-up Gmail has for the account, and whether it answers now. */
    @Volatile private var messages = 0
    @Volatile private var holds: String? = null
    @Volatile private var after = 0
    @Volatile private var held = CountDownLatch(0)
    @Volatile private var reached = CountDownLatch(0)

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() {
        held.countDown()
        server.stop(0)
        threads.shutdownNow()
        dir.deleteRecursively()
    }

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path.removePrefix("/gmail")
        val parts = path.split('/').filter { it.isNotEmpty() }
        val email = ex.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
        val full = "format=full" in ex.requestURI.query.orEmpty()
        val call = when { parts.size == 4 -> "file"; parts.size == 2 && parts[0] == "messages" -> if (full) "body" else "headers"; parts.size == 2 && parts[0] == "threads" && full -> "body"; else -> "" }
        if (call == holds && synchronized(this) { after-- } <= 0) {
            reached.countDown()
            held.await(60, TimeUnit.SECONDS)
        }
        val body: Any = when {
            path == "/profile" -> mapOf("emailAddress" to email, "messagesTotal" to messages, "threadsTotal" to messages, "historyId" to "100")
            path == "/labels" -> mapOf("labels" to listOf(mapOf("id" to "INBOX", "name" to "INBOX", "type" to "system")))
            path == "/messages" -> mapOf("messages" to (0 until messages).map { mapOf("id" to "m$it", "threadId" to "t${it / 3}") })
            path == "/history" -> mapOf("historyId" to "100")
            call == "file" -> mapOf("size" to 3, "data" to Parts.b64("PDF"))
            call == "headers" -> mapOf(
                "id" to parts[1], "threadId" to "t${parts[1].drop(1).toInt() / 3}", "labelIds" to listOf("INBOX"), "internalDate" to (now - parts[1].drop(1).toLong() * 1000).toString(),
                "payload" to mapOf("mimeType" to "multipart/mixed", "headers" to listOf("From" to "Ada <ada@example.org>", "To" to email, "Subject" to "Kiwi", "Message-ID" to "<${parts[1]}.$email>").map { (n, v) -> mapOf("name" to n, "value" to v) }),
            )
            call == "body" && parts[0] == "threads" -> mapOf("messages" to (0 until messages).filter { "t${it / 3}" == parts[1] }.map { whole("m$it") })
            call == "body" -> whole(parts[1])
            else -> emptyMap<String, Any>()
        }
        val bytes = json.writeValueAsBytes(body)
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun whole(id: String) = mapOf("id" to id, "payload" to Parts.part("", "multipart/mixed", parts = listOf(
        Parts.part("0", "text/html", data = "<p>kiwi $id</p>"),
        Parts.part("1", "text/plain", filename = "small.txt", data = "small"),
        Parts.part("2", "application/pdf", filename = "big.pdf", attachmentId = "a2", size = 3),
    )))

    @Test
    fun `signed out of at any moment, an account leaves nothing behind, and another keeps everything`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        val data = dir.resolve("data").also(Files::createDirectories)
        MailStore(data.resolve("mail.db")).use { store ->
            SearchIndex(data.resolve("search.db")).use { index ->
                val files = ContentFiles(data)
                val outgoing = OutgoingFiles(store, data, freeSpace = { Long.MAX_VALUE })
                val accounts = Accounts(
                    store, MemorySecrets(), AccountList(data.resolve("accounts.json")), files, index,
                    gmailFor = { GmailClient(OAuthToken(it), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail") },
                    signIn = null, log = {}, outgoing = outgoing, outboxFor = { _, _, _ -> Outbox { _, _ -> "sent" } },
                )
                accounts.migrate(dir.resolve("none.json"))
                // As the service does: new mail wakes the content fetch.
                store.changes.listen { kind, _ -> if (kind == Changes.Kind.MAIL) accounts.runs().forEach { it.content.wake() } }
                other(store, files, index, outgoing)
                val before = everything(store, data)
                for (seed in 1L..(System.getenv("MAIL_SEEDS")?.toLong() ?: 18)) try {
                    Run(seed, store, files, index, outgoing, accounts, data, before).check()
                } catch (e: Throwable) {
                    throw AssertionError("seed $seed: ${e.message}", e)
                }
            }
        }
    }

    private val bob = Ids.account("bob@example.com")

    /** Another account, with mail, a draft and an unsent message, each with a file; and a draft of no account. */
    private fun other(store: MailStore, files: ContentFiles, index: SearchIndex, outgoing: OutgoingFiles) {
        store.saveAccount(AccountNode(id = bob, provider = "gmail", email = "bob@example.com"))
        val m = Ids.message(bob, "b1")
        store.saveFetched(bob, listOf(Mapping.parse(bob, GmailMessage("b1", "b", listOf("INBOX"), "s", now, 1, "multipart/mixed", mapOf("from" to "Ada <ada@example.org>", "subject" to "Kiwi", "message-id" to "<b1@example.org>")))))
        val body = BodyNode(id = m, threadId = Ids.thread(bob, "b"), account = bob, text = "kiwi", htmlFile = files.saveHtml(m, "<p>kiwi</p>"))
        store.saveContent(listOf(MailStore.Content(m, Ids.thread(bob, "b"), body, listOf(AttachmentNode("$m:a:1", m, bob, Ids.thread(bob, "b"), name = "b.txt", localPath = files.saveFile("$m:a:1", "b".toByteArray()))))))
        index.index(listOf(body))
        fun file(name: String) = outgoing.keep(name, ByteArrayInputStream(name.toByteArray())).id
        store.saveDraftIfNewer(DraftNode(id = "bob's", rev = 1, account = bob, kind = "new", route = "new", html = "<p>Dear</p>", attachments = listOf(file("draft.txt")), modifiedAt = 1))
        store.saveDraftIfNewer(DraftNode(id = "nobody's", rev = 1, kind = "new", route = "new", html = "<p>Hello</p>", attachments = listOf(file("loose.txt")), modifiedAt = 1))
        store.saveSend(SendNode(SendNode.idOf(bob, "s"), bob, "s", SendNode.LEFT, at = 1, files = listOf(file("unsent.txt"))))
    }

    /** Every node but people, and every file with its content (the databases apart). */
    private fun everything(store: MailStore, data: Path): Pair<Map<String, Long>, Map<String, String>> =
        LABELS.associateWith { store.count("MATCH (n:$it) RETURN count(n)", emptyMap()) } to onDisk(data).associateWith { Files.readAllBytes(data.resolve(it)).decodeToString() }

    private fun onDisk(data: Path): List<String> = listOf("bodies", "files", "pictures", "outgoing").map(data::resolve).filter(Files::exists).flatMap { top ->
        filesUnder(top).map { data.relativize(it).joinToString("/") }
    }.sorted()

    private inner class Run(
        private val seed: Long, private val store: MailStore, private val files: ContentFiles, private val index: SearchIndex, private val outgoing: OutgoingFiles,
        private val accounts: Accounts, private val data: Path, private val before: Pair<Map<String, Long>, Map<String, String>>,
    ) {
        private val random = Random(seed)
        private val moment = Moment.entries[(seed % Moment.entries.size).toInt()]
        private val email = "ada$seed@example.com"
        private val ada = Ids.account(email)
        /** Whoever comes to write once the answers come is kept just short of it until the account's mail has gone. */
        private val late = moment.call != null && random.nextInt(3) == 0
        private val letGo = CountDownLatch(1)
        private val kept = AtomicInteger()
        @Volatile private var out: Thread? = null

        private fun keepLate() {
            store.arriving = {
                val me = Thread.currentThread()
                if (me !== out && me !== test && letGo.count > 0) {
                    kept.incrementAndGet()
                    // However it is interrupted.
                    while (true) try {
                        letGo.await()
                        break
                    } catch (_: InterruptedException) {
                    }
                    kept.decrementAndGet()
                }
            }
        }
        private val test = Thread.currentThread()

        private fun signIn() = accounts.add(SignedIn(email, json.createObjectNode().put("token", email).put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("account", email)))

        private fun until(what: String, done: () -> Boolean) {
            val end = System.nanoTime() + 30_000_000_000
            while (!done()) {
                check(System.nanoTime() < end) { "$moment: $what" }
                Thread.sleep(2)
            }
        }

        fun check() {
            // More than one batch of 200 headers, now and then.
            messages = if (random.nextInt(4) == 0) 210 + random.nextInt(30) else 3 + random.nextInt(40)
            held = CountDownLatch(1)
            reached = CountDownLatch(1)
            after = random.nextInt(when (moment.call) { "headers" -> messages; "file" -> 3; else -> minOf((messages + 2) / 3, 6) }) // three bodies come in one answer
            holds = moment.call
            signIn()
            val file = outgoing.keep("mine.txt", ByteArrayInputStream("mine".toByteArray())).id
            store.saveDraftIfNewer(DraftNode(id = "ada's$seed", rev = 1, account = ada, kind = "new", route = "new", attachments = listOf(file), modifiedAt = 1))
            val content = accounts.run(ada)!!.content
            val openers = mutableListOf<Thread>()
            fun open() {
                openers += Thread {
                    val some = (0 until messages).shuffled(random).take(5).map { Ids.message(ada, "m$it") }
                    runCatching { content.bodiesNow(some) }
                    runCatching { content.fileNow("${some.first()}:a:2") }
                }.apply { isDaemon = true; start() }
            }
            if (moment.call != null) until("it never came to it") { reached.count == 0L } else Thread.sleep(random.nextInt(250).toLong())
            if (moment == Moment.OPENING || moment == Moment.STORING_OPENED || random.nextInt(3) == 0) repeat(1 + random.nextInt(3)) { open() }
            if (random.nextBoolean()) Thread.sleep(random.nextInt(20).toLong())

            val out = Thread { accounts.remove(ada) }.apply { isDaemon = true }.also { this.out = it }
            if (late) {
                keepLate()
                held.countDown()
                until("nobody came to write") { kept.get() > 0 }
            }
            val from = System.nanoTime()
            if (!late && moment.name.startsWith("STORING")) {
                // The answers come while nothing can be written: those who wait to write are there as it is signed out of.
                store.alone {
                    held.countDown()
                    Thread.sleep(random.nextInt(60).toLong())
                    out.start()
                    Thread.sleep(random.nextInt(30).toLong())
                }
            } else out.start()
            out.join(20_000)
            check(!out.isAlive) { "$moment: still signing out" }
            // At once: not when the answers still held have come.
            check(System.nanoTime() - from < 8_000_000_000) { "$moment: signing out took ${(System.nanoTime() - from) / 1_000_000} ms" }
            nothingLeft("as it was signed out of")
            check(accounts.all().isEmpty() && accounts.run(ada) == null)

            val again = random.nextInt(3) == 0
            if (again) {
                // The old run's late answers come as the new one's mail does.
                holds = null
                signIn()
            }
            if (random.nextBoolean()) open()
            held.countDown()
            holds = null
            letGo.countDown()
            until("one kept from writing still is") { kept.get() == 0 }
            store.arriving = null
            openers.forEach { it.join(20_000) }
            check(openers.none(Thread::isAlive)) { "$moment: an opener waits for ever" }
            if (again) {
                until("signed in to again, its mail never comes: ${store.counts(ada)}, ${store.contentCounts(ada)}") {
                    store.counts(ada).fetched == messages.toLong() && store.contentCounts(ada).let { it.bodies == messages.toLong() && it.files == messages * 2L }
                }
                val known = store.contentPaths()
                until("files not known, or not there") { onDisk(data).filter { !it.startsWith("outgoing/") }.toSet() == known }
                check(index.search("kiwi", 1000).size == messages + 1)
                accounts.remove(ada)
            }
            val end = System.nanoTime() + 50_000_000
            while (System.nanoTime() < end) {
                nothingLeft("once what was on its way had come", files = false)
                Thread.sleep(5)
            }
            // Whoever wrote a temporary file takes it away.
            until("files left: ${onDisk(data) - before.second.keys}") { onDisk(data).size == before.second.size }
            nothingLeft("at the end")
        }

        private fun nothingLeft(at: String, files: Boolean = true) {
            val of = store.alone { LABELS.associateWith { store.count("MATCH (n:$it) RETURN count(n)", emptyMap()) } }
            check(of == before.first) { "$moment, $at: the store has $of, not ${before.first}" }
            check(index.search("kiwi", 1000).size == 1) { "$moment, $at: found by search" }
            // Its own temporary files may be there a moment longer.
            val disk = onDisk(data).filter { "/.tmp-" !in it }
            if (files) check(disk.associateWith { Files.readAllBytes(data.resolve(it)).decodeToString() } == before.second) { "$moment, $at: the disk has ${disk - before.second.keys}, lacks ${before.second.keys - disk.toSet()}" }
        }
    }

    private companion object {
        val LABELS = listOf("Account", "Message", "MessageId", "Thread", "Label", "Body", "Attachment", "ImapFolder", "Picture", "WebPicture", "Split", "Draft", "DraftCopy", "Send", "OutgoingFile")
    }
}
