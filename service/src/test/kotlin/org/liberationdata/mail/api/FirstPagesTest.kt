package org.liberationdata.mail.api

import org.liberationdata.mail.accounts.AccountRun
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.ThreadChanges
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.sync.ContentFetcher
import org.liberationdata.mail.sync.GmailContent
import org.liberationdata.mail.sync.MailSync
import org.liberationdata.mail.sync.Progress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The start's work waits for the window's first pages (issue #37): [FirstPages], as the API and each account's run use it. */
class FirstPagesTest {
    private val dir = Files.createTempDirectory("first-pages")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")

    @AfterTest
    fun close() = store.close()

    /** A Gmail never asked: nothing here is fetched. */
    private fun gmail(): GmailClient {
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        return GmailClient(OAuthToken(token), base = "http://127.0.0.1:1/gmail")
    }

    @Test
    fun `opens once the burst of list pages is answered, not at the first one in it`() {
        val pages = FirstPages()
        pages.begin()
        pages.begin()
        pages.end()
        assertFalse(pages.isOpen, "one page of the burst is still being read")
        pages.end()
        assertTrue(pages.isOpen)
        assertTrue(pages.await())
    }

    @Test
    fun `with no window asking, the work goes on after the fallback, and a stop ends the wait at once`() {
        var now = 0L
        val lone = FirstPages(fallbackMillis = 1_000, clock = { now })
        val waiting = CompletableFuture.supplyAsync { lone.await() }
        Thread.sleep(300)
        assertFalse(waiting.isDone, "waits while no page has been asked for")
        now = 1_000
        assertFalse(waiting.get(5, TimeUnit.SECONDS), "the fallback, not the first pages, let it go")
        assertTrue(lone.isOpen)

        val stopped = FirstPages(fallbackMillis = 60_000)
        val started = System.nanoTime()
        assertFalse(stopped.await { true })
        assertTrue(System.nanoTime() - started < 1_000_000_000)
    }

    @Test
    fun `the API counts the window's list pages only, one served opens it and other requests do not`() {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m1", "t1", listOf("INBOX"), "hi", 1000, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "subject" to "Hi")))))
        val pages = FirstPages(fallbackMillis = 60_000)
        val port = ServerSocket(0).use { it.localPort }
        val server = ApiServer(store, null, port, firstPages = pages).also { it.start() }
        try {
            val http = HttpClient.newHttpClient()
            fun get(path: String) = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, get("/api/ready").statusCode())
            assertEquals(200, get("/api/sync/status?light=1").statusCode())
            assertEquals(200, get("/api/threads?ids=${Ids.thread(acct, "t1")}").statusCode())
            server.warm()
            assertFalse(pages.isOpen, "only a place's page counts, and the service's own warming of the Inbox is none")
            assertEquals(200, get("/api/threads?place=inbox&limit=100").statusCode())
            // The gate opens once the exchange is closed, which can be just after the client has read the page.
            val deadline = System.nanoTime() + 5_000_000_000
            while (!pages.isOpen && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(pages.isOpen)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `an account's sync and content fetch start only once the first pages are out`() {
        val rounds = AtomicInteger()
        val engine = object : MailSync {
            override val progress = Progress()
            override val account: String = acct
            override fun run() {
                rounds.incrementAndGet()
            }
        }
        val gmail = gmail()
        val content = ContentFetcher(GmailContent(gmail), store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {})
        val pages = FirstPages(fallbackMillis = 60_000)
        val run = AccountRun(
            acct, "me@example.com", engine, content, Outbox { _, _ -> "sent" }, ThreadChanges(store, gmail), LinkedBlockingQueue(), 60_000, {},
            startAfter = { pages.await(it) },
        )
        run.start(sync = true)
        Thread.sleep(500)
        assertEquals(0, rounds.get(), "no sync round before the window's first pages")
        assertEquals(null, content.progress.startedAt, "no content fetch either")
        pages.begin()
        pages.end()
        val until = System.currentTimeMillis() + 10_000
        while ((rounds.get() == 0 || content.progress.startedAt == null) && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(1, rounds.get())
        assertTrue(content.progress.startedAt != null)
        assertTrue(run.stop(5_000))
    }

    @Test
    fun `stopping an account while it waits ends its run at once`() {
        val engine = object : MailSync {
            override val progress = Progress()
            override val account: String = acct
            override fun run() = error("never runs")
        }
        val gmail = gmail()
        val content = ContentFetcher(GmailContent(gmail), store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {})
        val pages = FirstPages(fallbackMillis = 60_000)
        val run = AccountRun(
            acct, "me@example.com", engine, content, Outbox { _, _ -> "sent" }, ThreadChanges(store, gmail), LinkedBlockingQueue(), 60_000, {},
            startAfter = { pages.await(it) },
        )
        run.start(sync = true)
        assertTrue(run.stop(5_000), "its threads end while still waiting")
        assertFalse(pages.isOpen)
    }
}
