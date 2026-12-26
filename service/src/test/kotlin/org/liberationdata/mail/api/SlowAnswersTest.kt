package org.liberationdata.mail.api

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.ReadTimes
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The log of slow answers and reads (#658): every one here, as slow is from 0 ms; what each line names, and that none of the mail is in it. */
class SlowAnswersTest {
    private val dir: Path = Files.createTempDirectory("slow-answers")
    private val log = CopyOnWriteArrayList<String>()
    private val acct = Ids.account("me@example.com")
    private val store = store(slow = 0, "mail.db")
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, log = {})
    private val http = HttpClient.newHttpClient()

    private fun store(slow: Long, name: String, log: MutableList<String> = this.log): MailStore {
        val times = ReadTimes({ log += it }, slowNanos = slow)
        return MailStore(dir.resolve(name), readTimes = times).also { s ->
            s.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
            s.saveFetched(acct, (1..3).map { Mapping.parse(acct, GmailMessage("m$it", "t$it", listOf("INBOX"), "kiwi $it", 1000L * it, 100, "multipart/mixed", mapOf("from" to "Ada <ada@example.org>", "to" to "me@example.com", "subject" to "Kiwi $it"))) })
            s.saveContent((1..3).map {
                val (m, t) = Ids.message(acct, "m$it") to Ids.thread(acct, "t$it")
                MailStore.Content(m, t, null, listOf(AttachmentNode("$m:a:1", m, acct, t, 1000L * it, "1", null, "kiwi.jpg", "image/jpeg", 3, listed = true)))
            })
        }
    }

    init {
        server.start()
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        server.stop()
        store.close()
        dir.deleteRecursively()
    }

    /** What the log says of an answer to [path]: written once it is sent. */
    private fun said(path: String): String {
        log.clear()
        http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.discarding())
        val until = System.nanoTime() + 10_000_000_000
        while (System.nanoTime() < until) log.firstOrNull { it.startsWith("Slow answer") }?.let { return it } ?: Thread.sleep(5)
        error("nothing said of it")
    }

    @Test
    fun `a slow answer says what was asked, how many reads it took, and its slowest with their rows and indexes`() {
        val line = said("/api/media?kind=photo&limit=60")
        assertTrue(Regex("""Slow answer: media kind=photo, \d+ ms; \d+ reads of the store, \d+ ms; slowest: (\S.* \d+ ms \(\d+ rows?, by [\w, ]+\)(; )?){3}""").matches(line), line)
        val list = said("/api/threads?place=media")
        assertTrue(list.startsWith("Slow answer: threads place=media, "), list)
    }

    @Test
    fun `nothing of the mail is in a line, nor what was searched for`() {
        val id = java.net.URLEncoder.encode(Ids.thread(acct, "t1"), Charsets.UTF_8)
        assertTrue(said("/api/threads/$id").startsWith("Slow answer: threads …, "))
        assertTrue(said("/api/threads/$id/bodies").startsWith("Slow answer: threads … bodies, "))
        assertTrue(said("/api/threads?ids=$id").startsWith("Slow answer: threads by id, "))
        assertTrue(said("/api/media?q=kiwi&before=9000").startsWith("Slow answer: media with words a page further down, "))
        assertTrue(said("/api/media?kind=kiwi").startsWith("Slow answer: media, "))
        assertTrue(said("/api/kiwi7?place=kiwi").startsWith("Slow answer: something, "))
        for (path in listOf("/api/threads/$id", "/api/media?q=kiwi", "/api/search?q=kiwi&from=ada%40example.org", "/api/sender?address=ada%40example.org", "/api/threads?ids=$id")) {
            val line = said(path)
            assertTrue(listOf("kiwi", "example", "ada", "@", "gmail").none { it in line.lowercase() }, line)
        }
    }

    @Test
    fun `the files' two reads are named apart, each with the index it took`() {
        fun files(s: MailStore): String {
            log.clear()
            s.readTimes.answer({ "files" }) { s.filesBySpan(listOf(acct), null, null, 10).toList() }
            // The server's own start reads beside it.
            return log.single { it.startsWith("Slow answer") }
        }
        store.keepTimeSpans()
        val spans = files(store)
        assertTrue(Regex("""filesBySpan > filesInSpans > files > rows \d+ ms \(\d+ rows?, by AttachmentaccounttimeSpan\)""").containsMatchIn(spans), spans)
        // As a store whose spans aren't all kept yet opens.
        store.execForTest("MATCH (k:TimeSpansKept) DETACH DELETE k")
        val newest = MailStore(dir.resolve("mail.db"), readTimes = ReadTimes({ log += it }, slowNanos = 0)).use(::files)
        assertTrue(Regex("""newestFiles > files > rows \d+ ms \(3 rows, by Attachmentaccount\w*\)""").containsMatchIn(newest), newest)
    }

    @Test
    fun `a read of every row says so, and one that counts what an index found doesn't`() {
        fun by(read: () -> Unit): String {
            log.clear()
            store.readTimes.answer({ "it" }, read)
            return log.single { it.startsWith("Slow answer") }.substringAfter(", by ").substringBeforeLast(')')
        }
        // SQLite scans the count's own subquery (`SCAN p4`), not the messages.
        assertEquals("MessageaccountfromEmail", by { store.sentBefore(acct, "ada@example.org", 9000) })
        assertEquals("Threadid", by { store.thread(Ids.thread(acct, "t1")) })
        // Every thread, by way of an index: no lookup in it.
        assertEquals("every row of Threadid", by { store.rowsForTest("MATCH (t:Thread) RETURN {id: t.id}") })
        assertEquals("every row", by { store.rowsForTest("MATCH (n) RETURN {n: count(n)}") })
    }

    @Test
    fun `the background's slow read is said once a run, and nothing is said of what isn't slow`() {
        // Stores and logs of their own: the server's start reads its store's accounts too, on a thread of its own.
        val log = CopyOnWriteArrayList<String>()
        fun said() = log.filter { it.startsWith("Slow read in the background: accounts ") }
        store(slow = 0, "background.db", log).use { own -> repeat(3) { own.accounts() } }
        assertEquals(1, said().size, "$log")
        assertTrue(Regex("""Slow read in the background: accounts \d+ ms \(\d+ rows?, by every row of Accountid\)""").matches(said().single()), "$log")
        store(slow = 3_600_000_000_000, "other.db", log).use { other ->
            log.clear()
            other.accounts()
            other.readTimes.answer({ "it" }) { other.placeCount(acct, Place.INBOX) }
            assertEquals(emptyList(), log.toList())
        }
    }

    @Test
    fun `an answer that fails is timed too, and the next on its thread starts from nothing`() {
        log.clear()
        fun said() = log.filter { it.startsWith("Slow answer") }
        assertTrue(runCatching { store.readTimes.answer({ "it" }) { store.placeCount(acct, Place.INBOX); error("no") } }.isFailure)
        store.readTimes.answer({ "it again" }) { }
        assertTrue(said()[0].startsWith("Slow answer: it, ") && " 0 reads" !in said()[0], said()[0])
        assertTrue(Regex("""Slow answer: it again, \d+ ms; 0 reads of the store, 0 ms""").matches(said()[1]), said()[1])
    }
}
