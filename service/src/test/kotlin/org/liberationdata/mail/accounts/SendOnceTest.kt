package org.liberationdata.mail.accounts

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
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Look
import org.liberationdata.mail.gmail.MadeUpSent
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.gmail.asDraft
import org.liberationdata.mail.imap.ImapSettings
import org.liberationdata.mail.imap.Presets
import org.liberationdata.mail.imap.Security
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.SendNode
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.Base64
import java.util.Date
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.withLock
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The disk of the store in [home] full, or not: each write to it fails. */
internal fun diskFull(home: Path, full: Boolean, atCommit: Boolean = false) = DriverManager.getConnection("jdbc:sqlite:${home.resolve("mail.db")}").use { c ->
    fun ask(sql: String) = c.createStatement().use { s -> s.executeQuery(sql).use { r -> generateSequence { if (r.next()) r.getString(1) else null }.toList() } }
    c.createStatement().use { s ->
        s.execute("PRAGMA busy_timeout = 5000")
        // A deferred reference to nothing: each write is taken, and its commit fails.
        if (full && atCommit) s.execute("CREATE TABLE full_none (id INTEGER PRIMARY KEY)")
        if (full && atCommit) s.execute("CREATE TABLE full_commit (id INTEGER REFERENCES full_none (id) DEFERRABLE INITIALLY DEFERRED)")
        val fails = if (atCommit) "INSERT INTO full_commit VALUES (1)" else "SELECT RAISE(ABORT, 'full')"
        if (full) for (t in ask("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'full_%' AND sql NOT LIKE '%VIRTUAL%'")) for (does in listOf("INSERT", "UPDATE", "DELETE"))
            s.execute("CREATE TRIGGER \"full $t $does\" BEFORE $does ON \"$t\" BEGIN $fails; END")
        else for (t in ask("SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'full %'")) s.execute("DROP TRIGGER \"$t\"")
        if (!full) for (t in listOf("full_commit", "full_none")) s.execute("DROP TABLE IF EXISTS $t")
    }
}

/**
 * A message is sent once whenever Mail stops: at each moment of a send, the store as it is on the disk then is what the
 * next service starts on, and Send again (the window's, from the draft) is asked of that one. Through the API, against
 * made-up servers on this computer: never a real mail server.
 */
class SendOnceTest {
    /** A moment of a send, told by the made-up server it talks to. */
    private enum class Moment { SIGNING_IN, HANDED_OVER, TAKEN }

