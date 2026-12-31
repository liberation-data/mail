package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.ai.Passages
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.Parts
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.QuietMoved
import org.liberationdata.mail.store.SummaryNode
import org.liberationdata.mail.store.conversationOf
import org.liberationdata.mail.summaries.OwnMessage
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.io.path.deleteRecursively
import kotlin.io.path.isRegularFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Signing out erases the account's data from disk, not only from Mail's view: made-up mail comes in from a made-up Gmail
 * with words found nowhere else in its subjects, bodies, files, names and addresses, and once the account is signed out of
 * none of them is in any file under the data folder, read byte by byte: the stores, their logs (-wal, -shm), and every
 * other file. Looked at as a quit leaves them (Mail's quitting doesn't close the stores: the process ends), then again
 * once they are closed. The search index keeps its words in lower case, each after the part it shares with the word before
 * it, so the end of each is looked for too.
 */
class SignOutErasesTest {
    private val json = jacksonObjectMapper()
    private val dir: Path = Files.createTempDirectory("sign-out-erases-test")
    private val data: Path = dir.resolve("data").also(Files::createDirectories)
    private val threads = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = threads }
    private val now = System.currentTimeMillis()

    /**
     * An account's words, each found nowhere else: no two begin with the same three letters, nor any word the test's mail
     * has besides, so the search index never keeps one as the end of another.
     */
    private class Words(
        val owner: String, val sender: String, val senderName: String, val written: String, val subject: String, val body: String,
        val fileName: String, val fileText: String, val bigFile: String, val summary: String, val notes: String, val draft: String, val passage: String,
    ) {
        val all get() = listOf(owner, sender, senderName, written, subject, body, fileName, fileText, bigFile, summary, notes, draft, passage)
        val email get() = "$owner@example.com"
    }

    private val ada = Words(
        owner = "qajvorlund", sender = "zibwettlan", senderName = "xuplomarck", written = "vekdrossin", subject = "jormquastel", body = "wyxtrombal",
        fileName = "fizquandrel", fileText = "ghulvetrask", bigFile = "kribblonzet", summary = "yalmistrok", notes = "plorvanduk", draft = "drumquivel", passage = "nebzorlath",
    )
    private val bea = Words(
        owner = "obstrevlin", sender = "huntzibrol", senderName = "ixmortlung", written = "unkvelostra", subject = "ezquarnith", body = "ryvoltashp",
        fileName = "taflunorki", fileText = "smivergolt", bigFile = "lepzondrik", summary = "corvathnil", notes = "mipstrolve", draft = "bevunkrast", passage = "aklewtrozy",
    )
    /** Someone both accounts have mail from. */
    private val shared = "Shared Person <shared@example.org>"

    private val accountsByEmail = mapOf(ada.email to ada, bea.email to bea)

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() {
        server.stop(0)
        threads.shutdownNow()
        dir.deleteRecursively()
    }

    /** Six messages for each account: four received, from its own correspondent and from the shared one, and two it sent. */
    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path.removePrefix("/gmail")
        val parts = path.split('/').filter { it.isNotEmpty() }
        val email = ex.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
        val w = accountsByEmail.getValue(email)
        val full = "format=full" in ex.requestURI.query.orEmpty()
        fun headersOf(id: String): List<Pair<String, String>> {
            val n = id.drop(1).toInt()
            val from = when {
                n >= 4 -> "Owner Self <${w.email}>"
                n % 2 == 0 -> "${w.senderName} Correspondent <${w.sender}@example.net>"
                else -> shared
            }
            val to = if (n >= 4) "Written To <${w.written}@example.net>" else w.email
            return listOf("From" to from, "To" to to, "Subject" to "About ${w.subject} today", "Message-ID" to "<$id.${w.owner}@example.com>")
        }
        fun whole(id: String) = mapOf("id" to id, "payload" to Parts.part("", "multipart/mixed", headers = headersOf(id).toMap(), parts = listOf(
            Parts.part("0", "text/html", data = "<p>Hello ${w.body} there</p>"),
            Parts.part("1", "text/plain", filename = "${w.fileName}.txt", data = "inside ${w.fileText} words"),
            Parts.part("2", "application/pdf", filename = "${w.bigFile}.pdf", attachmentId = "a2", size = 30),
        )))
        val body: Any = when {
            path == "/profile" -> mapOf("emailAddress" to email, "messagesTotal" to 6, "threadsTotal" to 2, "historyId" to "100")
            path == "/labels" -> mapOf("labels" to listOf(mapOf("id" to "INBOX", "name" to "INBOX", "type" to "system"), mapOf("id" to "SENT", "name" to "SENT", "type" to "system")))
            path == "/messages" -> mapOf("messages" to (0 until 6).map { mapOf("id" to "m$it", "threadId" to "t${it / 3}") })
            path == "/history" -> mapOf("historyId" to "100")
            parts.size == 4 -> mapOf("size" to 30, "data" to Parts.b64("%PDF ${w.bigFile} contents"))
            parts.size == 2 && parts[0] == "messages" && !full -> mapOf(
                "id" to parts[1], "threadId" to "t${parts[1].drop(1).toInt() / 3}",
                "labelIds" to listOf(if (parts[1].drop(1).toInt() >= 4) "SENT" else "INBOX"),
                "internalDate" to (now - parts[1].drop(1).toLong() * 1000).toString(),
                "payload" to mapOf("mimeType" to "multipart/mixed", "headers" to headersOf(parts[1]).map { (n, v) -> mapOf("name" to n, "value" to v) }),
            )
            parts.size == 2 && parts[0] == "threads" && full -> mapOf("messages" to (0 until 6).filter { "t${it / 3}" == parts[1] }.map { whole("m$it") })
            parts.size == 2 && parts[0] == "messages" -> whole(parts[1])
            else -> emptyMap<String, Any>()
        }
        val bytes = json.writeValueAsBytes(body)
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    /** Mail as the service makes it, over [data]: the store, the search index, the AI's passages, the files, the settings. */
    private inner class Mail : AutoCloseable {
        val store = MailStore(data.resolve("mail.db"))
        val index = SearchIndex(data.resolve("search.db"))
        val passages = Passages(data.resolve(Passages.FILE))
        val files = ContentFiles(data)
        val accounts = Accounts(
            store, MemorySecrets(), AccountList(data.resolve("accounts.json")), files, index,
            gmailFor = { GmailClient(OAuthToken(it), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail") },
            signIn = null, log = {}, preferences = Preferences(data.resolve("preferences.json")), quietMoved = QuietMoved(data.resolve(QuietMoved.FILE)),
            signedOut = { passages.forgetAccount(it) },
        )

        init {
            accounts.migrate(dir.resolve("none.json"))
        }

        /** Signs in to [w]'s account and waits for all its mail, bodies and files; then keeps a summary, a draft, a discarded draft and passages of it. */
        fun signIn(w: Words): String {
            val id = accounts.add(SignedIn(w.email, json.createObjectNode().put("token", w.email).put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("account", w.email))).id
            until("its mail comes: ${store.counts(id)}, ${store.contentCounts(id)}") {
                accounts.run(id)?.content?.wake()
                store.counts(id).fetched == 6L && store.contentCounts(id).let { it.bodies == 6L && it.files == 12L } && index.search(w.body, 100).size == 6
            }
            val thread = Ids.thread(id, "t0")
            val conversation = store.thread(thread)!!.conversationOf
            assertTrue(store.saveSummary(SummaryNode(conversation, conversation, id, thread, listOf(id), listOf("m0"), now, "They talk of ${w.summary}.", "Notes: ${w.notes}", "made-up", writtenAt = now)))
            store.saveDraftIfNewer(DraftNode(id = "kept-${w.owner}", rev = 1, account = id, kind = "new", route = "new", to = "${w.draft}@example.net", subject = "Re ${w.draft}", html = "<p>${w.draft}</p>", modifiedAt = 1))
            store.saveDraftIfNewer(DraftNode(id = "gone-${w.owner}", rev = 1, account = id, kind = "new", route = "new", html = "<p>${w.draft} again</p>", modifiedAt = 1))
            store.removeDraft("gone-${w.owner}", DraftTombstoneNode.DISCARDED, rev = 1)
            passages.keep(thread, listOf(OwnMessage("m0", "${w.senderName} Correspondent", now, "Words of ${w.passage} here")))
            return id
        }

        override fun close() {
            accounts.runs().forEach { it.stop() }
            passages.close()
            index.close()
            store.close()
        }
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 30_000_000_000
        while (!done()) {
            check(System.nanoTime() < end) { what }
            Thread.sleep(5)
        }
    }

    /** Each of [w]'s words found in a file under [data], whole or its end, with the file: as `word in file`. */
    private fun found(w: Words): List<String> {
        val files = Files.walk(data).use { s -> s.filter { it.isRegularFile() }.toList() }
        return files.flatMap { f ->
            val raw = Files.readAllBytes(f)
            // A body's HTML is kept gzipped: looked at unzipped too.
            val unzipped = if (raw.size > 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte()) runCatching { GZIPInputStream(raw.inputStream()).use { it.readAllBytes() } }.getOrNull() else null
            val all = listOfNotNull(raw, unzipped)
            // In UTF-8 and UTF-16 (a SQLite file may keep its text in either).
            fun has(word: String) = listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE).any { cs -> all.any { contains(it, word.toByteArray(cs)) } }
            w.all.filter { word -> has(word) || has(word.drop(3)) }.map { "$it in ${data.relativize(f)}" }
        }
    }

    private fun contains(hay: ByteArray, needle: ByteArray): Boolean {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    /** What is left of an account signed out of: how many people and discarded drafts the store knows, and its words found on the disk. */
    private data class Left(val people: Long, val tombstones: Long, val words: List<String>)

    private fun people(store: MailStore) = store.count("MATCH (p:Person) RETURN count(p)", emptyMap())
    private fun tombstones(store: MailStore) = store.count("MATCH (g:DraftTombstone) RETURN count(g)", emptyMap())

    @Test
    fun `signing out of the only account erases its data from disk, not only from Mail's view`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        Mail().use { mail ->
            val id = mail.signIn(ada)
            // The look finds them while they are there.
            assertEquals(ada.all.toSet(), found(ada).map { it.substringBefore(" in ") }.toSet(), "every word is somewhere before")
            // A draft of no account, opened from one of its drafts, then sent: its tombstone stays, so it can't be sent again.
            mail.store.saveDraftIfNewer(DraftNode(id = "loose", rev = 1, kind = "new", route = "new", html = "<p>Hello</p>", adopt = Ids.message(id, "m0"), modifiedAt = 1))
            mail.store.removeDraft("loose", DraftTombstoneNode.SENT)
            assertTrue(mail.accounts.remove(id))
            // Nobody's mail is left to name anyone, nor is a draft of it known but the one of no account, which forgets
            // the account's draft it was opened from; and none of its words is anywhere, as a quit leaves the files.
            assertEquals(Left(0, 1, emptyList()), Left(people(mail.store), tombstones(mail.store), found(ada)))
            assertEquals(DraftTombstoneNode.SENT to null, mail.store.draftTombstone("loose")!!.let { it.reason to it.adopt })
        }
        assertEquals(emptyList(), found(ada), "once the stores are closed")
    }

    @Test
    fun `signing out of one account erases its data from disk, and another's stays`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        Mail().use { mail ->
            val a = mail.signIn(ada)
            val b = mail.signIn(bea)
            val peopleOfBea = 4L
            assertTrue(mail.accounts.remove(a))
            // The shared person stays, named by the other's mail, as do its owner, its correspondent and the one it wrote
            // to; the other's discarded draft is still known; and none of the first's words is anywhere, as a quit leaves the files.
            assertEquals(Left(peopleOfBea, 1, emptyList()), Left(people(mail.store), tombstones(mail.store), found(ada)))
            assertTrue(mail.store.people(listOf("shared@example.org")).isNotEmpty())
            assertEquals(6, mail.index.search(bea.body, 100).size)
            assertEquals(1, mail.passages.search(bea.passage, 10).size)
            assertTrue(mail.store.summary(mail.store.thread(Ids.thread(b, "t0"))!!.conversationOf) != null)
            assertEquals(bea.all.toSet(), found(bea).map { it.substringBefore(" in ") }.toSet(), "the other's words are all still there")
        }
        assertEquals(emptyList(), found(ada), "once the stores are closed")
    }

    @Test
    fun `a store from before, which gives back no free pages in steps, is rewritten whole once, and gives them back in steps after`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        // As SQLite makes a file of itself, without auto_vacuum.
        DriverManager.getConnection("jdbc:sqlite:${data.resolve("mail.db")}").use { c -> c.createStatement().use { it.execute("PRAGMA journal_mode=WAL") } }
        fun autoVacuum() = DriverManager.getConnection("jdbc:sqlite:${data.resolve("mail.db")}").use { c -> c.createStatement().use { st -> st.executeQuery("PRAGMA auto_vacuum").use { it.next(); it.getInt(1) } } }
        Mail().use { mail ->
            assertEquals(0, autoVacuum())
            val a = mail.signIn(ada)
            mail.signIn(bea)
            assertTrue(mail.accounts.remove(a))
            assertEquals(emptyList(), found(ada))
            assertEquals(2, autoVacuum(), "incremental from then on")
            val again = mail.signIn(ada)
            assertTrue(mail.accounts.remove(again))
            assertEquals(emptyList(), found(ada))
            assertEquals(bea.all.toSet(), found(bea).map { it.substringBefore(" in ") }.toSet(), "the other's words are all still there")
        }
        assertEquals(emptyList(), found(ada), "once the stores are closed")
    }

    @Test
    fun `an erase kept from being over, by reads going on then Mail stopping, is over at the next start`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        // Mail stopped: never closed, as a process that ends doesn't close its stores.
        val stopped = Mail()
        try {
            val id = stopped.signIn(ada)
            // A read of each store going on through the sign-out keeps their logs from being cut.
            val reads = listOf("mail.db", "search.db", Passages.FILE).map { name ->
                DriverManager.getConnection("jdbc:sqlite:${data.resolve(name)}").apply {
                    autoCommit = false
                    createStatement().use { st -> st.executeQuery("SELECT count(*) FROM sqlite_master").use { it.next() } }
                }
            }
            try {
                assertTrue(stopped.accounts.remove(id))
            } finally {
                reads.forEach { it.close() }
            }
            Mail().use { next ->
                // As Mail starts again: the erase left is done, and the AI's passages finish theirs as they are opened.
                next.accounts.eraseLeft()
                next.passages.keepAccounts(next.accounts.ids())
                assertEquals(emptyList(), found(ada))
            }
        } finally {
            stopped.close()
        }
        assertEquals(emptyList(), found(ada), "once the stores are closed")
    }
}
