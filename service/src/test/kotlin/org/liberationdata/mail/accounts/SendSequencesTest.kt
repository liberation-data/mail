package org.liberationdata.mail.accounts

import org.liberationdata.mail.aside
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import com.sun.net.httpserver.HttpServer
import jakarta.mail.Flags
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.MadeUpSent
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.imap.ImapSettings
import org.liberationdata.mail.imap.Presets
import org.liberationdata.mail.imap.Security
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.Date
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Made-up people pressing Send, Send again, Undo, Edit and Discard, changing From and the words, signing out and in, and
 * quitting, in any order, also while a try is going, against made-up servers that take a message, turn it down, or lose
 * its answer, and a service that stops, or whose disk is full, at any moment of a send. Whatever the order: nothing goes
 * twice unless Send again was pressed after Mail said it may, nothing is said to have gone, or not to have, or to have
 * been changed, when that isn't so, the last words written are always somewhere, and what went is in Sent once, as it
 * went. Each account's own Drafts (#43) holds only copies of the drafts kept, each once, as last written, with its files (#137, #157), and none of what
 * went or was discarded: the uploaders run between the steps, on a throw of their own, so a seed's steps are as without them.
 * Gmail gives what it sends a Message-ID of its own, and, by the seed, keeps the other headers, the one it was given elsewhere, or neither.
 * Drafts made elsewhere, and calls to Drafts that fail, are DraftSequencesTest's. Not covered: a message whose account was signed out of before the service stopped, of which nothing is kept.
 *
 * The seeds here are a few quick ones, which meet the ways this has broken before. After a change to how messages are sent, run some hundreds more, a
 * second or so each: `SEEDS=1-300 ./gradlew test --rerun --tests '*SendSequencesTest'`. A failure names its seed and steps; the
 * same seed takes the same steps.
 */
