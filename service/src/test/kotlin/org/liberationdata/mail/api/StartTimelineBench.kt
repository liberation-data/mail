package org.liberationdata.mail.api

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.Test

/**
 * Not part of the normal run: `MAIL_START_BENCH=<a store SaveFetchedBench kept> ./gradlew test --tests '*StartTimelineBench*'`.
 * Starts the service's pieces on a copy of that store as `serve` does (the store opened, the API up, then each
 * account's first sync round and content fetch at once, as their store work: no network; a round brings 600 new
 * messages and 400 bodies an account), while the window asks for every place's first page as it does at start,
 * [WINDOW_AFTER] ms after the API is up; then the same pages again once that work is done. Prints a timeline (ms since
 * the start): when the API answers, each page's answer, each startup pass's start and end (issue #37).
 * MAIL_START_BENCH_GATE=0 starts the work at once, as before [FirstPages]; else it waits for them, as `serve` does.
 * MAIL_START_BENCH_WARM=0 leaves out [ApiServer.warm], which `serve` runs as the API comes up.
 */
class StartTimelineBench {
    private val t0 = System.nanoTime()
    private fun now() = (System.nanoTime() - t0) / 1_000_000
    private fun say(s: String) = synchronized(this) { println("BENCH %6d ms  %s".format(now(), s)) }

    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `the window's first pages while the start's work runs`() {
        val from = System.getenv("MAIL_START_BENCH")?.let(Path::of)
        assumeTrue(from != null, "MAIL_START_BENCH not set")
        val dir = Files.createTempDirectory("start-bench")
        try {
            for (f in listOf("mail.db", "search.db", "accounts.json")) Files.copy(from!!.resolve(f), dir.resolve(f))
            run(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun run(dir: Path) {
        say("start")
        val store = MailStore(dir.resolve("mail.db"))
        say("store opened")
        val index = SearchIndex(dir.resolve("search.db"))
        val files = ContentFiles(dir)
        val accounts = Accounts(store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), files, index, gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {})
        val ids = accounts.ids()
        startupBeforeApi(store, ids)
        val port = ServerSocket(0).use { it.localPort }
        val gate = if (System.getenv("MAIL_START_BENCH_GATE") == "0") FirstPages.opened() else FirstPages()
        val server = ApiServer(store, null, port, files = files, search = index, accounts = accounts, firstPages = gate).also { it.start() }
        val warm = System.getenv("MAIL_START_BENCH_WARM") != "0"
        say("API up (${ids.size} accounts; work ${if (gate.isOpen) "at once" else "after the first pages"}; ${if (warm) "warmed" else "not warmed"})")
        if (warm) Thread.ofPlatform().daemon().start { pass("warm") { server.warm() } }
        // As accounts.startAll(): each account's sync and content fetch on threads of their own, at once, each first
        // waiting as AccountRun's do.
        val work = Executors.newCachedThreadPool()
        val passes = ids.flatMap { a ->
            listOf(
                work.submit { gate.await(); syncRound(store, a) },
                work.submit { gate.await(); contentRound(store, index, a) },
            )
        }
        val http = HttpClient.newHttpClient()
        Thread.sleep(WINDOW_AFTER)
        firstPages(http, port, "at start")
        passes.forEach { it.get() }
        say("startup work done")
        firstPages(http, port, "idle")
        work.shutdown()
        store.close()
        index.close()
    }

    /** What `serve` does before the API is up. */
    private fun startupBeforeApi(store: MailStore, ids: List<String>) {
        ids.forEach { a -> pass("resummarise $a") { store.resummarise(a) } }
    }

    /** How long after the API is up the window asks: the app opens it, and its page loads. */
    private val WINDOW_AFTER = System.getenv("MAIL_START_BENCH_WINDOW_AFTER")?.toLong() ?: 800L

    private val places = listOf("inbox", "quiet", "flagged", "sent", "drafts", "archive", "trash", "media")

    /** The window's first requests: every place's first page at once, as loadFromService asks. */
    private fun firstPages(http: HttpClient, port: Int, label: String) {
        val started = now()
        val pool = Executors.newFixedThreadPool(places.size + 2)
        val asked = places.map { p -> p to "/api/threads?place=$p&limit=100" } + listOf("accounts" to "/api/accounts", "status" to "/api/sync/status?light=1")
        val fs = asked.map { (name, path) ->
            pool.submit {
                val s = now()
                val r = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofString())
                say("  $label: $name ${r.statusCode()} in ${now() - s} ms")
            }
        }
        fs.forEach { it.get() }
        say("$label: every first page in ${now() - started} ms")
        pool.shutdown()
    }

    private fun <T> pass(name: String, block: () -> T): T {
        val s = now()
        say("pass $name starts")
        return block().also { say("pass $name ends after ${now() - s} ms") }
    }

    /** A first sync round's store work, no network: as SyncEngine (Gmail, incremental) or ImapSync does. */
    private fun syncRound(store: MailStore, a: String) {
        val acct = store.account(a) ?: return
        store.saveAccount(acct.copy(lastSyncAt = System.currentTimeMillis()))
        if (a.startsWith("imap:")) pass("imap held $a") { store.held(a).size }
        // The mail that came while Mail was closed, 200 at a time as a round writes it.
        repeat(3) { b ->
            pass("saveFetched 200 #$b $a") {
                store.saveFetched(a, (0 until 200).map { i ->
                    val pid = "new$b.$i"
                    val headers = mapOf("from" to "Someone <s$i@example.org>", "to" to Ids.emailOf(a), "subject" to "New $b.$i", "message-id" to "<$pid.$a@mail.example>")
                    Mapping.parse(a, GmailMessage(pid, if (a.startsWith("imap:")) pid else "nt$b.$i", listOf("INBOX", "UNREAD"), "new mail $i", System.currentTimeMillis() - i, 1000, "text/plain", headers))
                })
            }
        }
        if (!a.startsWith("imap:")) {
            pass("threadingUnreadCount $a") { store.threadingUnreadCount(a) }
            pass("threadingComparison $a") { store.threadingComparison(a) }
            pass("dmarcDomains $a") { store.dmarcDomains(a) }
        }
    }

    /** A content fetch's first look, no network: what is left to fetch, and the search index's check. */
    private fun contentRound(store: MailStore, index: SearchIndex, a: String) {
        repeat(2) { b ->
            val todo = pass("unbodied $a") { store.unbodied(a, 200) }
            pass("saveContent ${todo.size} #$b $a") {
                val contents = todo.map { m -> MailStore.Content(m.id, m.threadId, BodyNode(m.id, m.threadId, a, m.at, m.subject, m.fromEmail, "words ".repeat(200), plain = true, fetchedAt = m.at), emptyList()) }
                store.saveContent(contents)
                index.index(contents.mapNotNull { it.body })
            }
        }
        pass("filesToPreload $a") { store.filesToPreload(a, 0, 400) }
        if (index.fileCount() == 0L) pass("reindexFiles scan") {
            var after: String? = null
            while (true) {
                val page = store.bodiesAfter(after, 500)
                if (page.isEmpty()) break
                store.attachmentsOf(page.map { it.id })
                after = page.last().id
            }
        }
    }
}