    private val json = jacksonObjectMapper()
    private val dir = Files.createTempDirectory("send-once-test")
    private val green = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort()).apply { start() }
    private val email = "ada@example.org"
    private val user = green.setUser(email, email, "made-up-app-password")
    private val mailboxes = green.managers.imapHostManager.apply { createMailbox(user, "Sent"); createMailbox(user, "Drafts") }
    private val sentFolder get() = mailboxes.getFolder(user, "Sent")
    private val logged = CopyOnWriteArrayList<String>()
    private val closing = mutableListOf<() -> Unit>()
    private val sendId = "0b5b1a52-6c6e-4c1f-8a7d-2e9f1c3b5a7d"
    private val draftId = "7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c8d"

    /** The messages a made-up server took, as handed to it. */
    private val taken = CopyOnWriteArrayList<String>()

    /** Called at each moment, once each: a test stops Mail there. */
    private val at = java.util.concurrent.ConcurrentHashMap<Moment, () -> Unit>()
    private fun reached(m: Moment) = at.remove(m)?.invoke() ?: Unit

    /** Whether the server answers for the message it took, or closes the connection without a word. */
    @Volatile private var answers = true

    /** What the server says of a message at its end. */
    @Volatile private var verdict = "250 ok"

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        closing.asReversed().forEach { runCatching(it) }
        green.stop()
        dir.deleteRecursively()
    }

    /** A made-up SMTP server, which files what it takes in Sent itself if [files] (Zoho Mail does, iCloud Mail doesn't). */
    private fun smtp(files: Boolean): Int {
        val socket = ServerSocket(0)
        closing += { socket.close() }
        Thread {
            while (true) (runCatching { socket.accept() }.getOrNull() ?: break).use { c ->
                val input = c.getInputStream().bufferedReader()
                fun say(line: String) = c.getOutputStream().run { write("$line\r\n".toByteArray()); flush() }
                runCatching {
                    say("220 fake ESMTP")
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.startsWith("EHLO")) reached(Moment.SIGNING_IN)
                        // Mail says goodbye once it has the answer and has kept it.
                        if (line.startsWith("QUIT")) { reached(Moment.TAKEN); break }
                        if (!line.startsWith("DATA")) { say("250 ok"); continue }
                        say("354 go ahead")
                        val text = generateSequence { input.readLine()?.takeIf { it != "." } }.joinToString("\r\n")
                        if (verdict.startsWith("250")) {
                            taken += text
                            if (files) sentFolder.appendMessage(MimeMessage(Session.getInstance(Properties()), text.byteInputStream()), Flags(Flags.Flag.SEEN), Date())
                        }
                        reached(Moment.HANDED_OVER)
                        if (!answers) break
                        say(verdict)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        return socket.localPort
    }

    /** Whether the made-up Gmail lists what it took in Sent yet. */
    @Volatile private var gmailFinds = false
    @Volatile private var gmailSent = MadeUpSent()
    private val gmailTook = java.util.concurrent.atomic.AtomicInteger()

    /** The made-up Gmail's one draft: its message's id, and the message. */
    @Volatile private var gmailDraft: Pair<String, String>? = null
    @Volatile private var gmailDrafts = 0

    /** Run as the made-up Gmail is asked for its draft, before it answers. */
    @Volatile private var gmailAsked: () -> Unit = {}

    private fun gmail(): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            if (ex.requestMethod == "GET" && path.endsWith("/drafts/r1")) gmailAsked()
            val (status, body) = when {
                path.endsWith("/settings/sendAs") -> 200.also { reached(Moment.SIGNING_IN) } to """{"sendAs":[]}"""
                path.endsWith("/drafts/send") && gmailDraft == null -> 404 to "{}"
                path.endsWith("/messages/send") || path.endsWith("/drafts/send") -> {
                    val sent = String(ex.requestBody.readAllBytes())
                    taken += sent
                    val id = "gm${gmailTook.incrementAndGet()}"
                    gmailSent.send(id, String(Base64.getUrlDecoder().decode(json.readTree(sent).findValue("raw").asText())))
                    // One sent from its draft is that draft no more.
                    if (path.endsWith("/drafts/send")) gmailDraft = null
                    reached(Moment.HANDED_OVER)
                    if (answers) 200 to """{"id":"$id"}""" else 500 to "{}"
                }
                ex.requestMethod == "POST" && path.endsWith("/drafts") || ex.requestMethod == "PUT" -> {
                    gmailDraft = "dm${++gmailDrafts}" to String(Base64.getUrlDecoder().decode(json.readTree(ex.requestBody).path("message").path("raw").asText()))
                    200 to """{"id":"r1","message":{"id":"dm$gmailDrafts"}}"""
                }
                path.endsWith("/drafts/r1") && gmailDraft != null ->
                    if (ex.requestMethod == "DELETE") 200.also { gmailDraft = null } to "{}" else 200 to """{"id":"r1","message":{"id":"${gmailDraft!!.first}"}}"""
                path.endsWith("/messages") || "/messages/" in path -> {
                    gmailSent.lags = !gmailFinds
                    gmailSent.answer(path, ex.requestURI.rawQuery)?.let { 200 to json.writeValueAsString(it) } ?: (404 to "{}")
                }
                else -> 404 to "{}"
            }
            ex.sendResponseHeaders(status, body.length.toLong())
            ex.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        closing += { server.stop(0) }
        return "http://127.0.0.1:${server.address.port}"
    }

    /** The service, on the store in [home]. */
    private inner class Service(val home: Path, val entry: AccountEntry, gmail: String?, copyDraftsWithin: java.time.Duration = java.time.Duration.ofSeconds(10)) {
        val store = MailStore(home.resolve("mail.db"))
        private val secrets = MemorySecrets()
        private val list = AccountList(home.resolve("accounts.json"))
        val accounts = Accounts(
            store, secrets, list, ContentFiles(home), null,
            gmailFor = { GmailClient(OAuthToken(it), RateLimiter(1e6), base = gmail ?: error("no Gmail here")) }, signIn = null, sync = false, log = { logged += it }, copyDraftsWithin = copyDraftsWithin,
        )
        private val secret = "s".repeat(64)
        private val port = ServerSocket(0).use { it.localPort }
        private val api = ApiServer(store, null, port, secret = secret, accounts = accounts, log = { logged += it })

        init {
            signIn()
            api.start()
            closing += { api.stop(); accounts.runs().forEach { it.stop() }; store.close() }
        }

        fun signIn() {
            list.save(listOf(entry))
            if (store.account(entry.id) == null) store.saveAccount(AccountNode(id = entry.id, provider = entry.provider, email = entry.email))
            if (entry.provider == "imap") secrets.put(entry.secretName, "made-up-app-password")
            else accounts.signIns.putToken(entry.email, json.createObjectNode().put("token", "t").put("refresh_token", "rt").put("expiry", "2999-01-01T00:00:00Z"))
            accounts.startAll()
        }

        /** A second Gmail account, beside [entry]. */
        fun alsoSignIn(other: AccountEntry) {
            list.save(listOf(entry, other))
            store.saveAccount(AccountNode(id = other.id, provider = other.provider, email = other.email))
            accounts.signIns.putToken(other.email, json.createObjectNode().put("token", "t").put("refresh_token", "rt").put("expiry", "2999-01-01T00:00:00Z"))
            accounts.startAll()
        }

        fun call(method: String, path: String, body: Any? = null): Pair<Int, Map<String, Any?>> {
            val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).header("Content-Type", "application/json").header("X-Mail-Secret", secret)
                .method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody())
            val res = HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString())
            return res.statusCode() to json.readValue(res.body())
        }

        /** As Compose does when Send is pressed: the draft kept as it goes, then, after Undo's wait, the send. */
        fun compose(rev: Int = 1, html: String = "<p>Friday works.</p>", open: Boolean = true, account: String = entry.email, attachments: List<String> = attached) =
            call("PUT", "/api/drafts/$draftId", mapOf("id" to draftId, "rev" to rev, "account" to account, "kind" to "new", "route" to "new", "to" to "tess@example.com", "subject" to "Lunch", "html" to html, "attachments" to attachments, "sendId" to sendId, "open" to open))

        /** A file attached in Compose. */
        fun attach(name: String, content: ByteArray): String {
            val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/outgoing?name=${java.net.URLEncoder.encode(name, Charsets.UTF_8)}")).header("X-Mail-Secret", secret)
                .POST(HttpRequest.BodyPublishers.ofByteArray(content)).build()
            return json.readTree(HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString()).body())["id"].asText()
        }

        fun send(vararg more: Pair<String, Any?>) = call("POST", "/api/send", mapOf("to" to "tess@example.com", "subject" to "Lunch", "text" to "Friday works.", "html" to "<p>Friday works.</p>", "sendId" to sendId, "attachments" to attached, "draft" to draftId, "account" to entry.email, *more))

        fun sendAgain(vararg more: Pair<String, Any?>) = send("retry" to true, *more)

        @Suppress("UNCHECKED_CAST")
        val drafts get() = call("GET", "/api/drafts").second["drafts"] as List<Map<String, Any?>>

        /** What its sync does, each 2 minutes or when asked. */
        fun round() = accounts.run(entry.id)!!.run { engine.run(); afterSync?.invoke { false } }

        /** What its uploader does a while after each change (#43): the account's own Drafts follow the drafts here. */
        fun copyDrafts() = accounts.run(entry.id)!!.drafts!!.round(all = true)
    }

    private fun imap(service: String, port: Int) = AccountEntry(
        email, provider = "imap", imap = ImapSettings(service, null, "127.0.0.1", green.imap.port, Security.NONE, "127.0.0.1", port, Security.NONE, email),
    )

    private var homes = 0

    /** The files on the message, by id, once a test has attached some. */
    @Volatile private var attached = emptyList<String>()
    private val content = kotlin.random.Random(1).nextBytes(150_000)

    private fun filesIn(m: MimeMessage) = (m.content as jakarta.mail.internet.MimeMultipart).let { p -> (1 until p.count).map { i -> p.getBodyPart(i).let { it.fileName to it.inputStream.readAllBytes().toList() } } }
    private val theFile get() = listOf("Πλάνο.bin" to content.toList())
    private fun takenFiles() = taken.map { filesIn(MimeMessage(Session.getInstance(Properties()), (if (it.startsWith("{")) String(Base64.getUrlDecoder().decode(json.readTree(it).findValue("raw").asText())) else it).byteInputStream())) }

    /** The store as it is on the disk now, in a folder of its own: what a stop of the process at this moment leaves. */
    private fun Service.stoppedNow(): Path = Files.createDirectories(dir.resolve("home-${++homes}")).also { to ->
        for (f in home.listDirectoryEntries("mail.db*")) Files.copy(f, to.resolve(f.name))
        home.resolve("outgoing").toFile().copyRecursively(to.resolve("outgoing").toFile())
    }

    private fun home() = Files.createDirectories(dir.resolve("home-${++homes}"))

    /** Sends, with Mail stopped at [moment], its draft [copied] to the account's Drafts before: the service started after it. The one stopped is let go its way, and told nothing to. */
    private fun stoppedAt(moment: Moment, entry: AccountEntry, gmail: String? = null, copied: Boolean = false, withFile: Boolean = false): Service {
        val first = Service(home(), entry, gmail)
        if (withFile) attached = listOf(first.attach("Πλάνο.bin", content))
        first.compose()
        if (copied) first.copyDrafts()
        var left: Path? = null
        at[moment] = {
            left = first.stoppedNow()
            // Nothing the stopped one would do after reaches a server.
            answers = false
            if (moment != Moment.HANDED_OVER) error("stopped")
        }
        // The stopped one's file in Sent isn't made: its connection there has gone with it.
        if (moment == Moment.TAKEN) green.managers.userManager.getUser(email).setPassword("gone")
        first.send()
        green.managers.userManager.getUser(email).setPassword("made-up-app-password")
        answers = true
        return Service(assertNotNull(left, "the send came to $moment"), entry, gmail)
    }

    private fun Pair<Int, Map<String, Any?>>.error() = second["error"] as String
    private fun inDrafts() = mailboxes.getFolder(user, "Drafts").messages.filter { !it.isSet(Flags.Flag.DELETED) }.map { it.mimeMessage.inputStream.readAllBytes().decodeToString() }
    private fun encoded(html: String) = Base64.getEncoder().encodeToString(html.toByteArray())
    private fun inSent() = sentFolder.messages.map { it.mimeMessage }

    /** Told that it can't be known, every time, until the person asks for it all the same: then it goes, once. */
    private fun Service.asksFirst(before: Int = 1) {
        repeat(2) {
            val (status, body) = sendAgain()
            assertEquals(502, status)
            assertEquals(true, body["uncertain"])
            assertEquals(true, body["looked"])
            assertEquals(
                "The connection was lost, or Mail stopped, as it was being sent. " +
                    "Mail didn't find it in Sent, which doesn't prove it didn't go: look there first. Send again in the Outbox sends it now, a second time if it did.",
                body["error"],
            )
        }
        assertEquals(before, taken.size)
        assertEquals(1, drafts.size)
        val (status, body) = sendAgain("anyway" to true)
        assertEquals(200, status, body.toString())
        assertEquals(null, body["already"])
        assertEquals(before + 1, taken.size)
        assertEquals(200, sendAgain("anyway" to true).first)
        assertEquals(before + 1, taken.size)
        assertTrue(drafts.isEmpty())
    }

    @Test
    fun `iCloud - stopped before it was handed over, it is sent, and nothing is asked`() {
        val next = stoppedAt(Moment.SIGNING_IN, imap(Presets.ICLOUD, smtp(files = false)))
        assertTrue(taken.isEmpty())
        assertEquals(1, next.drafts.size)
        // Not even Sent need be looked in: it is known not to have gone.
        assertEquals(200, next.sendAgain().first)
        assertEquals(1, taken.size)
        assertEquals(1, inSent().size)
    }

    @Test
    fun `iCloud - stopped as it was handed over, it isn't sent again until the person says so`() =
        stoppedAt(Moment.HANDED_OVER, imap(Presets.ICLOUD, smtp(files = false))).asksFirst()

    @Test
    fun `iCloud - its answer lost, then Mail started again, it isn't sent again until the person says so`() {
        val entry = imap(Presets.ICLOUD, smtp(files = false))
        val first = Service(home(), entry, null)
        first.compose()
        answers = false
        assertContains(first.send().error(), "Look in Sent; Send again won't send it twice.")
        answers = true
        Service(first.stoppedNow(), entry, null).asksFirst()
    }

    @Test
    fun `iCloud - stopped once it was taken, it is filed in Sent from its draft, and never sent again`() {
        val next = stoppedAt(Moment.TAKEN, imap(Presets.ICLOUD, smtp(files = false)))
        assertEquals(1, taken.size)
        assertTrue(inSent().isEmpty())
        // It went: its draft isn't opened again, nor kept again by a copy the window had.
        assertTrue(next.drafts.isEmpty())
        assertEquals(409, next.compose().first)
        val (status, body) = next.sendAgain()
        assertEquals(200, status)
        assertEquals(true, body["already"])
        assertTrue(next.drafts.isEmpty())
        // The sync finds it unfiled, and files it: as it went, once.
        repeat(2) { next.round() }
        val copy = inSent().single()
        assertEquals(Outgoing.messageIdFor(sendId, email), copy.messageID)
        assertEquals("Lunch", copy.subject)
        assertEquals(1, taken.size)
        assertEquals(null, next.store.draft(draftId))
        assertEquals(true, next.sendAgain().second["already"])
        assertEquals(1, taken.size)
    }

    @Test
    fun `iCloud - a connection lost as it was filed in Sent leaves it filed at the next round, its window told it went`() {
        val mail = Service(home(), imap(Presets.ICLOUD, smtp(files = false)), null)
        mail.compose()
        // Taken over SMTP, then the IMAP server turns Mail away.
        at[Moment.TAKEN] = { green.managers.userManager.getUser(email).setPassword("gone") }
        assertEquals(200, mail.send().first)
        green.managers.userManager.getUser(email).setPassword("made-up-app-password")
        assertTrue(inSent().isEmpty())
        // As the window does once told: it changes nothing.
        assertEquals(200, mail.call("DELETE", "/api/drafts/$draftId?rev=1").first)
        assertTrue(mail.drafts.isEmpty())
        // Signed in again, as a refused password has it, and its next round.
        mail.accounts.startAll()
        mail.round()
        assertEquals(1, inSent().size)
        assertEquals(1, taken.size)
        assertEquals(null, mail.store.draft(draftId))
    }

    @Test
    fun `Zoho - stopped as it was handed over, it is found in Sent, and said to have gone`() {
        val next = stoppedAt(Moment.HANDED_OVER, imap(Presets.ZOHO, smtp(files = true)))
        val (status, body) = next.sendAgain()
        assertEquals(200, status)
        assertEquals(true, body["already"])
        assertEquals(1, taken.size)
        assertEquals(1, inSent().size)
        assertTrue(next.drafts.isEmpty())
    }

    @Test
    fun `Zoho - stopped once it was taken, no second copy is filed, and it is never sent again`() {
        val next = stoppedAt(Moment.TAKEN, imap(Presets.ZOHO, smtp(files = true)))
        assertTrue(next.drafts.isEmpty())
        next.round()
        assertEquals(1, inSent().size)
        assertEquals(true, next.sendAgain().second["already"])
        assertEquals(1, taken.size)
    }

    @Test
    fun `Gmail - stopped before it was handed over, it is sent, and nothing is asked`() {
        val next = stoppedAt(Moment.SIGNING_IN, AccountEntry("bob@example.org"), gmail())
        taken.clear()
        assertEquals(200, next.sendAgain().first)
        assertEquals(1, taken.size)
    }

    @Test
    fun `Gmail - stopped as it was handed over, it is found, or the person decides`() {
        val next = stoppedAt(Moment.HANDED_OVER, AccountEntry("bob@example.org"), gmail())
        // Gmail's list of Sent may lag.
        assertEquals(502, next.sendAgain().first)
        assertEquals(1, taken.size)
        gmailFinds = true
        assertEquals(mapOf<String, Any?>("id" to "gm1", "already" to true), next.sendAgain().second)
        assertEquals(1, taken.size)
        assertTrue(next.drafts.isEmpty())
    }

    @Test
    fun `Gmail - found by whatever it keeps of the headers Mail sent it with, sent from its draft or not, and asked about when it keeps none`() {
        for (copied in listOf(false, true)) for (keeps in MadeUpSent.Keeps.entries) {
            taken.clear()
            gmailFinds = true
            gmailSent = MadeUpSent().also { it.keeps = keeps }
            val next = stoppedAt(Moment.HANDED_OVER, AccountEntry("bob@example.org"), gmail(), copied)
            val (status, body) = next.sendAgain()
            if (keeps != MadeUpSent.Keeps.NEITHER) assertEquals(200 to true, status to body["already"], "$keeps $copied")
            else {
                assertEquals(listOf(502, true, true), listOf(status, body["uncertain"], body["looked"]))
                // Gmail took its copy out of Drafts as it sent it.
                assertEquals(copied, "Its copy has gone from Drafts, as happens when a message is sent, so it probably went" in body["error"] as String)
                assertEquals(200, next.sendAgain("anyway" to true).first)
            }
            assertEquals(if (keeps == MadeUpSent.Keeps.NEITHER) 2 else 1, taken.size)
            assertNull(gmailDraft)
        }
    }

    @Test
    fun `Gmail - with more sent since than can be looked through, it isn't sent again until the person says so, whether or not a try is kept`() {
        gmailFinds = true
        repeat(150) { gmailSent.hold("other$it") }
        val gmail = gmail()
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail)
        // A draft whose Send was pressed in a service that kept nothing of it.
        assertEquals(200, mail.compose(rev = 7).first)
        for (kept in listOf(false, true)) {
            if (kept) {
                answers = false
                assertEquals(502, mail.sendAgain("anyway" to true).first)
                answers = true
                repeat(150) { gmailSent.hold("later$it") }
            }
            repeat(2) {
                val (status, body) = mail.sendAgain()
                assertEquals(listOf(502, true, true), listOf(status, body["uncertain"], body["looked"]), body.toString())
                assertContains(body["error"] as String, "Mail couldn't look through all of Sent")
            }
            assertEquals(if (kept) 1 else 0, taken.size)
        }
        assertEquals(200, mail.sendAgain("anyway" to true).first)
        assertEquals(2, taken.size)
    }

    @Test
    fun `an earlier try that nothing is kept of, nor known not to have been made, is asked about though all of Sent was looked through`() {
        gmailFinds = true
        // iCloud Mail files nothing in Sent itself; Gmail lists what it has just taken a while later.
        for ((entry, gmail) in listOf(imap(Presets.ICLOUD, smtp(files = false)) to null, AccountEntry("bob@example.org") to gmail())) {
            taken.clear()
            val mail = Service(home(), entry, gmail)
            // Pressed before this store had the draft: in a Mail before this, or in the account before it was signed out of.
            assertEquals(200, mail.compose(rev = 7).first)
            repeat(2) {
                val (status, body) = mail.sendAgain()
                assertEquals(listOf(502, true, true), listOf(status, body["uncertain"], body["looked"]), body.toString())
                assertContains(body["error"] as String, "Mail keeps nothing of an earlier try, which may have gone. Mail didn't find it in Sent")
            }
            assertTrue(taken.isEmpty())
            assertEquals(200, mail.sendAgain("anyway" to true).first)
            assertEquals(1, taken.size)
        }
    }

    @Test
    fun `Gmail - a first Send that never reached the service goes with nothing asked, however much was sent before it was pressed`() {
        gmailFinds = true
        repeat(150) { gmailSent.hold("other$it", at = System.currentTimeMillis() - 86_400_000) }
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        mail.compose()
        assertEquals(200, mail.sendAgain().first)
        assertEquals(1, taken.size)
    }

    @Test
    fun `Gmail - its answer lost, then Mail started again, it isn't sent again until the person says so`() {
        val gmail = gmail()
        val entry = AccountEntry("bob@example.org")
        val first = Service(home(), entry, gmail)
        first.compose()
        answers = false
        assertEquals(502, first.send().first)
        answers = true
        Service(first.stoppedNow(), entry, gmail).asksFirst()
    }

    @Test
    fun `the drafts say which one is on this computer only, its files too large for the account's Drafts (#157)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        fun kept(size: Long) = java.util.UUID.randomUUID().toString().also { mail.store.saveOutgoing(org.liberationdata.mail.store.OutgoingFileNode(id = it, name = "film.mp4", type = "video/mp4", size = size, sha256 = "", at = 0)) }
        assertEquals(200, mail.compose(attachments = listOf(kept(26L * 1024 * 1024))).first)
        assertEquals("Kept on this computer only: too large for Gmail’s Drafts", mail.drafts.single()["keptHere"])
        assertEquals(200, mail.compose(rev = 2, attachments = listOf(kept(1000))).first)
        assertEquals(null, mail.drafts.single()["keptHere"])
    }

    @Test
    fun `the drafts say which one may have been sent from another device, and Send's question is answered with that message (#179)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        assertEquals(200, mail.compose().first)
        fun asked() = mail.call("GET", "/api/drafts/$draftId/sent")
        val not = 200 to mapOf("sent" to false, "message" to null)
        assertEquals(false, mail.drafts.single()["maybeSent"])
        assertEquals(not, asked())
        val account = Ids.account("bob@example.org")
        mail.store.saveFetched(account, listOf(Mapping.parse(account, GmailMessage("m7", "t7", listOf("SENT"), "s", 3000L, 100, "text/plain", mapOf("from" to "bob@example.org", "to" to "tess@example.com", "subject" to "Lunch", "message-id" to "<m7@example.org>")))))
        mail.store.noteSentAs(draftId, Ids.message(account, "m7"))
        assertEquals(true, mail.drafts.single()["maybeSent"])
        assertEquals(200 to mapOf("sent" to true, "message" to mapOf("id" to Ids.message(account, "m7"), "thread" to Ids.thread(account, "t7"))), asked())
        // Its message no longer here: still asked about, with nothing to show.
        mail.store.noteSentAs(draftId, Ids.message(account, "gone"))
        assertEquals(200 to mapOf("sent" to true, "message" to null), asked())
        assertEquals(not, mail.call("GET", "/api/drafts/d0000000-0000-4000-8000-000000000179/sent"))
        assertEquals(405, mail.call("POST", "/api/drafts/$draftId/sent", emptyMap<String, Any>()).first)
    }

    @Test
    fun `before signing out, the drafts its own Drafts hasn't as they are here are counted, and a copy nobody could ask after is no copy (#66)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        val id = Ids.account("bob@example.org")
        // Its uploader isn't running, as with its sign-in gone: nothing is copied or asked.
        fun left() = mail.call("POST", "/api/accounts/$id/drafts").let { (status, said) -> if (status == 200) said["notCopied"] else status }
        assertEquals(0, left())
        mail.compose()
        assertEquals(1, left())
        mail.copyDrafts()
        assertEquals(502, left())
        // Written on since its copy was made: not there as it is here, whatever the server would say.
        mail.compose(rev = 2, html = "<p>Saturday.</p>")
        assertEquals(1, left())
        assertEquals(404, mail.call("POST", "/api/accounts/gmail:nobody@example.org/drafts").first)
    }

    @Test
    fun `before signing out, only what its own Drafts doesn't say is counted, of its own drafts (#66)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        val id = Ids.account("bob@example.org")
        fun left() = mail.call("POST", "/api/accounts/$id/drafts").second["notCopied"]
        mail.accounts.run(id)!!.drafts!!.start()
        mail.compose()
        assertEquals(0, left())
        // Only its window closed since: the copy says all it does.
        mail.compose(rev = 2, open = false)
        assertEquals(0, left())
        // One of no account stays when this one goes.
        assertEquals(200, mail.compose(rev = 3, account = "").first)
        assertEquals(0, left())
        val large = java.util.UUID.randomUUID().toString()
        mail.store.saveOutgoing(org.liberationdata.mail.store.OutgoingFileNode(id = large, name = "film.mp4", type = "video/mp4", size = 26L * 1024 * 1024, sha256 = "", at = 0))
        mail.compose(rev = 4, attachments = listOf(large))
        assertEquals(1, left())
        // Nor one whose file is still being added: no copy is made without it (#450).
        mail.compose(rev = 5, attachments = emptyList())
        assertEquals(0, left())
        mail.compose(rev = 6, attachments = listOf("unfinished:plan.pdf"))
        assertEquals(1, left())
    }

    @Test
    fun `before signing out, its drafts are copied first, and one deleted from its own Drafts since is counted (#66)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        val id = Ids.account("bob@example.org")
        fun left() = mail.call("POST", "/api/accounts/$id/drafts").second["notCopied"]
        mail.accounts.run(id)!!.drafts!!.start()
        mail.compose()
        assertEquals(0, left())
        assertNotNull(gmailDraft)
        gmailDraft = null
        assertEquals(1, left())
        assertEquals(1, mail.drafts.size)
    }

    @Test
    fun `before signing out, one whose copy was changed or sent on another device is counted, as its words here may be nowhere else (#66)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        val id = Ids.account("bob@example.org")
        fun left() = mail.call("POST", "/api/accounts/$id/drafts").second.let { it["notCopied"] to it["maybeSent"] }
        mail.accounts.run(id)!!.drafts!!.start()
        mail.compose()
        assertEquals(0 to 0, left())
        val (_, copy) = gmailDraft!!
        gmailDraft = "from-the-phone" to copy
        assertEquals(1 to 0, left())
        gmailDraft = null
        gmailFinds = true
        gmailSent.hold("gm-phone", copy)
        assertEquals(1 to 1, left())
        assertEquals(1, mail.drafts.size)
    }

    @Test
    fun `before signing out, one gone from the account's Drafts is said to be perhaps sent once a message in Sent looks like it (#66, #179)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        val id = Ids.account("bob@example.org")
        fun left() = mail.call("POST", "/api/accounts/$id/drafts").second.let { it["notCopied"] to it["maybeSent"] }
        mail.accounts.run(id)!!.drafts!!.start()
        mail.compose()
        assertEquals(0 to 0, left())
        gmailDraft = null
        assertEquals(1 to 0, left())
        mail.store.noteSentAs(mail.drafts.single()["id"] as String, Ids.message(id, "m7"))
        assertEquals(1 to 1, left())
    }

    @Test
    fun `before signing out, a server too slow to say whether the copies are still there gives no count, which could be too low (#66)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail(), copyDraftsWithin = java.time.Duration.ofMillis(300))
        val id = Ids.account("bob@example.org")
        mail.compose()
        mail.copyDrafts()
        gmailDraft = null
        val answer = java.util.concurrent.CountDownLatch(1)
        gmailAsked = { answer.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        mail.accounts.run(id)!!.drafts!!.start()
        try {
            val (status, said) = mail.call("POST", "/api/accounts/$id/drafts")
            assertEquals(502, status, "$said")
            assertEquals(null, said["notCopied"])
        } finally {
            answer.countDown()
        }
    }

    @Test
    fun `Send of a draft whose From was changed asks the account it went from before, too (#434)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        val account = Ids.account("bob@example.org")
        val other = Ids.account("ann@example.org")
        mail.compose()
        mail.copyDrafts()
        mail.store.saveAccount(AccountNode(id = other, provider = "gmail", email = "ann@example.org"))
        mail.store.saveDraftIfNewer(mail.store.draft(draftId)!!.copy(rev = 2, account = other))
        assertEquals(null, mail.accounts.draftSentElsewhere(other, draftId))
        val at = System.currentTimeMillis()
        mail.store.saveFetched(account, listOf(Mapping.parse(account, GmailMessage("m7", "t7", listOf("SENT"), "s", at, 100, "text/plain", mapOf("from" to "bob@example.org", "to" to "tess@example.com", "subject" to "Lunch", "message-id" to "<m7@example.org>")))))
        mail.store.noteGone(draftId, account, at - 60_000, at)
        assertEquals(Ids.message(account, "m7"), mail.accounts.draftSentElsewhere(other, draftId)?.message)
    }

    @Test
    fun `Send of a draft whose From was changed looks at its copy in the account it went from before, not known to be gone yet (#434)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        val before = Ids.account("bob@example.org")
        val now = Ids.account("ann@example.org")
        mail.alsoSignIn(AccountEntry("ann@example.org"))
        mail.compose()
        mail.copyDrafts()
        val at = System.currentTimeMillis()
        // Its copy was made a while ago, and has been sent from another device since.
        mail.store.updateDraftCopy(mail.store.draftCopy(draftId, before)!!) { it.copy(madeAt = at - 5 * 60_000) }
        gmailDraft = null
        mail.store.saveFetched(before, listOf(Mapping.parse(before, GmailMessage("m7", "t7", listOf("SENT"), "s", at, 100, "text/plain", mapOf("from" to "bob@example.org", "to" to "tess@example.com", "subject" to "Lunch", "message-id" to "<m7@example.org>")))))
        mail.store.saveDraftIfNewer(mail.store.draft(draftId)!!.copy(rev = 2, account = now))
        assertEquals(null, mail.store.draft(draftId)!!.goneAt)
        assertEquals(Ids.message(before, "m7"), mail.accounts.draftSentElsewhere(now, draftId)?.message)
    }

    @Test
    fun `Send of a draft whose From was changed doesn't wait for an account slow to answer once another says it was sent (#434)`() {
        val gmail = gmail()
        for (slowIsBefore in listOf(true, false)) {
            val mail = Service(home(), AccountEntry("bob@example.org"), gmail)
            val before = Ids.account("bob@example.org")
            val now = Ids.account("ann@example.org")
            mail.alsoSignIn(AccountEntry("ann@example.org"))
            mail.compose()
            mail.copyDrafts()
            mail.store.saveDraftIfNewer(mail.store.draft(draftId)!!.copy(rev = 2, account = now))
            val (slow, quick) = if (slowIsBefore) before to now else now to before
            val at = System.currentTimeMillis()
            mail.store.saveFetched(quick, listOf(Mapping.parse(quick, GmailMessage("m7", "t7", listOf("SENT"), "s", at, 100, "text/plain", mapOf("from" to "bob@example.org", "to" to "tess@example.com", "subject" to "Lunch", "message-id" to "<m7@example.org>")))))
            mail.store.noteGone(draftId, quick, at - 60_000, at)
            // An upload there holds its drafts, for longer than is waited (5 s).
            val lock = org.liberationdata.mail.drafts.ServerDraftLocks.of(slow)
            lock.lock()
            try {
                val began = System.nanoTime()
                assertEquals(Ids.message(quick, "m7"), mail.accounts.draftSentElsewhere(now, draftId)?.message)
                assertTrue(System.nanoTime() - began < 4_000_000_000, "waited for $slow")
            } finally {
                lock.unlock()
            }
        }
    }

    @Test
    fun `before signing out, a server that can't say whether the copies are still there gives no count (#66)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail(), copyDraftsWithin = java.time.Duration.ofSeconds(5))
        val id = Ids.account("bob@example.org")
        mail.compose()
        mail.copyDrafts()
        gmailAsked = { throw java.io.IOException("down") }
        mail.accounts.run(id)!!.drafts!!.start()
        assertEquals(502, mail.call("POST", "/api/accounts/$id/drafts").first)
    }

    @Test
    fun `before signing out, the drafts Compose couldn't save, too large to keep, are counted once each (#445)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        val id = Ids.account("bob@example.org")
        fun left(vararg unsaved: String) = mail.call("POST", "/api/accounts/$id/drafts", mapOf("unsaved" to unsaved.toList())).second["notCopied"]
        val other = "d0000000-0000-4000-8000-000000000445"
        // Its uploader isn't running: nothing is copied or asked.
        assertEquals(0, left())
        // Never kept here.
        assertEquals(1, left(other))
        // Kept here, not copied, and a newer version written since that couldn't be kept: one draft.
        mail.compose()
        assertEquals(1, left())
        assertEquals(1, left(draftId))
        assertEquals(1, left(draftId, draftId))
        assertEquals(2, left(draftId, other))
        // What isn't a list of ids is none.
        assertEquals(1, mail.call("POST", "/api/accounts/$id/drafts", mapOf("unsaved" to listOf(1, "", null))).second["notCopied"])
    }

    @Test
    fun `Send of a draft whose From was changed hears from one account though another's look fails (#434)`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        val before = Ids.account("bob@example.org")
        val now = Ids.account("ann@example.org")
        mail.alsoSignIn(AccountEntry("ann@example.org"))
        mail.compose()
        mail.store.saveDraftIfNewer(mail.store.draft(draftId)!!.copy(rev = 2, account = now))
        val at = System.currentTimeMillis()
        for (a in listOf(before, now)) {
            mail.store.saveFetched(a, listOf(Mapping.parse(a, GmailMessage("m7", "t7", listOf("SENT"), "s", at, 100, "text/plain", mapOf("from" to "bob@example.org", "to" to "tess@example.com", "subject" to "Lunch", "message-id" to "<m7@example.org>")))))
            mail.store.noteGone(draftId, a, at - 60_000, at)
        }
        // What is in Sent there can't be read.
        mail.store.execForTest("MATCH (m:Message {account: \$a}) SET m.subject = 5", mapOf("a" to now))
        // The other answers after that has failed: an upload there holds its drafts a moment.
        val held = CountDownLatch(1)
        Thread { org.liberationdata.mail.drafts.ServerDraftLocks.of(before).withLock { held.countDown(); Thread.sleep(1_000) } }.start()
        held.await()
        assertEquals(Ids.message(before, "m7"), mail.accounts.draftSentElsewhere(now, draftId)?.message)
        assertTrue(logged.any { "couldn't be asked" in it }, "$logged")
    }

    @Test
    fun `with a file - stopped before it was handed over, it is sent with it`() {
        for ((entry, gmail) in listOf(imap(Presets.ICLOUD, smtp(files = false)) to null, AccountEntry("bob@example.org") to gmail())) {
            taken.clear()
            val next = stoppedAt(Moment.SIGNING_IN, entry, gmail, withFile = true)
            taken.clear()
            assertEquals(attached, next.drafts.single()["attachments"])
            assertEquals(200, next.sendAgain().first)
            assertEquals(listOf(theFile), takenFiles())
        }
        assertEquals(theFile, filesIn(inSent().single()))
    }

    @Test
    fun `with a file - stopped as it was handed over, it isn't sent again until the person says so, and then with it`() {
        stoppedAt(Moment.HANDED_OVER, imap(Presets.ICLOUD, smtp(files = false)), withFile = true).asksFirst()
        assertEquals(listOf(theFile, theFile), takenFiles())
        assertEquals(theFile, filesIn(inSent().single()))
    }

    @Test
    fun `with a file - stopped once it was taken, its copy in Sent has the file, which then goes`() {
        val next = stoppedAt(Moment.TAKEN, imap(Presets.ICLOUD, smtp(files = false)), withFile = true)
        assertTrue(next.drafts.isEmpty())
        // No draft of the person's names it now; the message still to be filed does.
        assertEquals(0, next.accounts.outgoing.sweep())
        assertEquals(true, next.sendAgain().second["already"])
        repeat(2) { next.round() }
        assertEquals(theFile, filesIn(inSent().single()))
        assertEquals(listOf(theFile), takenFiles())
        assertTrue(next.store.sweepOutgoing(Long.MAX_VALUE, 0).isNotEmpty())
        assertTrue(next.store.sweepOutgoing(Long.MAX_VALUE, Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun `changed only by its file since the try that went, it is said to have been, and kept as a draft with the file it has now`() {
        for ((entry, gmail) in listOf(imap(Presets.ZOHO, smtp(files = true)) to null, AccountEntry("bob@example.org") to gmail())) {
            taken.clear()
            gmailFinds = true
            val mail = Service(home(), entry, gmail)
            attached = listOf(mail.attach("Πλάνο.bin", content))
            mail.compose()
            answers = false
            mail.send()
            answers = true
            for (now in listOf(emptyList(), listOf(mail.attach("other.txt", "made-up".toByteArray())))) {
                attached = now
                assertEquals(200, mail.compose(rev = 2 + now.size).first)
                val (status, body) = mail.sendAgain()
                assertEquals(200, status, body.toString())
                @Suppress("UNCHECKED_CAST")
                assertEquals(now, (body["draft"] as Map<String, Any?>)["attachments"])
            }
            assertEquals(listOf(theFile), takenFiles())
        }
    }

    @Test
    fun `a file gone from the disk is said by name, and nothing is sent without it`() {
        val mail = Service(home(), imap(Presets.ICLOUD, smtp(files = false)), null)
        attached = listOf(mail.attach("Plan.txt", "made-up".toByteArray()))
        mail.compose()
        Files.delete(mail.home.resolve("outgoing").resolve(attached.single()))
        val (status, body) = mail.send()
        assertEquals(400 to "“Plan.txt” isn't on this computer any more, or has changed since it was attached, so nothing was sent. Remove it and attach it again.", status to body["error"])
        assertEquals(null, body["uncertain"])
        assertTrue(taken.isEmpty())
        assertEquals(1, mail.drafts.size)
        assertTrue(logged.none { "Plan" in it }, logged.toString())
    }

    @Test
    fun `signing out takes its draft's file off this computer too`() {
        val mail = Service(home(), imap(Presets.ICLOUD, smtp(files = false)), null)
        attached = listOf(mail.attach("Plan.txt", "made-up".toByteArray()))
        mail.compose()
        assertTrue(Files.exists(mail.home.resolve("outgoing").resolve(attached.single())))
        assertTrue(mail.accounts.remove(mail.entry.id))
        assertEquals(0, mail.home.resolve("outgoing").listDirectoryEntries().size)
    }

    @Test
    fun `stopped once it was sent, before the window heard, it is said to have gone`() {
        for ((entry, gmail) in listOf(imap(Presets.ICLOUD, smtp(files = false)) to null, AccountEntry("bob@example.org") to gmail())) {
            taken.clear()
            val first = Service(home(), entry, gmail)
            first.compose()
            assertEquals(200, first.send().first)
            val next = Service(first.stoppedNow(), entry, gmail)
            assertTrue(next.drafts.isEmpty())
            val (status, body) = next.sendAgain()
            assertEquals(200 to true, status to body["already"])
            assertEquals(1, taken.size)
        }
    }

    @Test
    fun `one the server turned down surely didn't go, and is sent after a restart with nothing asked`() {
        val entry = imap(Presets.ICLOUD, smtp(files = false))
        val first = Service(home(), entry, null)
        first.compose()
        verdict = "554 no"
        assertContains(first.send().error(), "nothing was sent")
        verdict = "250 ok"
        assertEquals(200, Service(first.stoppedNow(), entry, null).sendAgain().first)
        assertEquals(1, taken.size)
    }

    @Test
    fun `sent all the same and turned down, the first try may still have gone, and that is said`() {
        val next = stoppedAt(Moment.HANDED_OVER, imap(Presets.ICLOUD, smtp(files = false)))
        assertEquals(true, next.sendAgain().second["looked"])
        verdict = "554 no"
        val (status, body) = next.sendAgain("anyway" to true)
        assertEquals(502, status)
        assertEquals(true, body["uncertain"])
        assertEquals(true, body["looked"])
        assertEquals(
            "The first try's answer was lost, and sending it again didn't work. iCloud Mail turned the message down (SMTP 554). Try again later, or send it from iCloud Mail itself. " +
                "Mail didn't find it in Sent, which doesn't prove it didn't go: look there first. Send again in the Outbox sends it now, a second time if it did.",
            body["error"],
        )
        verdict = "250 ok"
        assertEquals(true, next.sendAgain().second["looked"])
        assertEquals(200, next.sendAgain("anyway" to true).first)
        assertEquals(2, taken.size)
    }

    @Test
    fun `one that can't be looked for isn't sent, whatever was asked`() {
        val next = stoppedAt(Moment.HANDED_OVER, imap(Presets.ICLOUD, smtp(files = false)))
        green.imap.stopService()
        val (status, body) = next.sendAgain("anyway" to true)
        assertEquals(502, status)
        assertEquals(true, body["uncertain"])
        assertFalse("looked" in body)
        assertEquals(1, taken.size)
    }

    @Test
    fun `one that may have gone isn't sent again unasked once its account is signed out of and in to again`() {
        val mail = Service(home(), imap(Presets.ICLOUD, smtp(files = false)), null)
        mail.compose()
        answers = false
        assertEquals(502, mail.send().first)
        answers = true
        assertTrue(mail.accounts.remove(mail.entry.id))
        mail.signIn()
        // The window's Outbox still has it.
        assertEquals(true, mail.sendAgain().second["looked"])
        assertEquals(1, taken.size)
    }

    /** Told that an earlier try went, and what was changed since kept as a draft of its own, not sent. */
    @Suppress("UNCHECKED_CAST")
    private fun Service.keepsChanged(answer: Pair<Int, Map<String, Any?>>, html: String) {
        assertEquals(200 to true, answer.first to answer.second["already"])
        val kept = answer.second["draft"] as Map<String, Any?>
        assertEquals(listOf(html, "tess@example.com", "Lunch", null, false), listOf("html", "to", "subject", "sendId", "open").map { kept[it] })
        assertTrue(kept["id"] != draftId)
        assertEquals(listOf(kept), drafts)
        assertEquals(1, taken.size)
    }

    @Test
    fun `changed since the try that went, what was changed is kept as a draft of its own, once, after a restart too`() {
        val entry = imap(Presets.ZOHO, smtp(files = true))
        val changed = "<p>Saturday works.</p>"
        val next = stoppedAt(Moment.HANDED_OVER, entry)
        assertEquals(200, next.compose(rev = 2, html = changed).first)
        // Stopped again before it is sent: what was handed over is still known.
        val again = Service(next.stoppedNow(), entry, null)
        val answer = again.sendAgain("html" to changed)
        again.keepsChanged(answer, changed)
        // The window didn't hear, and asks again; nor does a stop then lose it.
        assertEquals(answer, again.sendAgain("html" to changed))
        assertEquals(again.drafts, Service(again.stoppedNow(), entry, null).drafts)
        // Sent as a message of its own.
        val id = again.drafts.single()["id"] as String
        assertEquals(200, again.call("POST", "/api/send", mapOf("to" to "tess@example.com", "subject" to "Lunch", "text" to "Saturday works.", "html" to changed, "sendId" to "5c1e7a52-6c6e-4c1f-8a7d-2e9f1c3b5a7d", "draft" to id, "account" to email)).first)
        assertEquals(2, taken.size)
        // Dealt with: an old window asking still doesn't make it again.
        assertEquals(setOf("id", "already"), again.sendAgain("html" to changed).second.keys)
        assertTrue(again.drafts.isEmpty())
    }

    @Test
    fun `changed after it went, before the window heard that it had, the words are kept, and the copy in Sent is what went`() {
        val changed = "<p>Saturday works.</p>"
        val next = stoppedAt(Moment.TAKEN, imap(Presets.ICLOUD, smtp(files = false)))
        // The same words saved again say nothing new; changed ones are a draft still, its window closed or not.
        assertEquals(409, next.compose(rev = 2, open = false).first)
        assertEquals(200, next.compose(rev = 3, html = changed, open = false).first)
        assertEquals(changed, next.drafts.single()["html"])
        next.round()
        assertContains(inSent().single().inputStream.readAllBytes().decodeToString(), Base64.getEncoder().encodeToString("<p>Friday works.</p>".toByteArray()))
        assertEquals(changed, next.drafts.single()["html"])
        next.keepsChanged(next.sendAgain("html" to changed), changed)
    }

    @Test
    fun `stopped once it was taken, its copy in Drafts goes at the next start, and what waits for its copy in Sent is never put in Drafts`() {
        val next = stoppedAt(Moment.TAKEN, imap(Presets.ICLOUD, smtp(files = false)), copied = true)
        assertEquals(1, inDrafts().size)
        assertEquals(1, next.store.sendsToFile().size)
        next.copyDrafts()
        assertTrue(inDrafts().isEmpty())
        next.round()
        next.copyDrafts()
        assertEquals(1, inSent().size)
        assertTrue(inDrafts().isEmpty())
        assertEquals(1, taken.size)
    }

    /** Sent from a draft copied to the account's Drafts, the disk full since the server took it: it went, and its draft couldn't be removed. */
    private fun sentWithDiskFull(withFile: Boolean = false): Service {
        val mail = Service(home(), imap(Presets.ICLOUD, smtp(files = false)), null)
        mail.compose(open = false)
        mail.copyDrafts()
        assertEquals(1, inDrafts().size)
        if (withFile) {
            attached = listOf(mail.attach("Πλάνο.bin", content))
            mail.compose(rev = 2, open = false)
        }
        at[Moment.HANDED_OVER] = { diskFull(mail.home, true) }
        assertEquals(200, mail.send().first)
        assertNotNull(mail.store.draft(draftId), "its draft couldn't be removed")
        return mail
    }

    @Test
    fun `its draft not removed as the disk was full, one that went is neither listed nor copied, and its draft goes once there is room`() {
        val mail = sentWithDiskFull()
        assertTrue(mail.drafts.isEmpty())
        assertEquals(404, mail.call("GET", "/api/drafts/$draftId").first)
        mail.copyDrafts()
        assertTrue(inDrafts().isEmpty(), "another device would show it ready to send")
        diskFull(mail.home, false)
        assertTrue(mail.drafts.isEmpty())
        assertNull(mail.store.draft(draftId))
        assertEquals(DraftTombstoneNode.SENT, mail.store.draftTombstone(draftId)?.reason)
        mail.copyDrafts()
        assertTrue(mail.store.draftCopiesIn(mail.entry.id).isEmpty())
        val next = Service(mail.stoppedNow(), mail.entry, null)
        assertTrue(next.drafts.isEmpty())
        assertEquals(409, next.compose(rev = 2).first)
        assertEquals(1, taken.size)
    }

    @Test
    fun `the disk found full only as the write that it went is committed, its draft isn't listed while its copy goes to Sent either (#145)`() {
        val home = home()
        MailStore(home.resolve("mail.db")).use { store ->
            store.saveAccount(AccountNode(id = "a", provider = "imap", email = email))
            val outcomes = OnceOutbox.Outcomes(store)
            val request = SendRequest(to = "tess@example.com", subject = "Lunch", text = "Friday works.", html = "<p>Friday works.</p>", sendId = sendId, draft = draftId)
            store.saveDraftIfNewer(request.asDraft(draftId, "a").copy(sendId = sendId))
            outcomes.leaving("a", request)
            diskFull(home, true, atCommit = true)
            outcomes.taken("a", request, filed = false)
            assertEquals(SendNode.LEFT, store.sends(sendId).single().state, "it couldn't be written")
            assertTrue(store.drafts().isEmpty())
            diskFull(home, false)
            assertTrue(store.drafts().isEmpty())
            assertNull(store.draft(draftId))
            assertEquals(SendNode.SENT, store.sends(sendId).single().state)
            assertEquals("Lunch", store.draft(store.sends(sendId).single().id)?.subject)
        }
    }

    @Test
    fun `room for that it went and not for the message its copy in Sent is made from, it isn't kept as done (#145)`() {
        val home = home()
        MailStore(home.resolve("mail.db")).use { store ->
            store.saveAccount(AccountNode(id = "a", provider = "imap", email = email))
            val outcomes = OnceOutbox.Outcomes(store)
            val request = SendRequest(to = "tess@example.com", subject = "Lunch", text = "Friday works.", html = "<p>Friday works.</p>", sendId = sendId, draft = draftId)
            store.saveDraftIfNewer(request.asDraft(draftId, "a").copy(sendId = sendId))
            outcomes.leaving("a", request)
            // Only what holds the message's words finds no room.
            fun ask(vararg sql: String) = DriverManager.getConnection("jdbc:sqlite:${home.resolve("mail.db")}").use { c -> c.createStatement().use { s -> sql.forEach(s::execute) } }
            ask(*listOf("INSERT", "UPDATE").map { "CREATE TRIGGER \"words $it\" BEFORE $it ON drivine_node WHEN instr(NEW.props, 'Friday works') > 0 BEGIN SELECT RAISE(ABORT, 'full'); END" }.toTypedArray())
            outcomes.taken("a", request, filed = false)
            assertTrue(store.drafts().isEmpty())
            assertEquals(SendNode.LEFT, store.sends(sendId).single().state, "as done, a stop of Mail now would leave its copy never made")
            ask("DROP TRIGGER \"words INSERT\"", "DROP TRIGGER \"words UPDATE\"")
            assertTrue(store.drafts().isEmpty())
            assertNull(store.draft(draftId))
            assertEquals(SendNode.SENT, store.sends(sendId).single().state)
            assertEquals("Lunch", store.draft(store.sends(sendId).single().id)?.subject)
        }
    }

    /** Sent, the disk full from when it was taken, and the server turning Mail away as its copy goes to Sent; then both are well again. */
    private fun sentWithDiskFullAndNoCopy(withFile: Boolean = false, withDraft: Boolean = true): Service {
        val mail = Service(home(), imap(Presets.ICLOUD, smtp(files = false)), null)
        if (withFile) attached = listOf(mail.attach("Πλάνο.bin", content))
        if (withDraft) mail.compose()
        at[Moment.HANDED_OVER] = { diskFull(mail.home, true) }
        at[Moment.TAKEN] = { green.managers.userManager.getUser(email).setPassword("gone") }
        assertEquals(200, (if (withDraft) mail.send() else mail.send("draft" to null)).first)
        assertTrue(inSent().isEmpty())
        green.managers.userManager.getUser(email).setPassword("made-up-app-password")
        diskFull(mail.home, false)
        return mail
    }

    @Test
    fun `iCloud - its copy in Sent not made as the disk was full, it is made once there is room, as it went and once (#145)`() {
        // Whichever comes first: the drafts looked at (which removes this one's), or the sync's round.
        for (looked in listOf(true, false)) for (withFile in listOf(false, true)) {
            taken.clear()
            sentFolder.deleteAllMessages()
            attached = emptyList()
            val mail = sentWithDiskFullAndNoCopy(withFile)
            if (looked) assertTrue(mail.drafts.isEmpty())
            // Signed in again, as a refused password has it.
            mail.accounts.startAll()
            repeat(2) { mail.round() }
            val copy = inSent().single()
            assertEquals(Outgoing.messageIdFor(sendId, email), copy.messageID)
            assertEquals("Lunch", copy.subject)
            if (withFile) assertEquals(theFile, filesIn(copy))
            assertTrue(mail.drafts.isEmpty())
            assertNull(mail.store.draft(draftId))
            if (withFile) assertEquals(emptyList(), mail.filesLeft(attached))
            assertEquals(1, taken.size)
        }
    }

    @Test
    fun `iCloud - a draft made elsewhere with a file, taken over and sent with the disk full, goes from there, and its copy in Sent is made once there is room (#145)`() {
        val mail = Service(home(), imap(Presets.ICLOUD, smtp(files = false)), null)
        val made = MimeMessage(Session.getInstance(Properties()), ("Message-ID: <made-1@example.org>\r\nFrom: $email\r\nTo: tess@example.com\r\nSubject: Lunch\r\nMIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n" +
            "--b\r\nContent-Type: text/plain\r\n\r\nFriday works.\r\n--b\r\nContent-Type: text/plain; name=plan.txt\r\nContent-Disposition: attachment; filename=plan.txt\r\n\r\nmade-up\r\n--b--\r\n").byteInputStream())
        mailboxes.getFolder(user, "Drafts").appendMessage(made, Flags(Flags.Flag.DRAFT), Date())
        mail.round()
        val m = mail.store.threads(mail.entry.id, Place.DRAFTS, 10, null).single().let { mail.store.messagesOf(listOf(it.id)).single() }
        // Read, as it is to be opened in Compose.
        mail.store.saveContent(listOf(MailStore.Content(m.id, m.threadId, BodyNode(m.id, m.threadId, mail.entry.id, 1000, m.subject, "ada", "Friday works.", true),
            listOf(AttachmentNode(id = "${m.id}:1", messageId = m.id, threadId = m.threadId, account = mail.entry.id, name = "plan.txt", mimeType = "text/plain", size = 7, inline = false, listed = true)))))
        attached = listOf(mail.attach("plan.txt", "made-up".toByteArray()))
        assertEquals(200, mail.call("PUT", "/api/drafts/$draftId", mapOf("id" to draftId, "rev" to 1, "account" to email, "kind" to "new", "route" to "new", "to" to "tess@example.com", "subject" to "Lunch",
            "html" to "<p>Friday works.</p>", "attachments" to attached, "sendId" to sendId, "open" to true, "server" to m.id, "serverFiles" to true)).first)
        mail.copyDrafts()
        assertEquals(DraftNode.TAKEN, mail.store.draft(draftId)?.adopted)
        // On connections of its own: the open ones would outlast the password.
        mail.accounts.startAll()
        at[Moment.HANDED_OVER] = { diskFull(mail.home, true) }
        at[Moment.TAKEN] = { green.managers.userManager.getUser(email).setPassword("gone") }
        assertEquals(200, mail.send().first)
        green.managers.userManager.getUser(email).setPassword("made-up-app-password")
        assertTrue(inSent().isEmpty())
        mail.accounts.startAll()
        mail.copyDrafts()
        assertTrue(inDrafts().isEmpty(), "another device would show it ready to send")
        assertTrue(mail.drafts.isEmpty())
        diskFull(mail.home, false)
        repeat(2) { mail.round(); mail.copyDrafts() }
        assertEquals(listOf("plan.txt" to "made-up".toByteArray().toList()), filesIn(inSent().single()))
        assertTrue(mail.drafts.isEmpty())
        assertTrue(inDrafts().isEmpty())
        assertTrue(mail.store.threads(mail.entry.id, Place.DRAFTS, 10, null).isEmpty())
        assertEquals(DraftTombstoneNode.SENT, mail.store.draftTombstone(draftId)?.reason)
        assertEquals(emptyList(), mail.filesLeft(attached))
        assertEquals(1, taken.size)
    }

    @Test
    fun `that it went couldn't be written as the disk was full, it is once there is room, though it has no draft (#145)`() {
        val mail = sentWithDiskFullAndNoCopy(withDraft = false)
        mail.accounts.startAll()
        mail.round()
        // Known by the next service too: nothing is looked for.
        sentFolder.deleteAllMessages()
        assertEquals(200 to true, Service(mail.stoppedNow(), mail.entry, null).sendAgain("draft" to null).let { it.first to it.second["already"] })
        assertEquals(1, taken.size)
    }

    @Test
    fun `signed out of before that it went could be written, nothing of the send is stored once there is room (#145)`() {
        val mail = sentWithDiskFullAndNoCopy()
        mail.accounts.remove(mail.entry.id)
        mail.signIn()
        mail.round()
        assertTrue(mail.store.sendsOf(mail.entry.id).isEmpty())
        assertTrue(inSent().isEmpty())
        assertEquals(1, taken.size)
    }

    @Test
    fun `signed out of before that it went could be written, its draft of no account goes too once there is room (#145)`() {
        val mail = Service(home(), imap(Presets.ICLOUD, smtp(files = false)), null)
        // Signing out leaves such a draft: listed again, it would be sent a second time.
        assertEquals(200, mail.compose(account = "").first)
        assertNull(mail.store.draft(draftId)?.account)
        at[Moment.HANDED_OVER] = { diskFull(mail.home, true) }
        assertEquals(200, mail.send().first)
        diskFull(mail.home, false)
        mail.accounts.remove(mail.entry.id)
        assertTrue(mail.drafts.isEmpty())
        assertEquals(DraftTombstoneNode.SENT, mail.store.draftTombstone(draftId)?.reason)
        assertTrue(mail.store.sendsOf(mail.entry.id).isEmpty())
        assertEquals(1, taken.size)
    }

    @Test
    fun `iCloud - its copy in Sent not made as the disk was full, and Mail stopped once there was room but before a round, the next one makes it (#145)`() {
        val mail = sentWithDiskFullAndNoCopy(withFile = true)
        assertTrue(mail.drafts.isEmpty())
        // Its files are kept for the copy, however long the account can't be asked.
        assertEquals(attached, mail.filesLeft(attached))
        val next = Service(mail.stoppedNow(), mail.entry, null)
        repeat(2) { next.round() }
        assertEquals(theFile, filesIn(inSent().single()))
        assertTrue(next.drafts.isEmpty())
        assertEquals(1, taken.size)
    }

    @Test
    fun `Gmail - that it went couldn't be written as the disk was full, it is once there is room, though it has no draft (#145)`() {
        val gmail = gmail()
        val mail = Service(home(), AccountEntry(email), gmail)
        at[Moment.HANDED_OVER] = { diskFull(mail.home, true) }
        assertEquals(200, mail.send("draft" to null).first)
        diskFull(mail.home, false)
        assertTrue(mail.drafts.isEmpty())
        assertEquals(200 to true, Service(mail.stoppedNow(), mail.entry, gmail).sendAgain("draft" to null).let { it.first to it.second["already"] })
        assertEquals(1, taken.size)
    }

    @Test
    fun `that it went couldn't be written as the disk was full, the next message sent has it written (#145)`() {
        val mail = sentWithDiskFullAndNoCopy(withDraft = false)
        assertEquals(SendNode.LEFT, mail.store.sends(sendId).single().state)
        mail.accounts.startAll()
        assertEquals(200, mail.send("draft" to null, "sendId" to "5d0c7c0e-91c4-4a53-8f0b-6a1f4c2e7b90").first)
        assertEquals(SendNode.SENT, mail.store.sends(sendId).single().state)
        assertEquals(2, taken.size)
    }

    @Test
    fun `its copy made just as what couldn't be written of it is, it isn't taken for unmade again (#145)`() {
        val home = home()
        MailStore(home.resolve("mail.db")).use { store ->
            store.saveAccount(AccountNode(id = "a", provider = "imap", email = email))
            val outcomes = OnceOutbox.Outcomes(store)
            val request = SendRequest(to = "tess@example.com", subject = "Lunch", text = "Friday works.", html = "<p>Friday works.</p>", sendId = sendId)
            diskFull(home, true)
            outcomes.taken("a", request, filed = false)
            diskFull(home, false)
            val writing = Thread { outcomes.toFile("a") }
            store.alone {
                writing.start()
                val until = System.nanoTime() + 10_000_000_000
                while (writing.state != Thread.State.WAITING && System.nanoTime() < until) Thread.sleep(5)
                assertEquals(Thread.State.WAITING, writing.state, "it waits to write that it went")
                outcomes.taken("a", request, "in-sent")
            }
            writing.join()
            assertEquals(SendNode.FILED to "in-sent", store.sends(sendId).single().let { it.state to it.providerId })
        }
    }

    @Test
    fun `signing out failed as the disk was full, a copy in Sent not made before is still made once there is room (#145)`() {
        val mail = sentWithDiskFullAndNoCopy()
        diskFull(mail.home, true)
        assertTrue(runCatching { mail.accounts.remove(mail.entry.id) }.isFailure)
        diskFull(mail.home, false)
        mail.signIn()
        assertTrue(mail.drafts.isEmpty())
        mail.round()
        assertEquals("Lunch", inSent().single().subject)
        assertEquals(1, taken.size)
    }

    @Test
    fun `found in Sent with nothing kept of what it said, and the disk full, the words in its draft stay once there is room (#145)`() {
        val mail = Service(home(), imap(Presets.ICLOUD, smtp(files = false)), null)
        val changed = "<p>Saturday works.</p>"
        mail.compose(html = changed)
        // Sent by a Mail that kept nothing of it.
        val went = "Message-ID: ${Outgoing.messageIdFor(sendId, email)}\r\nFrom: $email\r\nTo: tess@example.com\r\nSubject: Lunch\r\n\r\nFriday works.\r\n"
        sentFolder.appendMessage(MimeMessage(Session.getInstance(Properties()), went.byteInputStream()), Flags(Flags.Flag.SEEN), Date())
        diskFull(mail.home, true)
        assertEquals(500, mail.sendAgain("html" to changed).first)
        diskFull(mail.home, false)
        assertEquals(changed, mail.drafts.single()["html"])
        val kept = mail.sendAgain("html" to changed).second["draft"] as Map<*, *>
        assertEquals(changed, kept["html"])
        assertEquals(listOf(kept), mail.drafts)
        assertTrue(taken.isEmpty())
    }

    @Test
    fun `iCloud - its copy in Sent not made as the disk was full, and its draft changed since, the copy is what went, and the words stay (#145)`() {
        val changed = "<p>Saturday works.</p>"
        val mail = sentWithDiskFullAndNoCopy()
        assertEquals(200, mail.compose(rev = 2, html = changed, open = false).first)
        repeat(2) { assertEquals(changed, mail.drafts.single()["html"]) }
        mail.accounts.startAll()
        repeat(2) { mail.round() }
        val copy = inSent().single().inputStream.readAllBytes().decodeToString()
        assertContains(copy, encoded("<p>Friday works.</p>"))
        assertEquals(changed, mail.drafts.single()["html"])
        assertEquals(1, taken.size)
    }

    @Test
    fun `a reply waiting for its copy in Sent, asked for again with the disk full, still has it made, as the reply it was (#145)`() {
        val entry = imap(Presets.ICLOUD, smtp(files = false))
        val mail = Service(home(), entry, null)
        val headers = mapOf("from" to "tess@example.com", "subject" to "Lunch", "message-id" to "<q1@example.com>")
        mail.store.saveFetched(entry.id, listOf(Mapping.parse(entry.id, GmailMessage("inbox.1.99", "inbox.1.99", listOf("INBOX"), "s", 1000, 100, "text/plain", headers))))
        val answered = Ids.message(entry.id, "inbox.1.99")
        at[Moment.TAKEN] = { green.managers.userManager.getUser(email).setPassword("gone") }
        assertEquals(200, mail.send("inReplyTo" to answered).first)
        green.managers.userManager.getUser(email).setPassword("made-up-app-password")
        // Noted on the message kept, and after a restart nowhere else.
        mail.store.deleteMessages(listOf(answered))
        val next = Service(mail.stoppedNow(), entry, null)
        diskFull(next.home, true)
        assertEquals(200 to true, next.sendAgain("inReplyTo" to answered).let { it.first to it.second["already"] })
        diskFull(next.home, false)
        assertTrue(next.drafts.isEmpty())
        assertEquals(SendNode.SENT, next.store.sends(sendId).single().state, "its copy isn't made yet")
        next.round()
        assertEquals("<q1@example.com>", inSent().single().getHeader("In-Reply-To")?.single())
        assertEquals(1, taken.size)
    }

    @Test
    fun `without a draft, that it went is written once there is room, though what it said isn't known (#145)`() {
        val home = home()
        MailStore(home.resolve("mail.db")).use { store ->
            store.saveAccount(AccountNode(id = "a", provider = "imap", email = email))
            val outcomes = OnceOutbox.Outcomes(store)
            diskFull(home, true)
            outcomes.taken("a", SendRequest(to = "tess@example.com", subject = "Lunch", text = "Friday works.", html = "<p>Friday works.</p>", sendId = sendId), "in-sent", digest = null)
            assertTrue(store.sends(sendId).isEmpty())
            diskFull(home, false)
            outcomes.toFile("a")
            assertEquals(SendNode.FILED to "in-sent", store.sends(sendId).single().let { it.state to it.providerId })
        }
    }

    /** The files kept once the day has passed in which one nothing names still is. */
    private fun Service.filesLeft(of: List<String>): List<String> {
        store.sweepOutgoing(Long.MAX_VALUE, 0)
        store.sweepOutgoing(Long.MAX_VALUE, Long.MAX_VALUE)
        return store.outgoing(of).map { it.id }
    }

    @Test
    fun `with a file - its draft not removed as the disk was full, the file stays till it is, and then goes`() {
        val mail = sentWithDiskFull(withFile = true)
        assertTrue(mail.drafts.isEmpty())
        mail.copyDrafts()
        assertTrue(inDrafts().isEmpty())
        assertEquals(attached, mail.filesLeft(attached))
        diskFull(mail.home, false)
        assertTrue(mail.drafts.isEmpty())
        assertNull(mail.store.draft(draftId))
        // Its copy went to Sent, and that couldn't be stored either: a round finds it there, and then its file isn't needed.
        mail.accounts.startAll()
        mail.round()
        assertEquals(emptyList(), mail.filesLeft(attached))
        assertEquals(listOf(theFile), takenFiles())
        assertEquals(theFile, filesIn(inSent().single()))
        // It is known to have gone by the next service too: nothing is looked for.
        sentFolder.deleteAllMessages()
        assertEquals(200 to true, Service(mail.stoppedNow(), mail.entry, null).sendAgain().let { it.first to it.second["already"] })
        assertEquals(1, taken.size)
    }

    @Test
    fun `with a file - its draft not removed as the disk was full, only its file changed since, it is kept with the file it has now`() {
        val mail = sentWithDiskFull(withFile = true)
        diskFull(mail.home, false)
        val went = attached
        attached = listOf(mail.attach("other.txt", "made-up".toByteArray()))
        assertEquals(200, mail.compose(rev = 3, open = false).first)
        assertEquals(attached, mail.drafts.single()["attachments"])
        assertEquals(409, mail.compose(rev = 4, open = false, attachments = went).first)
        assertEquals(attached, mail.drafts.single()["attachments"])
        // Its copy went to Sent, and that couldn't be stored either: a round finds it there, and then its file isn't needed.
        mail.accounts.startAll()
        mail.round()
        assertEquals(attached, mail.filesLeft(went + attached))
        val kept = mail.sendAgain().second["draft"] as Map<*, *>
        assertEquals(attached, kept["attachments"])
        assertEquals(1, taken.size)
    }

    @Test
    fun `its draft not removed as the disk was full, the uploader's round removes it once there is room, with nobody asking for the drafts`() {
        val mail = sentWithDiskFull()
        diskFull(mail.home, false)
        mail.copyDrafts()
        assertNull(mail.store.draft(draftId))
        assertEquals(DraftTombstoneNode.SENT, mail.store.draftTombstone(draftId)?.reason)
        assertTrue(inDrafts().isEmpty())
    }

    @Test
    fun `its draft not removed as the disk was full, words changed since are kept, listed and copied`() {
        val changed = "<p>Saturday works.</p>"
        val mail = sentWithDiskFull()
        diskFull(mail.home, false)
        assertEquals(200, mail.compose(rev = 2, html = changed, open = false).first)
        mail.copyDrafts()
        assertEquals(changed, mail.drafts.single()["html"])
        assertContains(inDrafts().single(), encoded(changed))
        // What went, saved again, says nothing new.
        assertEquals(409, mail.compose(rev = 3, open = false).first)
        assertEquals(changed, mail.drafts.single()["html"])
        mail.keepsChanged(mail.sendAgain("html" to changed), changed)
    }

    @Test
    fun `stopped with the disk still full after it went, its draft is one that may have gone, and goes once it is found in Sent`() {
        val mail = sentWithDiskFull()
        val home = mail.stoppedNow()
        diskFull(home, false)
        val next = Service(home, mail.entry, null)
        assertEquals(sendId, next.drafts.single()["sendId"])
        val (status, body) = next.sendAgain()
        assertEquals(200, status)
        assertEquals(true, body["already"])
        assertTrue(next.drafts.isEmpty())
        assertEquals(1, taken.size)
    }

    @Test
    fun `iCloud - stopped with the disk still full after it went, its copy in Sent not made either, it isn't sent again until the person says so (#145)`() {
        val mail = sentWithDiskFullAndNoCopy()
        val home = mail.stoppedNow()
        val next = Service(home, mail.entry, null)
        assertEquals(SendNode.LEFT, next.store.sends(sendId).single().state, "nothing more could be written")
        next.asksFirst()
    }

    @Test
    fun `stopped with the disk still full after it went without a draft, it is found in Sent, and told as gone (#145)`() {
        val mail = Service(home(), imap(Presets.ZOHO, smtp(files = true)), null)
        at[Moment.HANDED_OVER] = { diskFull(mail.home, true) }
        assertEquals(200, mail.send("draft" to null).first)
        val home = mail.stoppedNow()
        diskFull(home, false)
        val next = Service(home, mail.entry, null)
        assertEquals(SendNode.LEFT, next.store.sends(sendId).single().state)
        val (status, body) = next.sendAgain("draft" to null)
        assertEquals(200, status)
        assertEquals(true, body["already"])
        assertEquals(1, taken.size)
        assertEquals(1, inSent().size)
    }

    @Test
    fun `signed out of before that it went could be written, its draft going from another account now, it is known there to have gone (#145)`() {
        val home = home()
        MailStore(home.resolve("mail.db")).use { store ->
            for (a in listOf("a", "b")) store.saveAccount(AccountNode(id = a, provider = "imap", email = "$a@example.com"))
            val outcomes = OnceOutbox.Outcomes(store)
            val request = SendRequest(to = "tess@example.com", subject = "Lunch", text = "Friday works.", html = "<p>Friday works.</p>", sendId = sendId, draft = draftId)
            store.saveDraftIfNewer(request.asDraft(draftId, "a").copy(sendId = sendId))
            outcomes.leaving("a", request)
            diskFull(home, true)
            outcomes.taken("a", request)
            diskFull(home, false)
            store.saveDraftIfNewer(request.asDraft(draftId, "b").copy(sendId = sendId, rev = 2, html = "<p>Saturday works.</p>"))
            outcomes.forget("a")
            assertEquals(SendNode.FILED to "a", store.sends(sendId).single { it.account == "b" }.let { it.state to it.wentFrom })
        }
    }

    @Test
    fun `an invitation's calendar is kept only while its copy in Sent is to be made, though the disk was full as it went, and not in another account's name (#569)`() {
        val home = home()
        MailStore(home.resolve("mail.db")).use { store ->
            for (a in listOf("a", "b")) store.saveAccount(AccountNode(id = a, provider = "imap", email = "$a@example.com"))
            val outcomes = OnceOutbox.Outcomes(store)
            val request = SendRequest(to = "tess@example.com", subject = "Invitation: Lunch", text = "Friday.", html = "<p>Friday.</p>", sendId = sendId, calendar = "BEGIN:VCALENDAR", calendarMethod = "REQUEST", calendarFile = true)
            fun kept(account: String) = store.sends(sendId).single { it.account == account }.let { Triple(it.state, it.calendar, it.calendarMethod) }
            // Turned down from B first, which signing out of A then keeps it in the name of.
            assertFalse(outcomes.mayHaveGone("b", request))
            outcomes.leaving("a", request)
            assertEquals(Triple(SendNode.LEFT, null, null), kept("a"))
            diskFull(home, true)
            outcomes.taken("a", request, filed = false)
            diskFull(home, false)
            store.writeUnwritten()
            assertEquals(Triple(SendNode.SENT, "BEGIN:VCALENDAR", "REQUEST"), kept("a"))
            outcomes.forget("a")
            assertEquals(Triple(SendNode.FILED, null, null), kept("b"))
            outcomes.taken("a", request, "sent.1.1")
            assertEquals(Triple(SendNode.FILED, null, null), kept("a"))
        }
    }

    @Test
    fun `an invitation refused from one account, then perhaps gone from another signed out of since, is asked about after a restart (#516)`() {
        val home = home()
        val request = SendRequest(to = "tess@example.com", subject = "Invitation: Lunch", text = "Friday.", html = "<p>Friday.</p>", sendId = sendId)
        var handed = 0
        fun once(outcomes: OnceOutbox.Outcomes, lost: Boolean, refused: Boolean = false) = OnceOutbox(object : Outbox {
            override fun send(account: String, request: SendRequest): String {
                outcomes.leaving(account, request)
                handed++
                if (lost) throw SendUncertainException("the connection was lost")
                if (refused) throw NotSentException("The server turned it down")
                return "sent"
            }
        }, find = { _, _, _ -> Look() }, outcomes = outcomes)
        MailStore(home.resolve("mail.db")).use { store ->
            for (a in listOf("a", "b")) store.saveAccount(AccountNode(id = a, provider = "imap", email = "$a@example.com"))
            val outcomes = OnceOutbox.Outcomes(store)
            assertFalse(outcomes.mayHaveGone("a", request))
            assertTrue(runCatching { once(outcomes, lost = true).send("b", request) }.isFailure)
            outcomes.forget("b")
            store.removeAccount("b")
        }
        // Mail starts again, and B is signed in to again.
        MailStore(home.resolve("mail.db")).use { store ->
            store.saveAccount(AccountNode(id = "b", provider = "imap", email = "b@example.com"))
            val outcomes = OnceOutbox.Outcomes(store)
            val again = request.copy(retry = true)
            assertTrue(outcomes.mayHaveGone("b", again))
            val from = { account: String -> (runCatching { once(outcomes, lost = false).send(account, again) }.exceptionOrNull() as SendUncertainException).also { assertTrue(it.looked) }.message!! }
            // It may have gone from B, and only from there, whichever account it is asked from.
            assertContains(from("b"), "Mail didn't find it in Sent")
            assertContains(from("a"), "It may have gone from ${Ids.emailOf("b")}: look in that account's Sent")
            assertEquals(1, handed)
            // Sent again all the same from A, and turned down there: still only B's may have gone.
            val left = store.sends(sendId).single { it.account == "a" }
            assertTrue(runCatching { once(outcomes, lost = false, refused = true).send("a", again.copy(anyway = true)) }.isFailure)
            assertContains(from("a"), "It may have gone from ${Ids.emailOf("b")}: look in that account's Sent")
            // And again from B, whose own earlier try that was: looked for as far back.
            assertTrue(runCatching { once(outcomes, lost = false, refused = true).send("b", again.copy(anyway = true)) }.isFailure)
            assertContains(from("b"), "Mail didn't find it in Sent")
            assertEquals(null to (left.since ?: left.at), store.sends(sendId).single { it.account == "b" }.let { it.wentFrom to it.since })
            assertEquals(3, handed)
        }
    }

    @Test
    fun `one being sent now may go yet, so it isn't told as not sent (#516)`() {
        val request = SendRequest(to = "tess@example.com", subject = "Lunch", text = "Friday.", html = "<p>Friday.</p>", sendId = sendId)
        MailStore(home().resolve("mail.db")).use { store ->
            store.saveAccount(AccountNode(id = "a", provider = "imap", email = "a@example.com"))
            val outcomes = OnceOutbox.Outcomes(store)
            val during = mutableListOf<Boolean>()
            val once = OnceOutbox(object : Outbox {
                override fun send(account: String, request: SendRequest): String {
                    // Not handed over yet; Mail's window, opened anew, has asked again.
                    during += outcomes.mayHaveGone(account, request.copy(retry = true))
                    throw NotSentException("The server turned it down")
                }
            }, find = { _, _, _ -> Look() }, outcomes = outcomes)
            assertTrue(runCatching { once.send("a", request) }.isFailure)
            assertEquals(listOf(true), during)
            // Turned down, it surely hasn't.
            assertFalse(outcomes.mayHaveGone("a", request.copy(retry = true)))
        }
    }

    @Test
    fun `Gmail - its answer lost, found with the disk full, its draft is neither listed nor copied, and goes once there is room`() {
        val mail = Service(home(), AccountEntry(email), gmail())
        mail.compose(open = false)
        answers = false
        assertEquals(502, mail.send().first)
        mail.copyDrafts()
        gmailFinds = true
        diskFull(mail.home, true)
        assertEquals(200, mail.sendAgain().first)
        assertTrue(mail.drafts.isEmpty())
        mail.copyDrafts()
        assertNull(gmailDraft)
        diskFull(mail.home, false)
        mail.copyDrafts()
        assertNull(mail.store.draft(draftId))
        assertEquals(DraftTombstoneNode.SENT, mail.store.draftTombstone(draftId)?.reason)
        assertEquals(1, taken.size)
    }

    @Test
    fun `a reply filed in Sent after a restart answers what the one sent did, though the message it answers has gone`() {
        val entry = imap(Presets.ICLOUD, smtp(files = false))
        for (goes in listOf("before it is sent", "once it is sent", "once Mail starts again")) {
            taken.clear()
            sentFolder.deleteAllMessages()
            val mail = Service(home(), entry, null)
            val headers = mapOf("from" to "tess@example.com", "subject" to "Lunch", "message-id" to "<q1@example.com>", "references" to "<q0@example.com>")
            mail.store.saveFetched(entry.id, listOf(Mapping.parse(entry.id, GmailMessage("inbox.1.99", "inbox.1.99", listOf("INBOX"), "s", 1000, 100, "text/plain", headers))))
            val answered = Ids.message(entry.id, "inbox.1.99")
            fun MailStore.forget() = deleteMessages(listOf(answered))
            fun unfolded(header: String) = header.replace(Regex("\\r?\\n "), " ")
            val reply = mapOf("inReplyTo" to answered, "to" to "tess@example.com", "subject" to "Re: Lunch", "html" to "<p>Friday works.</p>", "sendId" to sendId, "account" to email)
            mail.call("PUT", "/api/drafts/$draftId", reply + mapOf("id" to draftId, "rev" to 1, "kind" to "reply", "route" to "reply:t", "open" to true)).also { assertEquals(200, it.first) }
            if (goes == "before it is sent") mail.store.forget()
            at[Moment.TAKEN] = { green.managers.userManager.getUser(email).setPassword("gone") }
            mail.call("POST", "/api/send", reply + mapOf("text" to "Friday works.", "draft" to draftId)).also { assertEquals(200, it.first, it.second.toString()) }
            green.managers.userManager.getUser(email).setPassword("made-up-app-password")
            assertTrue(inSent().isEmpty())
            if (goes == "once it is sent") mail.store.forget()
            val next = Service(mail.stoppedNow(), entry, null)
            if (goes == "once Mail starts again") next.store.forget()
            next.round()
            val copy = inSent().single()
            for ((name, value) in mapOf("In-Reply-To" to "<q1@example.com>", "References" to "<q0@example.com> <q1@example.com>")) {
                assertContains(unfolded(taken.single()), "$name: $value", message = goes)
                assertEquals(value, copy.getHeader(name)?.single()?.let(::unfolded), goes)
            }
        }
    }

    @Test
    fun `a reply changed since the try that went is kept as that reply, though the message it answers has gone`() {
        val entry = imap(Presets.ZOHO, smtp(files = true))
        val mail = Service(home(), entry, null)
        val headers = mapOf("from" to "tess@example.com", "subject" to "Lunch", "message-id" to "<q1@example.com>")
        mail.store.saveFetched(entry.id, listOf(Mapping.parse(entry.id, GmailMessage("inbox.1.99", "inbox.1.99", listOf("INBOX"), "s", 1000, 100, "text/plain", headers))))
        val answered = Ids.message(entry.id, "inbox.1.99")
        fun ask(html: String, vararg more: Pair<String, Any>) =
            mail.call("POST", "/api/send", mapOf("inReplyTo" to answered, "to" to "tess@example.com", "subject" to "Re: Lunch", "text" to "Yes", "html" to html, "account" to email, *more))
        assertEquals(200, ask("<p>Friday works.</p>", "sendId" to sendId).first)
        mail.store.deleteMessages(listOf(answered))
        // Changed in a window whose draft the service never had.
        val kept = ask("<p>Saturday works.</p>", "sendId" to sendId, "retry" to true).second["draft"] as Map<*, *>
        assertEquals(listOf("reply", "reply:", answered), listOf("kind", "route", "inReplyTo").map { kept[it] })
        assertEquals(200, ask("<p>Saturday works.</p>", "sendId" to "5c1e7a52-6c6e-4c1f-8a7d-2e9f1c3b5a7d", "draft" to kept["id"]!!).first)
        assertEquals(2, taken.size)
        assertContains(taken.last(), "In-Reply-To: <q1@example.com>")
    }

    @Test
    fun `a draft sent on another device, deleted here before Mail knew, isn't kept again by Undo unless its words changed`() {
        val mail = Service(home(), imap(Presets.ZOHO, smtp(files = true)), null)
        mail.compose(open = false)
        mail.copyDrafts()
        // Sent there as it is: out of Drafts, and in Sent under the same Message-ID.
        val folder = mailboxes.getFolder(user, "Drafts")
        val copy = MimeMessage(folder.messages.single().mimeMessage)
        assertContains(copy.messageID, "<d-")
        folder.deleteAllMessages()
        sentFolder.appendMessage(copy, Flags(Flags.Flag.SEEN), Date())
        assertEquals(200, mail.call("DELETE", "/api/drafts/$draftId?rev=1").first)
        val undone = mail.compose(rev = 2, open = false)
        assertEquals(409 to "This message has been sent.", undone.first to undone.error())
        assertTrue(mail.drafts.isEmpty())
        mail.copyDrafts()
        assertTrue(inDrafts().isEmpty())
        // Once its copy has been seen to, too.
        assertEquals(409, mail.compose(rev = 3, open = false).first)
        assertEquals(200, mail.compose(rev = 4, html = "<p>Saturday works.</p>", open = false).first)
        mail.copyDrafts()
        assertContains(inDrafts().single(), encoded("<p>Saturday works.</p>"))
    }

    @Test
    fun `changed since the try that went, Drafts holds what was changed, once, and not what went`() {
        val changed = "<p>Saturday works.</p>"
        for (stop in listOf(false, true)) {
            taken.clear()
            sentFolder.deleteAllMessages()
            val next = stoppedAt(Moment.HANDED_OVER, imap(Presets.ZOHO, smtp(files = true)), copied = true)
            assertContains(inDrafts().single(), encoded("<p>Friday works.</p>"))
            assertEquals(200, next.compose(rev = 2, html = changed).first)
            // The new words are copied before the try that finds the old ones went, or only after.
            if (stop) next.copyDrafts()
            next.keepsChanged(next.sendAgain("html" to changed), changed)
            next.copyDrafts()
            assertContains(inDrafts().single(), encoded(changed))
            val kept = next.drafts.single()
            assertEquals(200, next.call("DELETE", "/api/drafts/${kept["id"]}?rev=${kept["rev"]}").first)
            next.copyDrafts()
            assertTrue(inDrafts().isEmpty())
        }
    }

    @Test
    fun `Cc cleared, or changed, since the try that went is as the person left it in what is kept`() {
        val next = stoppedAt(Moment.HANDED_OVER, imap(Presets.ZOHO, smtp(files = true)))
        fun write(rev: Int, cc: String) = next.call("PUT", "/api/drafts/$draftId", mapOf("id" to draftId, "rev" to rev, "account" to email, "kind" to "new", "route" to "new", "to" to "tess@example.com", "cc" to cc, "subject" to "Lunch", "html" to "<p>Saturday works.</p>", "sendId" to sendId, "open" to true))
        write(2, "sam@example.com")
        // Cleared in the window, and sent before that was kept.
        assertEquals("", (next.sendAgain("html" to "<p>Saturday works.</p>").second["draft"] as Map<*, *>)["cc"])
    }

    @Test
    fun `Gmail - one sent from its copy in Drafts is sent once too, stopped as it was handed over`() {
        for (finds in listOf(true, false)) {
            taken.clear()
            gmailFinds = finds
            val next = stoppedAt(Moment.HANDED_OVER, AccountEntry(email), gmail(), copied = true)
            // Gmail took it from its draft: nothing in Drafts now, and Mail doesn't know.
            assertEquals(1, taken.size)
            assertEquals(null, gmailDraft)
            if (!finds) {
                // It may not have gone: what is kept here is in Drafts again once it is changed, and gone when it is sent.
                next.compose(rev = 2)
                next.copyDrafts()
                assertNotNull(gmailDraft)
                next.asksFirst()
            } else {
                val (status, body) = next.sendAgain()
                assertEquals(200, status)
                assertEquals(true, body["already"])
                assertEquals(1, taken.size)
                assertTrue(next.drafts.isEmpty())
            }
            next.copyDrafts()
            assertEquals(null, gmailDraft)
        }
    }

    @Test
    fun `one that may have gone from an account since signed out of isn't sent from another after a restart until the person says so`() {
        val gmail = gmail()
        val bob = AccountEntry("bob@example.org")
        val cara = AccountEntry("cara@example.org")
        val mail = Service(home(), bob, gmail)
        mail.compose()
        answers = false
        assertEquals(502, mail.send().first)
        answers = true
        mail.store.saveAccount(AccountNode(id = cara.id, provider = "gmail", email = cara.email))
        mail.compose(rev = 2, account = cara.email)
        mail.accounts.remove(bob.id)
        assertEquals(1, mail.store.sends(sendId).size)
        val next = Service(mail.stoppedNow(), cara, gmail)
        assertEquals(true, next.sendAgain().second["looked"])
        assertEquals(1, taken.size)
    }

    @Test
    fun `signed out of while it is being sent, its answer lost, it isn't sent again unasked, nor said not to have gone`() {
        val mail = Service(home(), AccountEntry("bob@example.org"), gmail())
        mail.compose()
        answers = false
        at[Moment.SIGNING_IN] = { mail.accounts.remove(mail.entry.id) }
        assertEquals(true, mail.send().second["uncertain"])
        answers = true
        val (status, body) = mail.sendAgain()
        assertEquals(400, status)
        assertEquals(mapOf("error" to "Mail isn't signed in to bob@example.org.", "uncertain" to true), body)
        mail.signIn()
        assertEquals(true, mail.sendAgain().second["looked"])
        assertEquals(1, taken.size)
    }

    @Test
    fun `asked for with its account signed out, it is said not to have gone only when that is sure`() {
        val bob = AccountEntry("bob@example.org")
        val mail = Service(home(), bob, gmail())
        mail.accounts.remove(bob.id)
        val sure = 400 to mapOf<String, Any?>("error" to "Mail isn't signed in to bob@example.org.")
        assertEquals(sure, mail.send())
        assertEquals(sure, mail.sendAgain())
        // The service stopped meanwhile: what its earlier try came to is forgotten, with the account.
        mail.accounts.startAll()
        val next = Service(mail.stoppedNow(), bob, gmail())
        next.accounts.remove(bob.id)
        assertEquals(sure.first to sure.second + ("uncertain" to true), next.sendAgain())
    }

    @Test
    fun `signing out forgets how its sends went, and nothing of a message is logged`() {
        val mail = Service(home(), imap(Presets.ICLOUD, smtp(files = false)), null)
        mail.compose()
        assertEquals(200, mail.send().first)
        assertEquals(1, mail.store.sends(sendId).size)
        assertTrue(mail.accounts.remove(mail.entry.id))
        assertTrue(mail.store.sends(sendId).isEmpty())
        assertTrue(logged.none { "Lunch" in it || "Friday" in it || "tess@" in it || sendId in it }, logged.toString())
    }
}