class SendSequencesTest {
    private val json = jacksonObjectMapper()
    private val dir = Files.createTempDirectory("send-sequences-test")
    private val closing = mutableListOf<() -> Unit>()
    private val http = HttpClient.newHttpClient()
    private val green = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort()).apply { start() }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        closing.asReversed().forEach { runCatching(it) }
        green.stop()
        dir.deleteRecursively()
    }

    /** What becomes of the next send, at the server or in the service; DISK_FULL: before it is handed over, or once it was taken. */
    private enum class Server {
        TAKES, TAKES_ANSWER_LOST, NOT_TAKEN_ANSWER_LOST, TURNS_DOWN, STOPS_BEFORE, STOPS_AFTER, STOPS_FILING, SLOW, SLOW_ANSWER_LOST, SLOW_TURNS_DOWN, DISK_FULL, DISK_FULL_AFTER;

        val slow get() = name.startsWith("SLOW")
        val stops get() = name.startsWith("STOPS")
    }
    /** [words]: a message's subject, and after a `+` the name of the file on it, if it has one, which is also what the file says. */
    private data class Taken(val from: String, val sendId: String, val words: String)

    /** A message's [Taken.words], as mail. */
    private fun wordsIn(raw: String) = Regex("Subject: (\\S+)").find(raw)!!.groupValues[1] + Regex("filename=\"(\\S+)\"").findAll(raw).joinToString("") { f ->
        val name = f.groupValues[1]
        if ("\r\n\r\n${Base64.getEncoder().encodeToString(name.toByteArray())}\r\n" in raw) "+$name" else "+$name broken"
    }

    private val taken = CopyOnWriteArrayList<Taken>()
    /** All that was handed over, taken or not. */
    private val handed = CopyOnWriteArrayList<Taken>()
    @Volatile private var next = Server.TAKES
    @Volatile private var finds = true
    @Volatile private var atStop: () -> Unit = {}
    /** As Mail says goodbye to the SMTP server: it went, and its copy isn't in Sent yet. */
    @Volatile private var atQuit: () -> Unit = {}
    @Volatile private var atFull: () -> Unit = {}
    @Volatile private var arrived = CountDownLatch(1)
    @Volatile private var letGo = CountDownLatch(1)

    /** What each Gmail account has in Sent, by its address, and what it keeps of a message's headers, by seed. */
    private val gmailSent = java.util.concurrent.ConcurrentHashMap<String, MadeUpSent>()
    @Volatile private var keeps = MadeUpSent.Keeps.OTHER_HEADERS
    private fun sentOf(address: String) = gmailSent.computeIfAbsent(address) { MadeUpSent().also { it.keeps = keeps } }

    /** A made-up server's part of one send of [raw]: whether it says it took it; null: no answer. */
    private fun serve(from: String, raw: String): Boolean? {
        fun take(m: Taken) { taken += m; sentOf(from).send("gm${made.incrementAndGet()}", raw) }
        val message = Taken(from, Regex("Message-ID: <(?:mail\\.)?([0-9a-f-]{36})", RegexOption.IGNORE_CASE).find(raw)!!.groupValues[1], wordsIn(raw))
        handed += message
        return when (val does = next.also { next = Server.TAKES }) {
            Server.TAKES, Server.DISK_FULL -> true.also { take(message) }
            Server.STOPS_FILING -> true.also { take(message); if (from.startsWith("imap")) atQuit = atStop }
            Server.DISK_FULL_AFTER -> true.also { take(message); atFull() }
            Server.TAKES_ANSWER_LOST -> null.also { take(message) }
            Server.NOT_TAKEN_ANSWER_LOST -> null
            Server.TURNS_DOWN -> false
            Server.STOPS_BEFORE -> null.also { atStop() }
            Server.STOPS_AFTER -> null.also { take(message); atStop() }
            else -> {
                arrived.countDown()
                letGo.await(20, TimeUnit.SECONDS)
                if (does == Server.SLOW_TURNS_DOWN) false else { take(message); true.takeIf { does == Server.SLOW } }
            }
        }
    }

    /** The drafts in each Gmail account, by its address: the draft's id, and the message it holds (its id, its subject). */
    private val gmailDrafts = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, Pair<String, String>>>()
    private val made = java.util.concurrent.atomic.AtomicInteger()

    /** The made-up Gmail's drafts; null: not a request about them. */
    private fun draftsAnswer(method: String, path: String, from: String, body: () -> String): Pair<Int, String>? {
        val drafts = gmailDrafts.computeIfAbsent(from) { java.util.concurrent.ConcurrentHashMap() }
        val raw by lazy { json.readTree(body()).let { it.path("id").asText() to String(Base64.getUrlDecoder().decode(it.path("message").path("raw").asText())) } }
        fun draft(id: String) = drafts[id]?.let { 200 to """{"id":"$id","message":{"id":"${it.first}"}}""" } ?: (404 to "{}")
        fun hold(id: String): Pair<Int, String> { drafts[id] = "dm${made.incrementAndGet()}" to wordsIn(raw.second); return draft(id) }
        val id = path.substringAfter("/drafts", "-").takeIf { it != "-" }?.removePrefix("/") ?: return null
        return when {
            // Mail looks one up only when a making's answer was lost, and none is here.
            id.isEmpty() -> if (method == "POST") hold("r${made.incrementAndGet()}") else 200 to "{}"
            id == "send" -> if (raw.first !in drafts) 404 to "{}" else {
                val before = taken.size
                val answer = serve(from, raw.second)
                // What Gmail sends from a draft is a draft no more, whether or not its answer is heard.
                if (taken.size > before) drafts.remove(raw.first)
                when (answer) { true -> 200 to """{"id":"gm1"}"""; false -> 400 to "{}"; null -> 500 to "{}" }
            }
            method == "PUT" && id in drafts -> hold(id)
            method == "DELETE" -> (if (drafts.remove(id) != null) 204 else 404) to "{}"
            else -> draft(id)
        }
    }

    private fun gmail(): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val from = ex.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
            val (status, body) = when {
                path.endsWith("/settings/sendAs") -> 200 to """{"sendAs":[]}"""
                path.endsWith("/messages/send") -> when (serve(from, String(Base64.getUrlDecoder().decode(json.readTree(ex.requestBody).path("raw").asText())))) {
                    true -> 200 to """{"id":"gm1"}"""
                    false -> 400 to "{}"
                    null -> 500 to "{}"
                }
                path.endsWith("/messages") || "/messages/" in path -> {
                    val sent = sentOf(from).also { it.lags = !finds }
                    sent.answer(path, ex.requestURI.rawQuery)?.let { 200 to json.writeValueAsString(it) } ?: (404 to "{}")
                }
                else -> draftsAnswer(ex.requestMethod, path, from) { String(ex.requestBody.readAllBytes()) } ?: (404 to "{}")
            }
            ex.sendResponseHeaders(status, if (status == 204) -1 else body.length.toLong())
            ex.responseBody.use { if (status != 204) it.write(body.toByteArray()) }
        }
        server.start()
        closing += { server.stop(0) }
        return "http://127.0.0.1:${server.address.port}"
    }

    /** [files]: what it takes it files in Sent itself, as Zoho Mail does (when [finds]). */
    private fun smtp(from: String, files: Boolean): Int {
        val socket = ServerSocket(0)
        closing += { socket.close() }
        Thread {
            while (true) {
                val c = runCatching { socket.accept() }.getOrNull() ?: break
                Thread {
                    c.use {
                        val input = c.getInputStream().bufferedReader()
                        fun say(line: String) = c.getOutputStream().run { write("$line\r\n".toByteArray()); flush() }
                        runCatching {
                            say("220 fake ESMTP")
                            while (true) {
                                val line = input.readLine() ?: break
                                if (line.startsWith("QUIT")) { atQuit().also { atQuit = {} }; break }
                                if (!line.startsWith("DATA")) { say("250 ok"); continue }
                                say("354 go ahead")
                                val raw = generateSequence { input.readLine()?.takeIf { it != "." } }.joinToString("\r\n")
                                val before = taken.size
                                val answer = serve(from, raw)
                                if (files && finds && taken.size > before && taken.any { it.sendId in raw }) green.managers.imapHostManager.getFolder(green.managers.userManager.getUser(from), "Sent")
                                    .appendMessage(MimeMessage(Session.getInstance(Properties()), raw.byteInputStream()), Flags(Flags.Flag.SEEN), Date())
                                say(if (answer ?: break) "250 ok" else "554 no")
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
        return socket.localPort
    }

    private val gmail by lazy { gmail() }

    private inner class Service(val home: Path, val entries: List<AccountEntry>) {
        val store = MailStore(home.resolve("mail.db"))
        private val secrets = MemorySecrets()
        private val list = AccountList(home.resolve("accounts.json"))
        val accounts = Accounts(store, secrets, list, ContentFiles(home), null, gmailFor = { GmailClient(OAuthToken(it), RateLimiter(1e6), base = gmail) }, signIn = null, sync = false, log = {})
        private val secret = "s".repeat(64)
        private val port = ServerSocket(0).use { it.localPort }
        private val api = ApiServer(store, null, port, secret = secret, accounts = accounts, log = {})

        init {
            for (e in entries) if (store.account(e.id) == null) store.saveAccount(AccountNode(id = e.id, provider = e.provider, email = e.email))
            signIn(entries)
            api.start()
        }

        fun signIn(now: List<AccountEntry>) {
            for (e in now) {
                if (store.account(e.id) == null) store.saveAccount(AccountNode(id = e.id, provider = e.provider, email = e.email))
                if (e.provider == "imap") secrets.put(e.secretName, "made-up-app-password")
                else accounts.signIns.putToken(e.email, json.createObjectNode().put("token", e.email).put("refresh_token", "rt").put("expiry", "2999-01-01T00:00:00Z"))
            }
            list.save(now)
            accounts.startAll()
        }

        /** What the IMAP account's sync does, each 2 minutes or when asked. */
        fun round(id: String) = accounts.run(id)?.run { engine.run(); afterSync?.invoke { false } }

        fun stop() { api.stop(); accounts.runs().forEach { it.stop() }; store.close() }

        /** The store as it is on the disk now. */
        fun copied(): Path = Files.createTempDirectory(dir, "home").also { to -> for (f in home.listDirectoryEntries("mail.db*")) Files.copy(f, to.resolve(f.name))
            home.resolve("outgoing").toFile().copyRecursively(to.resolve("outgoing").toFile())
        }

        /** A file that says its own name, attached. */
        fun attach(name: String): String {
            val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/outgoing?name=$name")).header("X-Mail-Secret", secret).POST(HttpRequest.BodyPublishers.ofString(name)).build()
            return json.readTree(http.send(req, HttpResponse.BodyHandlers.ofString()).body())["id"].asText()
        }

        fun call(method: String, path: String, body: Any? = null): Pair<Int, Map<String, Any?>> {
            val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).header("Content-Type", "application/json").header("X-Mail-Secret", secret)
                .method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody())
            val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
            return res.statusCode() to json.readValue(res.body())
        }
    }

    /** A message as the window has it: in Compose, or in its Outbox not sent, [looked] for and not found or not. */
    private class Message(val draft: String, var sendId: String, var from: String, var words: String, var rev: Long, var pressed: Boolean, var tries: Int) {
        var composing = true
        var looked = false
    }

    private inner class Person(val seed: Int, val entries: List<AccountEntry>) {
        val random = Random(seed)
        val steps = mutableListOf<String>()
        var signedIn = entries
        var mail = Service(Files.createTempDirectory(dir, "home"), entries)
        val window = mutableListOf<Message>()
        var versions = 0
        /** The last words of each message, which must be somewhere, and the account they were written in. */
        val written = mutableMapOf<String, String>()
        /** Each send id's presses of Send again after Mail said it may have gone and wasn't found. */
        val asked = mutableMapOf<String, Int>()
        var going: CompletableFuture<*>? = null
        var goes: Message? = null
        var diskFull = false
        val discarded = mutableSetOf<String>()
        /** When the uploaders run: not [random]'s, which the steps are. */
        val uploading = Random(seed + 1_000_000)
        /** The copies in an account's Drafts as it was signed out of: its own drafts since, and left there. */
        val left = mutableSetOf<String>()
        val forgotten = mutableSetOf<String>()
        /** What files are attached: not [random]'s either. */
        val attaching = Random(seed + 2_000_000)
        /** Each file's id, by its name. */
        val fileIds = mutableMapOf<String, String>()

        fun subject(words: String) = words.substringBefore('+')
        fun files(words: String) = words.substringAfter('+', "").let { if (it.isEmpty()) emptyList() else listOf(fileIds.getValue(it)) }
        fun words(d: Map<String, Any?>) = d["subject"] as String + (d["attachments"] as List<*>).joinToString("") { id -> "+" + fileIds.entries.single { it.value == id }.key }

        /** What [m] says next: other words, or only another file, or none, or the one it has. */
        fun changed(m: Message): String {
            val n = "${++versions}-$seed"
            val had = m.words.substringAfter('+', "")
            val only = m.words.isNotEmpty() && attaching.nextInt(5) == 0
            val file = if (only) (if (had.isEmpty() || attaching.nextBoolean()) "f$n" else "") else listOf("f$n", had, "").random(attaching)
            if (file == "f$n") fileIds[file] = mail.attach(file)
            return (if (only) subject(m.words) else "v$n") + if (file.isEmpty()) "" else "+$file"
        }

        fun fail(why: String): Nothing = throw AssertionError("$why\nseed $seed\n${steps.joinToString("\n")}\ntaken $taken")

        fun save(m: Message, open: Boolean = true): Int {
            val rev = ++m.rev
            return mail.call("PUT", "/api/drafts/${m.draft}", mapOf("id" to m.draft, "rev" to rev, "account" to m.from, "kind" to "new", "route" to "new", "to" to "tess@example.com", "subject" to subject(m.words),
                "html" to "<p>Hi</p>", "attachments" to files(m.words), "sendId" to m.sendId.takeIf { m.pressed }, "open" to open)).first
        }

        fun write(m: Message, words: String = changed(m)) {
            written.remove(m.words)
            m.words = words
            // One whose account has been signed out of can't be kept: the person's doing.
            if (signedIn.any { it.email == m.from }) written[words] = m.from
        }

        fun send(m: Message, whileGoing: Boolean = false) {
            val anyway = !m.composing && m.looked
            if (m.composing) { m.pressed = true; save(m) }
            val body = mapOf("to" to "tess@example.com", "subject" to subject(m.words), "text" to "Hi", "html" to "<p>Hi</p>", "attachments" to files(m.words), "sendId" to m.sendId, "draft" to m.draft, "account" to m.from) +
                (if (m.tries > 0) mapOf("retry" to true) else emptyMap()) + (if (anyway) mapOf("anyway" to true) else emptyMap())
            if (anyway) asked.merge(m.sendId, 1, Int::plus)
            m.composing = false
            m.looked = false
            m.tries++
            val service = mail
            var stopped: Path? = null
            atStop = {
                stopped = service.copied()
                // The stopped one's copy in Sent isn't made: its connection there has gone with it.
                if (next == Server.TAKES) for (e in signedIn) if (e.provider == "imap") green.managers.userManager.getUser(e.email).setPassword("gone")
            }
            val server = next
            diskFull = diskFull || server == Server.DISK_FULL || server == Server.DISK_FULL_AFTER
            // The window loses the answer: the service finishes meanwhile, or only later.
            if (server.slow) {
                arrived = CountDownLatch(1)
                letGo = CountDownLatch(1)
                val answer = aside { runCatching { service.call("POST", "/api/send", body) } }
                while (!arrived.await(5, TimeUnit.MILLISECONDS)) if (answer.isDone) { next = Server.TAKES; return hear(m, answer.get().getOrThrow()) }
                going = answer
                goes = m
                steps += "  no answer yet"
                return
            }
            atFull = { diskFull(service.home, true) }
            if (server == Server.DISK_FULL) atFull()
            val handedBefore = handed.size
            // Asked for again while the first try is still going, or beside another message's that is.
            val answer = if (!whileGoing) service.call("POST", "/api/send", body) else aside { service.call("POST", "/api/send", body) }.let {
                Thread.sleep(40)
                finish()
                it.get()
            }
            next = Server.TAKES
            onlyAsked()
            answered(m)
            atQuit = {}
            for (e in signedIn) if (e.provider == "imap") green.managers.userManager.getUser(e.email).setPassword("made-up-app-password")
            if (server == Server.DISK_FULL || server == Server.DISK_FULL_AFTER) diskFull(service.home, false)
            if (server == Server.DISK_FULL && handed.size > handedBefore) fail("handed over, with that not kept")
            stopped?.let {
                steps += "  the service stopped"
                service.stop()
                forget()
                mail = Service(it, signedIn)
                return
            }
            if (random.nextInt(8) == 0) { steps += "  its answer didn't reach the window: $answer"; return }
            hear(m, answer)
        }

        @Suppress("UNCHECKED_CAST")
        fun hear(m: Message, answer: Pair<Int, Map<String, Any?>>) {
            val (status, said) = answer
            steps += "  $status $said"
            val went = taken.filter { it.sendId == m.sendId }
            if (status == 200) {
                if (went.isEmpty()) fail("said sent, and it wasn't")
                val kept = said["draft"] as Map<String, Any?>?
                if (kept == null && went.none { it.words == m.words && it.from == m.from }) fail("${m.words} said sent, and other words went")
                if (kept != null && words(kept) != m.words) fail("${m.words} kept as ${words(kept)}")
                if (kept != null && m.sendId !in forgotten && handed.filter { it.sendId == m.sendId }.all { it.words == m.words && it.from == m.from }) fail("said to have been changed, and it wasn't")
                if (kept == null && drafts().any { it["id"] == m.draft }) fail("said sent, and its draft is still there")
                if (kept != null && drafts().none { it["id"] == kept["id"] }) fail("said kept, and it isn't")
                window -= m
                mail.call("DELETE", "/api/drafts/${m.draft}?rev=${m.rev}")
            } else {
                if (went.isNotEmpty() && m.sendId !in forgotten && said["uncertain"] != true) fail("said not sent, and it was")
                m.looked = said["looked"] == true
            }
        }

        @Suppress("UNCHECKED_CAST")
        fun drafts() = mail.call("GET", "/api/drafts").second["drafts"] as List<Map<String, Any?>>

        fun open(d: Map<String, Any?>) {
            val sendId = d["sendId"] as String?
            window += Message(d["id"] as String, sendId ?: UUID.randomUUID().toString(), d["account"] as String, words(d), (d["rev"] as Number).toLong(), sendId != null, if (sendId != null) 1 else 0)
        }

        fun finish() {
            letGo.countDown()
            going?.get()
            going = null
            onlyAsked()
            goes?.let(::answered)
            goes = null
        }

        /** [m]'s try is over: pressing Send again was for that one only. */
        fun answered(m: Message) {
            if ((asked[m.sendId] ?: 0) < 99) asked[m.sendId] = maxOf(0, taken.count { it.sendId == m.sendId } - 1)
        }

        /** The service has stopped: nothing is known any more of the sends from an account signed out of. */
        fun forget() {
            forgotten += taken.filter { t -> signedIn.none { it.email == t.from } }.map { it.sendId }
            for (id in forgotten) asked[id] = 99
        }

        fun discard(id: String, rev: Long, words: String, undo: () -> Unit) {
            mail.call("DELETE", "/api/drafts/$id?rev=$rev")
            if (random.nextInt(3) == 0) return undo().also { steps += "  and Undo" }
            discarded += id
            written.remove(words)
        }

        fun step() {
            val m = window.randomOrNull(random)
            when (val n = if (m == null) listOf(0, 0, 0, 1, 1, 2, 3).random(random) else random.nextInt(29)) {
                0 -> if (m == null || window.size < 2) {
                    val from = signedIn.randomOrNull(random)?.email ?: return
                    val new = Message(UUID.randomUUID().toString(), UUID.randomUUID().toString(), from, "", 0, false, 0)
                    write(new)
                    steps += "new message ${new.words} from $from"
                    save(new)
                    window += new
                }
                1 -> drafts().filter { d -> window.none { it.draft == d["id"] } }.randomOrNull(random)?.let { steps += "open draft ${words(it)}"; open(it) }
                2 -> {
                    // Quit: what is in the windows is saved; or only the service stops, and the window goes on.
                    val quit = random.nextBoolean()
                    steps += if (quit) "quit, and start again" else "the service stops, and starts again"
                    if (going != null && random.nextBoolean()) finish()
                    if (quit) for (w in window) if (w.composing) save(w)
                    val old = mail
                    val home = old.copied()
                    if (going != null) {
                        atStop = {}
                        val before = taken.size
                        finish()
                        if (taken.size > before) steps += "  it went as Mail stopped"
                    }
                    old.stop()
                    // Known and left: signing out forgets how its sends went once the service stops too.
                    forget()
                    mail = Service(home, signedIn)
                    if (quit) { window.clear(); drafts().filter { it["open"] == true }.forEach(::open) }
                }
                3 -> {
                    val e = entries.random(random)
                    if (e in signedIn) {
                        steps += "sign out of ${e.email}"
                        left += inDrafts(e).map { it.first }
                        mail.accounts.remove(e.id)
                        forgotten += taken.filter { it.from == e.email }.map { it.sendId }
                        signedIn = signedIn - e
                        // Its drafts go with it: the person's doing. What a window still holds stays there.
                        written.entries.removeIf { it.value == e.email }
                    } else {
                        steps += "sign in to ${e.email}"
                        signedIn = signedIn + e
                        mail.signIn(signedIn)
                    }
                }
                in 4..6 -> if (m!!.composing) { write(m); steps += "write ${m.words}"; if (random.nextInt(4) > 0) save(m) }
                7 -> if (m!!.composing) signedIn.randomOrNull(random)?.let { m.from = it.email; write(m, m.words); steps += "${m.words} from ${it.email}"; save(m) }
                8 -> if (m!!.composing) { steps += "close ${m.words}"; save(m, open = false); window -= m }
                9, 10, 11 -> if (!m!!.composing) { steps += "edit ${m.words}"; m.composing = true; m.looked = false; if (random.nextBoolean()) { write(m); steps += "write ${m.words}"; save(m) } }
                12 -> if (going != null) { steps += "the slow send ends"; finish() }
                13 -> for (e in signedIn) if (e.provider == "imap" && going == null) { steps += "the sync's round"; mail.round(e.id); inSent(e, true) }
                14 -> if (m!!.composing) {
                    steps += "discard ${m.words}"
                    window -= m
                    discard(m.draft, m.rev, m.words) { save(m, open = false) }
                }
                15 -> if (m!!.composing) { steps += "send ${m.words}, and Undo"; m.pressed = true; save(m) }
                else -> if (n >= 16) {
                    finds = random.nextBoolean()
                    next = Server.entries.filter { going == null || (!it.slow && !it.stops && !it.name.startsWith("DISK")) }.random(random)
                    val whileGoing = going != null
                    steps += "${if (m!!.composing) "send" else if (m.looked) "send again, told it may have gone," else "send again"} ${m.words} from ${m.from}: $next, search ${if (finds) "finds" else "lags"}"
                    send(m, whileGoing)
                }
            }
        }

        /** What is in Sent went, each once, as it went; [all] that did is there after a round. */
        fun inSent(e: AccountEntry, all: Boolean) {
            // One with files that couldn't be made waits 10 minutes for its next try (ImapOutbox.copyAgain): its account's work started again doesn't.
            if (all && mail.store.sendsToFile().any { !it.files.isNullOrEmpty() }) { mail.accounts.startAll(); mail.round(e.id) }
            val copies = green.managers.imapHostManager.getFolder(green.managers.userManager.getUser(e.email), "Sent").messages.map { it.mimeMessage }
            for ((id, n) in copies.groupingBy { it.messageID }.eachCount()) if (n > 1) fail("$id is in Sent $n times")
            for (c in copies) if (taken.none { it.sendId in c.messageID && it.words == wordsIn(c) }) fail("${c.subject} is in Sent, and that didn't go")
            if (all && mail.store.sendsToFile().isNotEmpty()) fail("one that went isn't filed in Sent")
            if (all) for (s in mail.store.sendsOf(e.id)) if (s.went && copies.none { s.sendId in it.messageID }) fail("${s.sendId} went, and isn't in Sent")
        }

        private fun wordsIn(m: jakarta.mail.internet.MimeMessage) = wordsIn(String("Subject: ${m.subject}\r\n\r\n".toByteArray() + m.inputStream.readAllBytes()))

        /** What is in an account's own Drafts: each one's id, and its words. */
        fun inDrafts(e: AccountEntry): List<Pair<String, String>> =
            if (e.provider != "imap") gmailDrafts[e.email].orEmpty().map { (id, held) -> "${e.email} $id" to held.second }
            else green.managers.imapHostManager.getFolder(green.managers.userManager.getUser(e.email), "Drafts").messages.filter { !it.isSet(Flags.Flag.DELETED) }.map { "${e.email} ${it.uid}" to wordsIn(it.mimeMessage) }

        /** Each account's uploader makes its Drafts follow the store, as it does a while after each change. */
        fun upload() {
            steps += "  the drafts are copied"
            for (e in signedIn) mail.accounts.run(e.id)!!.drafts!!.round(all = true)
            for (e in signedIn) {
                val kept = drafts().filter { it["account"] == e.email }.map(::words)
                val copies = inDrafts(e).filter { it.first !in left }.map { it.second }
                (copies - kept.toSet()).firstOrNull()?.let { fail("$it is in ${e.email}'s Drafts, and no draft here says that") }
                if (copies.size != copies.toSet().size) fail("${e.email}'s Drafts holds one twice: $copies")
            }
        }

        /** Whether [d]'s files are still here: signing out took them with the account's drafts, and a window still open names them. No copy is made without them. */
        fun filesHere(d: Map<String, Any?>) = (d["attachments"] as List<*>).map { it as String }.let { mail.accounts.outgoing.kept(it).size == it.size }

        /** Once each draft has been changed again (one whose copy went elsewhere is copied only then), each with its files here has its copy. */
        fun allCopied() {
            for (d in drafts()) mail.call("PUT", "/api/drafts/${d["id"]}", d + ("rev" to (d["rev"] as Number).toLong() + 1)).let { if (it.first != 200) fail("${words(d)} isn't kept again: $it") }
            upload()
            for (e in signedIn) {
                val kept = drafts().filter { it["account"] == e.email && filesHere(it) }.map(::words)
                val copies = inDrafts(e).filter { it.first !in left }.map { it.second }
                if (copies.sorted() != kept.sorted()) fail("${e.email}'s Drafts holds $copies, and its drafts here are $kept")
            }
        }

        fun onlyAsked() {
            for ((id, n) in taken.groupingBy { it.sendId }.eachCount()) if (n > 1 + (asked[id] ?: 0)) fail("$id sent $n times, asked for again ${asked[id] ?: 0}")
        }

        fun check() {
            onlyAsked()
            val somewhere = window.map { it.words } + drafts().map(::words) + taken.map { it.words }
            if (!diskFull) drafts().firstOrNull { it["id"] in discarded }?.let { fail("${words(it)} was discarded, and is back") }
            for (e in signedIn) if (e.provider == "imap") inSent(e, false)
            for ((words, _) in written) if (words !in somewhere) fail("$words is nowhere")
        }

        fun live() {
            try {
                repeat(30) {
                    step()
                    // Not while a send is going, which holds the account's drafts until it is let go.
                    if (going == null) { if (uploading.nextBoolean()) upload(); check() }
                }
                finish()
                upload()
                check()
                allCopied()
            } finally {
                letGo.countDown()
                runCatching { mail.stop() }
            }
        }
    }

    @Test
    fun `whatever is pressed, and whenever Mail stops, nothing goes twice unasked, is said wrongly, or is lost`() {
        val seeds = System.getenv("SEEDS")?.split("-")?.map { it.toInt() }?.let { (from, to) -> (from..to).toList() } ?: SEEDS
        val gmails = listOf(AccountEntry("ada@example.org"), AccountEntry("bob@example.org"))
        val failures = mutableListOf<String>()
        for (seed in seeds) {
            taken.clear()
            handed.clear()
            gmailDrafts.clear()
            gmailSent.clear()
            keeps = when (seed % 5) { 0 -> MadeUpSent.Keeps.ORIGINAL_MESSAGE_ID; 1 -> MadeUpSent.Keeps.NEITHER; else -> MadeUpSent.Keeps.OTHER_HEADERS }
            val entries = if (seed % 3 != 0) gmails else {
                val email = "imap$seed@example.org"
                val user = green.setUser(email, email, "made-up-app-password")
                for (folder in listOf("Sent", "Drafts")) green.managers.imapHostManager.createMailbox(user, folder)
                listOf(gmails[0], AccountEntry(email, provider = "imap", imap = ImapSettings(Presets.ICLOUD, null, "127.0.0.1", green.imap.port, Security.NONE, "127.0.0.1", smtp(email, files = seed % 2 != 0), Security.NONE, email)))
            }
            try { Person(seed, entries).live() } catch (e: Throwable) { failures += "${e.javaClass.simpleName}: ${e.message}" + if (e is AssertionError) "" else e.stackTrace.take(6).joinToString("\n  ", "\n  ") }
        }
        if (failures.isNotEmpty()) throw AssertionError("${failures.size} of ${seeds.size} failed\n\n${failures.sortedBy { it.length }.take(4).joinToString("\n\n")}")
    }

    private companion object {
        val SEEDS = listOf(197, 214, 285, 945, 4099, 4161, 4378, 4397, 4537)
    }
}
