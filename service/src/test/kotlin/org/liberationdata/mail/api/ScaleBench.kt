package org.liberationdata.mail.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.accounts.AccountEntry
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.invites.Organised
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.FolderNode
import org.liberationdata.mail.store.LabelNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.OrganisedEventNode
import org.liberationdata.mail.store.Thumbs
import org.liberationdata.mail.sync.ContentFetcher
import org.liberationdata.mail.sync.SyncEngine
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.random.Random
import kotlin.test.Test

/**
 * Not part of the normal run (#298): a made-up mailbox about ten times a heavy user's, then the service's work on it
 * timed. `MAIL_SCALE_BENCH=300000 ./gradlew test --rerun --tests '*ScaleBench*'` builds about that many messages across five
 * accounts (two Gmail with hundreds of labels, two IMAP, one Microsoft), seeded so every run makes the same: long
 * conversations among them (a few of 100 to 400 messages), some held by two accounts, some replies with no threading
 * headers; a body for every message, about one in fifteen with files (pictures, PDFs, documents), one in seventy with a
 * calendar part, inline pictures; the search index; some files kept on disk with no thumbnail yet, and the calendar
 * parts' files.
 *
 * Then, as the service does, and each timed: the store opened (its indexes made, on a store from before them), the
 * start's own passes and the window's first pages; a place deep down; the longest conversation opened; searches, first
 * pages and pages deep down, with words and without, narrowed and not; an incremental Gmail sync round of a few hundred
 * changes, for one account and for two at once beside a whole-store pass; the one-time passes (conversations and
 * subjects joined again, the search index built again with its dates, the thumbnail backlog, guests' replies), each
 * also stopped part way; and the most memory the JVM used (heap, and the process's resident peak).
 *
 * MAIL_SCALE_BENCH_KEEP=<dir> builds the store there, or measures the one built there before, as the service finds it
 * (`MAIL_DB=<dir>/mail.db mail-service serve --no-sync` shows it). Measuring changes it (a sync round, the passes): copy
 * it first to measure the same again; a store the bench didn't build (Mail's own) is refused. MAIL_SCALE_BENCH_MEASURE=0 only builds. The build gives the test JVM the
 * service's own memory flags (build.gradle.kts), so its memory is the service's.
 */
class ScaleBench {
    private val t0 = System.nanoTime()
    private fun say(s: String) = println("BENCH %8d ms  %s".format((System.nanoTime() - t0) / 1_000_000, s))
    private fun <T> timed(name: String, block: () -> T): T {
        val s = System.nanoTime()
        return block().also { say("$name: ${(System.nanoTime() - s) / 1_000_000} ms") }
    }
    private fun ms(block: () -> Unit): Long = System.nanoTime().let { s -> block(); (System.nanoTime() - s) / 1_000_000 }

    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `a mailbox ten times a heavy user's`() {
        val asked = System.getenv("MAIL_SCALE_BENCH")?.toIntOrNull()
        val keep = System.getenv("MAIL_SCALE_BENCH_KEEP")?.let(Path::of)
        assumeTrue(asked != null || keep?.resolve("mail.db")?.exists() == true, "MAIL_SCALE_BENCH not set")
        val dir = keep?.also { Files.createDirectories(it); keptStore(it) } ?: Files.createTempDirectory("scale-bench")
        try {
            if (!dir.resolve("mail.db").exists()) Build(dir, asked!!).run()
            if (System.getenv("MAIL_SCALE_BENCH_MEASURE") != "0") Measure(dir).run()
        } finally {
            if (keep == null) dir.deleteRecursively()
        }
    }

    // ---- the made-up mailbox ----------------------------------------------------------------------------------------

    /** One account of the mailbox: its share of the messages, and how its provider keeps them. */
    private data class Acct(val email: String, val provider: String, val share: Double, val labels: Int) {
        val id = Ids.account(email, provider)
    }

    private val accounts = listOf(
        Acct("ada@example.com", "gmail", 0.40, 300),
        Acct("ada.work@example.org", "gmail", 0.20, 120),
        Acct("ada@zoho.example", "imap", 0.20, 0),
        Acct("ada@outlook.example", "microsoft", 0.13, 0),
        Acct("ada@icloud.example", "imap", 0.07, 0),
    )

    /** "Now" for the made-up mail: the newest is an hour old, the oldest ten years. */
    private val now = System.currentTimeMillis()
    private val years = 10L * 365 * 24 * 3_600_000L

    private inner class Build(private val dir: Path, private val total: Int) {
        private val rnd = Random(298)
        private val people = (0 until 20_000).map { i -> "${first[i % first.size]} ${last[(i / first.size) % last.size]}" to "p$i@${domains[i % domains.size]}" }
        /** Message-IDs stored, for another account to hold too. */
        private val held = ArrayList<String>()
        private val vocabulary = Vocabulary(rnd)
        private val files = ContentFiles(dir)
        private var fileBytesJpeg = jpeg()
        private var fileBytesPdf = pdf()

        fun run() {
            say("building about $total messages in $dir")
            Files.writeString(dir.resolve(BUILT), "")
            MailStore(dir.resolve("mail.db")).use { store ->
                SearchIndex(dir.resolve("search.db")).use { index ->
                    for (a in accounts) account(store, index, a, (total * a.share).toInt())
                    index.builtInFull()
                    val c = accounts.map { store.counts(it.id) }
                    say("store: ${c.sumOf { it.messages }} messages, ${c.sumOf { it.threads }} threads, ${c.first().people} people, ${c.sumOf { it.labels }} labels, ${store.count("MATCH ()-[e]->() RETURN count(e)", emptyMap())} relationships; ${index.fileCount()} files indexed")
                }
            }
            AccountList(dir.resolve("accounts.json")).save(accounts.map { AccountEntry(it.email, provider = it.provider) })
            say("mail.db ${Files.size(dir.resolve("mail.db")) / 1_048_576} MB, search.db ${Files.size(dir.resolve("search.db")) / 1_048_576} MB")
        }

        private fun account(store: MailStore, index: SearchIndex, a: Acct, count: Int) {
            val s = System.nanoTime()
            store.saveAccount(AccountNode(id = a.id, provider = a.provider, email = a.email, phase = "ready", historyId = "1000", startHistoryId = "1",
                conversationsJoined = true, subjectsJoined = true, siblingsJoined = true, lastSyncAt = now - 60_000))
            val labelIds = (0 until a.labels).map { "Label_$it" }
            if (a.provider == "gmail") store.saveLabels(
                listOf("INBOX", "SENT", "DRAFT", "TRASH", "SPAM", "UNREAD", "STARRED", "IMPORTANT", "CATEGORY_PROMOTIONS", "CATEGORY_UPDATES", "CATEGORY_SOCIAL", "CATEGORY_FORUMS")
                    .map { LabelNode(MailStore.labelId(a.id, it), a.id, it, it, "system") } +
                    labelIds.mapIndexed { i, l -> LabelNode(MailStore.labelId(a.id, l), a.id, l, "${vocabulary.word(i + 50)}/${vocabulary.word(i + 400)}", "user") },
            ) else for (role in listOf("inbox", "sent", "drafts", "archive", "trash", "junk")) {
                store.saveFolder(FolderNode("${a.id}:f:$role", a.id, role, role, if (a.provider == "imap") 7L else 0L, lastUid = count.toLong(), complete = true, lastSyncAt = now - 60_000))
            }
            // An event organised here two years ago, so the guests' replies pass reads the calendar parts since.
            store.saveOrganisedEvent(OrganisedEventNode("${a.id}:o:1", a.id, "uid-1@${a.email}", 0, "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n", "[]", "send-1", now - 2 * 365 * 86_400_000L))
            val batch = ArrayList<ParsedMessage>()
            val content = ArrayList<MailStore.Content>()
            var made = 0
            var t = 0
            var uid = 0L
            fun flush() {
                if (batch.isNotEmpty()) store.saveFetched(a.id, batch)
                batch.clear()
                if (content.isNotEmpty()) {
                    store.saveContent(content, tell = false)
                    index.index(content.mapNotNull { it.body })
                    index.indexFiles(content.flatMap { ContentFetcher.fileDocs(it) })
                    for (c in content) for (f in c.attachments) if (f.localPath != null) store.setFile(f.id, f.localPath!!, now)
                }
                content.clear()
            }
            while (made < count) {
                val size = when (rnd.nextInt(1000)) {
                    in 0..599 -> 1
                    in 600..749 -> 2
                    in 750..879 -> rnd.nextInt(3, 6)
                    in 880..979 -> rnd.nextInt(6, 26)
                    in 980..998 -> rnd.nextInt(26, 101)
                    else -> rnd.nextInt(100, 401)
                }.coerceAtMost(count - made).coerceAtLeast(1)
                // A conversation's start anywhere in ten years, more of them recent; its messages hours to days apart.
                val start = now - 3_600_000L - (years * rnd.nextDouble().let { it * it }).toLong()
                val subject = vocabulary.subject()
                val gap = if (size > 25) 6 * 3_600_000L else 20 * 3_600_000L
                val chain = ArrayList<String>()
                val shared = held.isNotEmpty() && rnd.nextInt(100) < 5
                val crowd = (0 until rnd.nextInt(1, 6)).map { people[vocabulary.zipf(people.size)] }
                val gmailThread = "t$t"
                val inbox = rnd.nextInt(100) < 55
                val quiet = a.provider == "gmail" && rnd.nextInt(100) < 30
                val labels = if (a.provider == "gmail" && rnd.nextInt(100) < 35) (0..rnd.nextInt(2)).map { labelIds[vocabulary.zipf(labelIds.size)] } else emptyList()
                for (k in 0 until size) {
                    val at = minOf(now - 3_600_000L, start + k * (gap / 2 + rnd.nextLong(gap)))
                    val mine = rnd.nextInt(100) < 18
                    val mid = if (shared && k == 0) held[rnd.nextInt(held.size)] else "${t}.$k.${a.id.hashCode().toUInt()}@mail.example"
                    val from = if (mine) "Ada <${a.email}>" else crowd[k % crowd.size].let { "${it.first} <${it.second}>" }
                    val headers = HashMap<String, String>()
                    headers["from"] = from
                    headers["to"] = if (mine) crowd.joinToString(", ") { "${it.first} <${it.second}>" } else "Ada <${a.email}>"
                    if (rnd.nextInt(5) == 0) headers["cc"] = (0..rnd.nextInt(3)).joinToString(", ") { people[rnd.nextInt(people.size)].let { p -> "${p.first} <${p.second}>" } }
                    headers["subject"] = if (k == 0) subject else "Re: $subject"
                    headers["message-id"] = "<$mid>"
                    // Microsoft's messages carry no threading headers (GraphSync), and a few replies elsewhere neither.
                    if (chain.isNotEmpty() && a.provider != "microsoft" && rnd.nextInt(100) >= 2) {
                        headers["in-reply-to"] = "<${chain.last()}>"
                        headers["references"] = chain.takeLast(12).joinToString(" ") { "<$it>" }
                    }
                    chain += mid
                    val last = k == size - 1
                    val system = buildList {
                        when {
                            mine -> add("SENT")
                            rnd.nextInt(1000) < 15 -> add("TRASH")
                            rnd.nextInt(1000) < 10 -> add("SPAM")
                            inbox -> add("INBOX")
                        }
                        if (!mine && (at > now - 30 * 86_400_000L && rnd.nextInt(3) == 0 || rnd.nextInt(100) < 3)) add("UNREAD")
                        if (rnd.nextInt(100) < 2) add("STARRED")
                        if (last && mine && rnd.nextInt(300) == 0) { remove("SENT"); add("DRAFT") }
                        if (quiet && !mine) add(listOf("CATEGORY_PROMOTIONS", "CATEGORY_UPDATES", "CATEGORY_SOCIAL")[t % 3])
                    }
                    val provider = when (a.provider) {
                        "imap" -> "${if (mine) "sent" else if ("TRASH" in system) "trash" else if ("SPAM" in system) "junk" else if ("INBOX" in system) "inbox" else "archive"}.7.${++uid}"
                        "microsoft" -> "AAMk$t.$k"
                        else -> "m$t.$k"
                    }
                    val thread = when (a.provider) { "imap" -> provider; "microsoft" -> "conv$t"; else -> gmailThread }
                    val multipart = rnd.nextInt(15) == 0
                    val msg = GmailMessage(provider, thread, (system + if (a.provider == "gmail") labels else emptyList()).distinct(), null, at, 2_000L + rnd.nextInt(80_000),
                        if (multipart) "multipart/mixed" else "multipart/alternative", headers)
                    val parsed = Mapping.parse(a.id, msg)
                    batch += parsed
                    content += content(a, parsed, at, multipart)
                    made++
                    if (batch.size == 500) flush()
                }
                held += chain.first()
                t++
            }
            flush()
            say("built ${a.id}: $made messages, $t conversations, in ${(System.nanoTime() - s) / 1_000_000} ms")
        }

        /** A message's body, files and calendar part, as the content fetch stores them. */
        private fun content(a: Acct, p: ParsedMessage, at: Long, multipart: Boolean): MailStore.Content {
            val m = p.node
            val text = vocabulary.text(rnd.nextInt(20, if (rnd.nextInt(10) == 0) 1200 else 300))
            val body = BodyNode(m.id, m.threadId, a.id, at, m.subject, listOfNotNull(m.fromName, m.fromEmail).joinToString(" "), text, plain = rnd.nextBoolean(), fetchedAt = at)
            val parts = ArrayList<AttachmentNode>()
            fun part(n: Int, name: String, type: String, size: Long, listed: Boolean, inline: Boolean = false) =
                AttachmentNode(id = "${m.id}:f$n", messageId = m.id, account = a.id, threadId = m.threadId, at = at, partId = "1.$n", providerAttachmentId = "att$n",
                    name = name, mimeType = type, size = size, listed = listed, inline = inline, contentId = if (inline) "<img$n@x>" else null)
            if (multipart) repeat(rnd.nextInt(1, 4)) { n ->
                val (name, type) = when (rnd.nextInt(20)) {
                    in 0..8 -> "IMG_${rnd.nextInt(100_000)}.jpg" to "image/jpeg"
                    in 9..15 -> "${vocabulary.word(rnd.nextInt(3000))}-${rnd.nextInt(1000)}.pdf" to "application/pdf"
                    in 16..17 -> "${vocabulary.word(rnd.nextInt(3000))}.docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                    else -> "${vocabulary.word(rnd.nextInt(3000))}.xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                }
                parts += part(n, name, type, 20_000L + rnd.nextInt(4_000_000), listed = true)
            }
            if (rnd.nextInt(10) == 0) parts += part(8, "logo.png", "image/png", 4_000L, listed = false, inline = true)
            if (rnd.nextInt(70) == 0) parts += part(9, "invite.ics", "text/calendar", 1_500L, listed = false)
            // Kept on disk: every calendar part since the event organised here (read for guests' replies), and some files
            // with no thumbnail yet, as Mail kept them before it made thumbnails (the backlog).
            val kept = parts.map { f ->
                val bytes = when {
                    f.mimeType == "text/calendar" && at > now - 2 * 365 * 86_400_000L -> ics(m.id, at)
                    f.listed == true && f.mimeType == "image/jpeg" && rnd.nextInt(12) == 0 -> fileBytesJpeg
                    f.listed == true && f.mimeType == "application/pdf" && rnd.nextInt(12) == 0 -> fileBytesPdf
                    else -> null
                }
                if (bytes == null) f else f.copy(localPath = files.saveFile(f.id, bytes), fetchedAt = now)
            }
            return MailStore.Content(m.id, m.threadId, body, kept)
        }

        /** A calendar part someone else sent: an invitation to their own event (no reply to one organised here). */
        private fun ics(id: String, at: Long): ByteArray = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Example//Bench//EN
            METHOD:REQUEST
            BEGIN:VEVENT
            UID:${id.hashCode().toUInt()}@calendar.example
            SEQUENCE:0
            DTSTAMP:20260101T000000Z
            DTSTART:20260301T090000Z
            DTEND:20260301T100000Z
            SUMMARY:${vocabulary.subject()}
            ORGANIZER;CN=Someone:mailto:someone@calendar.example
            ATTENDEE;PARTSTAT=NEEDS-ACTION:mailto:ada@example.com
            END:VEVENT
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n").toByteArray()

        private fun jpeg(): ByteArray {
            val img = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until 480) for (x in 0 until 640) img.setRGB(x, y, (x * 7 xor y * 13) and 0xffffff)
            return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
        }

        private fun pdf(): ByteArray = PDDocument().use { d ->
            d.addPage(PDPage())
            ByteArrayOutputStream().also { d.save(it) }.toByteArray()
        }
    }

    /** Words for subjects and bodies, a few common and most rare (Zipf-like), as mail's are. */
    private class Vocabulary(private val rnd: Random) {
        private val words = (0 until 40_000).map { buildString { repeat(rnd.nextInt(3, 11)) { append('a' + rnd.nextInt(26)) } } }
        fun word(i: Int) = words[i % words.size]
        /** An index in [0, n), small ones far more often. */
        fun zipf(n: Int): Int = (n * Math.pow(rnd.nextDouble(), 3.0)).toInt().coerceIn(0, n - 1)
        fun text(n: Int): String = buildString { repeat(n) { if (it > 0) append(' '); append(words[zipf(words.size)]) } }
        fun subject(): String = (0 until rnd.nextInt(2, 7)).joinToString(" ") { words[zipf(words.size)] }.replaceFirstChar { it.uppercase() }
    }

    // ---- what the service does with it, timed -------------------------------------------------------------------------

    private inner class Measure(private val dir: Path) {
        private val http = HttpClient.newHttpClient()
        private var port = 0
        private val json = jacksonObjectMapper()

        private fun get(path: String): Pair<Long, Map<*, *>> {
            val s = System.nanoTime()
            val r = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofString())
            val took = (System.nanoTime() - s) / 1_000_000
            check(r.statusCode() == 200) { "$path: ${r.statusCode()} ${r.body().take(200)}" }
            return took to json.readValue(r.body(), Map::class.java)
        }

        private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8)

        fun run() {
            val memory = Memory().also { it.start() }
            say("measuring ${dir.resolve("mail.db")}: ${Files.size(dir.resolve("mail.db")) / 1_048_576} MB, search.db ${Files.size(dir.resolve("search.db")) / 1_048_576} MB; load ${load()}")
            // ---- start: as `serve` does, up to the window's first pages --------------------------------------------------
            val store = timed("start: store opened (its schema and indexes enforced)") { MailStore(dir.resolve("mail.db")) }
            val index = timed("start: search index opened") { SearchIndex(dir.resolve("search.db")) }
            val files = ContentFiles(dir)
            val accounts = Accounts(store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), files, index, gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {})
            val ids = accounts.ids()
            timed("start: resummarise, every account (before the API is up)") { ids.forEach { store.resummarise(it) } }
            // The service makes or checks them in the background, once its first pages are out; timed alone here, before any page (#359).
            timed("start: listings made (a store from before them, once) or checked (each start after)") { store.keepListings() }
            // The same for who the mail is from and to (#360), then checked as the next start checks them.
            timed("start: people kept (a store from before them, once) or checked (each start after)") { store.keepPeople() }
            timed("start: people checked (each start after)") { store.keepPeople() }
            // And what the sync's own reads find (#362): resummarise above has nothing to do once they are kept.
            // Its batches timed too: what a sync round may wait for, as each holds the writer lock.
            batched("start: reads kept (a store from before them, once) or checked (each start after)") { stop -> store.keepReads(stop = stop) }
            timed("start: reads checked (each start after)") { store.keepReads() }
            timed("start: resummarise, every account, once the reads are kept") { ids.forEach { store.resummarise(it) } }
            timed("start: when each message and file is from kept (a store from before it, once) or checked (each start after)") { store.keepTimeSpans() }
            timed("start: when each is from checked (each start after)") { store.keepTimeSpans() }
            // The three checks as the start ran them before (#409): each alone, reading every message of each account, in
            // threads of their own; then as it runs them now, from one read of each account's messages. Each with the
            // writer lock's holds and the heap, and each account's one read alone.
            held(store, "start: people checked alone") { store.keepPeople() }
            held(store, "start: reads checked alone") { store.keepReads() }
            held(store, "start: when each is from checked alone") { store.keepTimeSpans() }
            held(store, "start: the three checks in threads of their own, as before #409") {
                listOf({ store.keepPeople() }, { store.keepReads() }, { store.keepTimeSpans() }).map { Thread.ofPlatform().start { it() } }.forEach { it.join() }
            }
            held(store, "start: the three checks from one read of each account's messages (checkAtStart)") { store.checkAtStart() }
            for (a in ids) {
                val n = store.count("MATCH (m:Message {account: \$a}) RETURN count(m)", mapOf("a" to a))
                held(store, "start: $a's messages read once for the three checks ($n messages)") { store.startRead(a, people = true, reads = true) }
            }
            port = ServerSocket(0).use { it.localPort }
            val server = ApiServer(store, null, port, files = files, search = index, accounts = accounts, firstPages = FirstPages.opened())
            server.start()
            say("start: API up")
            timed("start: warm (the Inbox's first page, read once)") { server.warm() }
            firstPages("start, cold")
            firstPages("again, warm")
            timed("start: sync status (full)") { get("/api/sync/status") }
            timed("start: sync status (full), again") { get("/api/sync/status") }
            // What the full status's counts cost, each kind for every account (#360).
            say("status: people ${ms { store.sharedCounts() }} ms; messages by fetched and body ${ms { ids.forEach { store.rowsForTest(MailStore.MESSAGE_GROUPS, mapOf("a" to it)) } }} ms; " +
                "threads ${ms { ids.forEach { store.count(MailStore.THREAD_COUNT, mapOf("a" to it)) } }} ms; labels ${ms { ids.forEach { store.count(MailStore.LABEL_COUNT, mapOf("a" to it)) } }} ms; " +
                "places ${ms { ids.forEach { store.placeCounts(it) } }} ms; files ${ms { ids.forEach { store.rowsForTest(MailStore.ATTACHMENT_GROUPS, mapOf("a" to it)) } }} ms; " +
                "(not counted any more: relationships ${ms { store.count("MATCH ()-[e]->() RETURN count(e)", emptyMap()) }} ms)")
            timed("start: sync status (light)") { get("/api/sync/status?light=1") }

            // ---- places and a long conversation -------------------------------------------------------------------------
            for (place in listOf("inbox", "archive", "sent", "flagged", "media", "quiet", "trash", "drafts")) {
                var next: String? = null
                val times = ArrayList<Long>()
                var pages = 0
                // 20 pages of 100 down, as scrolling asks, then one jump far down by a cursor.
                while (pages < 20) {
                    val (took, page) = get("/api/threads?place=$place&limit=100" + (next?.let { "&before=${enc(it)}" } ?: ""))
                    times += took
                    pages++
                    next = page["next"] as String? ?: break
                }
                say("place $place: first page ${times.first()} ms; ${times.size} pages of 100 scrolled, mean ${times.average().toLong()} ms, slowest ${times.max()} ms")
            }
            val deep = get("/api/threads?place=archive&limit=100&before=${enc("${now - years / 2}:~")}").first
            say("place archive, a page five years down: $deep ms")
            val longest = longest(store)
            for ((t, n) in longest) {
                val (open, _) = get("/api/threads/${enc(t)}")
                val (bodies, _) = get("/api/threads/${enc(t)}/bodies")
                val (again, _) = get("/api/threads/${enc(t)}")
                say("conversation of $n messages: opened $open ms (again $again ms), bodies $bodies ms")
            }

            // A sender checked as a message opens (senderCheck.ts): how much mail they sent before.
            for (who in listOf("p0@example.com", "nobody@nowhere.example")) {
                val (took, _) = get("/api/sender?address=${enc(who)}&before=$now")
                say("sender check $who: $took ms")
            }

            // ---- search ---------------------------------------------------------------------------------------------------
            search()

            // ---- what each sync or content round reads besides its changes, for the biggest account ----------------------
            val first = ids.first()
            say("round: unbodied(200), what the content fetch takes next: ${ms { store.unbodied(first, 200) }} ms")
            say("round: filesToPreload(14 days): ${ms { store.filesToPreload(first, now - 14 * 86_400_000L, 400) }} ms")
            say("round: dmarcDomains, the senders' pictures to look up: ${ms { store.dmarcDomains(first) }} ms")
            say("round: threadingUnreadCount: ${ms { store.threadingUnreadCount(first) }} ms")
            say("round: threadingUnread(100), what the headers' reading takes next: ${ms { store.threadingUnread(first, 100) }} ms")
            say("round: threadingComparison (a new engine's first round): ${ms { store.threadingComparison(first) }} ms")
            say("round: counts for the status, every account: ${ms { ids.forEach { store.stored(it) } }} ms")

            // Who is in the mail, for Compose's suggestions: read once after the first pages (people-first), then asked.
            timed("people: the first suggestion (every account's senders and recipients read)") { get("/api/people?q=a") }
            timed("people: the next suggestion") { get("/api/people?q=be") }
            say("people: every account's correspondents read again (the store's part of the first suggestion): ${ms { ids.forEach { store.correspondents(it) } }} ms")

            // ---- sync: a round of a few hundred changes, alone and with others -------------------------------------------
            val big = ids.first()
            val imap = ids.first { it.startsWith("imap:") }
            sync(store, ids.filter { it.startsWith("gmail:") }, imap)
            // Later, the mail changed by those rounds (#360).
            timed("after the sync rounds: sync status (full)") { get("/api/sync/status") }
            // Their new mail waits for its bodies: what the content fetch takes next, with some to take.
            say("after the sync rounds: unbodied(200), ${store.unbodied(big, 100_000).size} waiting: ${ms { store.unbodied(big, 200) }} ms")
            timed("after the sync rounds: people, a suggestion") { get("/api/people?q=da") }
            timed("after the sync rounds: people, the next") { get("/api/people?q=fa") }
            server.stop()

            // ---- the one-time passes, each alone (the API stopped: its own guests' replies pass would race this one's) ---
            passes(store, index, files, big, imap)

            say("memory: ${memory.stop()}")
            store.close()
            index.close()
        }

        private fun firstPages(label: String) {
            val places = listOf("inbox", "quiet", "flagged", "sent", "drafts", "archive", "trash", "media")
            val pool = Executors.newFixedThreadPool(places.size + 2)
            val s = System.nanoTime()
            val asked = places.map { "/api/threads?place=$it&limit=100" } + listOf("/api/accounts", "/api/sync/status?light=1")
            val each = asked.map { path -> pool.submit<Long> { get(path).first } }.map { it.get() }
            say("$label: every first page in ${(System.nanoTime() - s) / 1_000_000} ms (${asked.zip(each).joinToString { (p, t) -> "${p.substringAfter("place=").substringBefore('&').removePrefix("/api/")} $t" }})")
            pool.shutdown()
        }

        /** The longest conversations by message count. */
        private fun longest(store: MailStore): List<Pair<String, Long>> {
            val rows = store.rowsForTest("MATCH (t:Thread) WHERE t.messageCount > 150 RETURN {a: t.id, b: t.messageCount} ORDER BY t.messageCount DESC LIMIT 2")
            return rows.map { it["a"] as String to (it["b"] as Number).toLong() }
        }

        private fun search() {
            fun pages(label: String, q: String, extra: String = "", deepPages: Int = 10) {
                val times = ArrayList<Long>()
                var after: String? = null
                var hits = 0
                for (p in 0 until deepPages) {
                    val (took, page) = get("/api/search?q=${enc(q)}&limit=30$extra" + (after?.let { "&after=${enc(it)}" } ?: ""))
                    times += took
                    hits += (page["hits"] as List<*>).size
                    after = page["next"] as String? ?: break
                }
                val cold = after?.let { a ->
                    // The same deep page asked by a search no longer kept: read from its start.
                    val offset = a.substringAfter(':').toInt()
                    val far = "${a.substringBefore(':')}:${offset * 10}"
                    get("/api/search?q=${enc(q)}&limit=30$extra&after=${enc(far)}").first to offset * 10
                }
                say("search $label: first ${times.first()} ms, ${times.size} pages of 30 (${hits} threads) mean ${times.average().toLong()} ms, slowest ${times.max()} ms" +
                    (cold?.let { "; thread ${it.second} not kept: ${it.first} ms" } ?: ""))
            }
            // The build's vocabulary, made again from its seed: the first words are the commonest.
            val words = Vocabulary(Random(298)).let { v -> listOf(v.word(0), v.word(3), v.word(40), v.word(4000)) }
            pages("no words, from one sender", "", "&from=${enc("p0@example.com")}")
            pages("no words, unread", "", "&unread=1")
            pages("no words, a year", "", "&since=${enc(java.time.Instant.ofEpochMilli(now - 2 * 365 * 86_400_000L).toString())}&until=${enc(java.time.Instant.ofEpochMilli(now - 365 * 86_400_000L).toString())}")
            for (w in words) pages("'$w'", w)
            pages("'${words[0]} ${words[2]}'", "${words[0]} ${words[2]}")
            pages("'${words[1]}', from one sender", words[1], "&from=${enc("p0@example.com")}")
            pages("'${words[1]}', unread", words[1], "&unread=1")
            pages("'${words[1]}', a year", words[1], "&since=${enc(java.time.Instant.ofEpochMilli(now - 2 * 365 * 86_400_000L).toString())}&until=${enc(java.time.Instant.ofEpochMilli(now - 365 * 86_400_000L).toString())}")
            pages("files 'img'", "img", "&files=1")
            pages("files, photos", "", "&kind=photo")
            pages("'${words[2]}', with a PDF", words[2], "&kind=pdf")
            pages("a word no message has", "zzzzzzzzq")
            for (kind in listOf("all", "photo", "document")) runCatching {
                val (first, page) = get("/api/media?kind=$kind&limit=60")
                val next = page["next"] as String?
                val second = next?.let { get("/api/media?kind=$kind&limit=60&before=${enc(it)}").first }
                say("media $kind: first page $first ms, next $second ms")
            }.onFailure { say("media $kind: ${it.message}") }
        }

        private fun passes(store: MailStore, index: SearchIndex, files: ContentFiles, big: String, imap: String) {
            // What one batch of each pass cost when a batch was asked for as `id > $after ORDER BY id LIMIT n`, before #298:
            // a pass took that for every batch.
            say("before #298, one batch of 500 of joinStoredConversations: ${ms { store.rowsForTest("MATCH (m:Message) WHERE m.account = \$a AND m.messageId IS NOT NULL AND m.id > \$after RETURN {a: m.id} ORDER BY m.id LIMIT 500", mapOf("a" to big, "after" to "")) }} ms")
            say("before #298, one page of 100 of the search index built again: ${ms { store.rowsForTest("MATCH (b:Body) WHERE b.id > \$after RETURN {a: b.id, t: b.text} ORDER BY b.id LIMIT 100", mapOf("after" to "")) }} ms")
            // Conversations joined again (once an account, for mail stored before), and the subjects.
            for (a in listOf(big, imap)) {
                batched("joinStoredConversations $a") { stop -> store.joinStoredConversations(a, stop = stop) }
                batched("joinStoredSubjects $a") { stop -> store.joinStoredSubjects(a, stop = stop) }
            }
            // Stoppable: stopped a second in, how long it takes to end.
            stopped("joinStoredConversations") { stop -> store.joinStoredConversations(big, stop = stop) }
            stopped("joinStoredSubjects") { stop -> store.joinStoredSubjects(big, stop = stop) }
            // The search index built again with its dates: as the content fetch does (ContentFetcher.reindexIfEmpty), into
            // a new index of its own, 100 bodies a page, each page read and indexed under the store's lock.
            val again = dir.resolve("search-again.db")
            SearchIndex(again).use { idx ->
                var n = 0
                var slowest = 0L
                val took = ms {
                    for (some in store.bodyIds().chunked(100)) {
                        slowest = maxOf(slowest, ms { n += store.alone { store.bodies(some).values.also(idx::index) }.size })
                    }
                }
                say("pass: search index built again, $n bodies in $took ms (slowest page, the store's lock held: $slowest ms)")
            }
            for (f in listOf("search-again.db", "search-again.db-wal", "search-again.db-shm")) Files.deleteIfExists(dir.resolve(f))
            // The files' search built again (once, when it has none): as ContentFetcher.reindexFiles.
            run {
                var slowest = 0L
                var n = 0
                val took = ms {
                    for (some in store.bodyIds().chunked(100)) {
                        slowest = maxOf(slowest, ms { store.alone { n += store.attachmentsOf(store.bodies(some).keys).values.sumOf { it.size } } })
                    }
                }
                say("pass: files' search read again, $n files in $took ms (slowest page: $slowest ms)")
            }
            // The thumbnail backlog, as `serve` runs it (10 at a time, 200 ms between).
            say("before #298, one batch of 10 of the thumbnail backlog: ${ms { store.rowsForTest("MATCH (a:Attachment) WHERE a.localPath IS NOT NULL AND a.thumbPath IS NULL AND a.noThumb IS NULL RETURN {a: a.id} ORDER BY a.at DESC LIMIT 10") }} ms")
            val todo = store.thumbsToMake().size
            val thumbs = Thumbs(store, files)
            val made = timed("pass: thumbnail backlog of $todo files (10 a batch, 200 ms between)") { thumbs.backlog() }
            say("  made $made thumbnails; thumbsToMake, backlog empty: ${ms { store.thumbsToMake() }} ms")
            // Snippets made again without markup (#27): once, its first run reading every message and body.
            Files.deleteIfExists(dir.resolve(org.liberationdata.mail.store.SnippetRepair.DONE))
            timed("pass: snippet repair (first run)") { org.liberationdata.mail.store.SnippetRepair(store, files, index) {}.run() }
            // Guests' replies: every calendar part since the event organised here read once. The service's own pass read
            // them as the API started: marked unread again, as an older Mail left them.
            store.execForTest("MATCH (a:Attachment) WHERE a.replyRead = true SET a.replyRead = null")
            val organised = Organised(store, fileOf = { a -> a.localPath?.let(files::file) })
            for (a in listOf(big, imap)) {
                val read = timed("pass: guests' replies $a") { organised.countReplies(a) }
                say("  read $read messages' calendar parts; repliesUnread, none left: ${ms { store.repliesUnread(a, 0, 50) }} ms")
            }
            timed("pass: resummarise $big, none to do") { store.resummarise(big) }
            // Files a crash left that the store doesn't know: once, some minutes after the start (FileSweep).
            timed("pass: every file the store knows read (contentPaths)") { store.contentPaths().size }
            timed("pass: file sweep") { org.liberationdata.mail.store.FileSweep(store, files).run() }
        }

        /**
         * [block] timed, with the writer lock's holds meanwhile (each transaction's, any thread's) and the most heap used
         * (sampled every 5 ms, garbage and all) above what was live before it.
         */
        private fun held(store: MailStore, name: String, block: () -> Unit) {
            fun heap() = ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
            System.gc()
            val base = heap()
            val holds = java.util.concurrent.ConcurrentLinkedQueue<Long>()
            val peak = AtomicLong(base)
            val running = AtomicBoolean(true)
            val sampler = Thread.ofPlatform().daemon().start { while (running.get()) { peak.accumulateAndGet(heap(), ::maxOf); Thread.sleep(5) } }
            store.heldForTest = { holds += it }
            val s = System.nanoTime()
            try {
                block()
            } finally {
                val took = (System.nanoTime() - s) / 1_000_000
                store.heldForTest = null
                running.set(false)
                sampler.join()
                val h = holds.toList()
                say("$name: $took ms; the writer lock held ${h.size} times, ${h.sum() / 1_000_000} ms in all, the longest ${(h.maxOrNull() ?: 0) / 1_000_000} ms; " +
                    "heap at most ${(peak.get() - base) / 1_048_576} MB above the ${base / 1_048_576} MB live before")
            }
        }

        /** [pass] timed, and its batches: the time between two asks of its stop is a batch's, what another writer may wait. */
        private fun batched(name: String, pass: (() -> Boolean) -> Int) {
            var last = System.nanoTime()
            var slowest = 0L
            var batches = 0
            val s = System.nanoTime()
            val n = pass {
                val t = System.nanoTime()
                if (batches++ > 0) slowest = maxOf(slowest, t - last)
                last = t
                false
            }
            say("pass: $name: $n in ${(System.nanoTime() - s) / 1_000_000} ms, $batches batches, the slowest ${slowest / 1_000_000} ms")
        }

        private fun stopped(name: String, pass: (() -> Boolean) -> Int) {
            val at = AtomicLong(Long.MAX_VALUE)
            val began = System.nanoTime()
            val stop = { System.nanoTime() - began > 1_000_000_000L && at.compareAndSet(Long.MAX_VALUE, System.nanoTime()).let { true } }
            val n = pass(stop)
            say(if (at.get() == Long.MAX_VALUE) "pass: $name ended ($n) before a second, not stopped"
                else "pass: $name stopped a second in: ended ${(System.nanoTime() - at.get()) / 1_000_000} ms after ($n done)")
        }

        /** An incremental round of [changes] for each of [gmail] at once, against a made-up Gmail; beside [besides]' pass when given. */
        private fun sync(store: MailStore, gmail: List<String>, besides: String) {
            val fake = FakeGmail(store)
            try {
                val one = round(fake, store, gmail.take(1), "first round of a new engine (threading compared)", fresh = true)
                round(fake, store, gmail.take(1), "next round", fresh = false, engines = one)
                val two = round(fake, store, gmail, "two accounts at once", fresh = true)
                // Beside a whole-store pass on another account: the one writer at a time.
                val running = AtomicBoolean(true)
                val pass = Thread.ofPlatform().start {
                    while (running.get()) store.joinStoredConversations(besides, stop = { !running.get() })
                }
                Thread.sleep(500)
                round(fake, store, gmail, "two accounts at once, beside joinStoredConversations $besides", fresh = false, engines = two)
                // And a page read while it all runs: readers don't wait on the writer (SQLite's write-ahead log).
                val reads = ArrayList<Long>()
                val reader = Thread.ofPlatform().start { repeat(20) { reads += get("/api/threads?place=inbox&limit=100").first } }
                round(fake, store, gmail, "again, with the Inbox read meanwhile", fresh = false, engines = two)
                reader.join()
                running.set(false)
                pass.join()
                say("  the Inbox's first page, read 20 times meanwhile: mean ${reads.average().toLong()} ms, slowest ${reads.max()} ms")
            } finally {
                fake.close()
            }
        }

        private fun round(fake: FakeGmail, store: MailStore, gmail: List<String>, label: String, fresh: Boolean, engines: List<SyncEngine>? = null): List<SyncEngine> {
            gmail.forEach(fake::changes)
            val es = if (fresh || engines == null) gmail.map { fake.engine(it) } else engines
            val s = System.nanoTime()
            val each = es.map { e -> Thread.ofPlatform().start { e.run() } to e }
            each.forEach { it.first.join() }
            val took = (System.nanoTime() - s) / 1_000_000
            for (e in es) e.progress.lastError?.let { say("  sync error: $it") }
            say("sync $label: ${gmail.size} account(s), ${CHANGES} changes each, in $took ms")
            return es
        }

        private fun load(): String = runCatching { Files.readString(Path.of("/proc/loadavg")).split(' ').take(3).joinToString(" ") }.getOrDefault("?")
    }

    /**
     * A made-up Gmail on localhost for the stored Gmail accounts: each round's history brings [CHANGES] changes: new mail
     * (some answering stored conversations), labels added and taken off stored messages, a few deleted.
     */
    private inner class FakeGmail(private val store: MailStore) : AutoCloseable {
        private val json = jacksonObjectMapper()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also {
            it.executor = Executors.newFixedThreadPool(8)
            it.createContext("/") { ex -> ex.use { e -> handle(e) } }
            it.start()
        }
        private val rnd = Random(51)
        private val history = HashMap<String, Pair<Long, List<Map<String, Any>>>>()
        private val messages = java.util.concurrent.ConcurrentHashMap<String, GmailMessage>()
        private var n = 0
        private val tokens: Path = Files.createTempDirectory("scale-bench-token")

        /** The next round's changes for [account]. */
        fun changes(account: String) {
            val email = Ids.emailOf(account)
            val stored = store.rowsForTest("MATCH (m:Message {account: \$a}) WHERE m.at > \$since RETURN {a: m.providerId, b: m.threadId, c: m.messageId} LIMIT 3000",
                mapOf("a" to account, "since" to now - 365 * 86_400_000L))
            val (id, _) = history[account] ?: (1000L to emptyList())
            val records = ArrayList<Map<String, Any>>()
            repeat(CHANGES) { i ->
                val pick = stored[rnd.nextInt(stored.size)]
                val pid = pick["a"] as String
                val tid = (pick["b"] as String).substringAfter(":t:")
                val h = (id + i + 1).toString()
                when (rnd.nextInt(100)) {
                    in 0..44 -> {
                        // New mail: half answering a stored conversation.
                        val m = "n${n++}"
                        val answers = rnd.nextBoolean()
                        val thread = if (answers) tid else "nt$m"
                        val headers = buildMap {
                            put("from", "Someone ${rnd.nextInt(5000)} <s${rnd.nextInt(5000)}@example.net>")
                            put("to", email)
                            put("subject", "New mail $m")
                            put("message-id", "<$m.$email@mail.example>")
                            if (answers && pick["c"] != null) { put("in-reply-to", "<${pick["c"]}>"); put("references", "<${pick["c"]}>") }
                        }
                        messages["$email/$m"] = GmailMessage(m, thread, listOf("INBOX", "UNREAD"), "new mail", now + i, 3000, "text/plain", headers)
                        records += mapOf("id" to h, "messagesAdded" to listOf(mapOf("message" to mapOf("id" to m, "threadId" to thread))))
                    }
                    in 45..69 -> records += mapOf("id" to h, "labelsRemoved" to listOf(mapOf("message" to mapOf("id" to pid, "threadId" to tid), "labelIds" to listOf("UNREAD", "INBOX"))))
                    in 70..94 -> records += mapOf("id" to h, "labelsAdded" to listOf(mapOf("message" to mapOf("id" to pid, "threadId" to tid), "labelIds" to listOf("STARRED", "Label_${rnd.nextInt(20)}"))))
                    else -> records += mapOf("id" to h, "messagesDeleted" to listOf(mapOf("message" to mapOf("id" to pid, "threadId" to tid))))
                }
            }
            history[account] = (id + CHANGES) to records
        }

        fun engine(account: String): SyncEngine {
            val email = Ids.emailOf(account)
            val token = tokens.resolve("$email.json")
            Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
            val gmail = GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/${enc(email)}")
            return SyncEngine(gmail, store, concurrency = 4, log = { if (System.getenv("MAIL_SCALE_BENCH_LOG") == "1") say("  [$email] $it") })
        }

        private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8)

        private fun handle(ex: HttpExchange) {
            val email = URLDecoder.decode(ex.requestURI.rawPath.split('/')[1], StandardCharsets.UTF_8)
            val path = "/" + ex.requestURI.rawPath.split('/').drop(2).joinToString("/")
            val account = Ids.account(email)
            val body: Any = when {
                path == "/profile" -> mapOf("emailAddress" to email, "messagesTotal" to 100_000, "threadsTotal" to 50_000, "historyId" to (history[account]?.first ?: 1000L).toString())
                path == "/labels" -> mapOf("labels" to (listOf("INBOX", "SENT", "DRAFT", "TRASH", "SPAM", "UNREAD", "STARRED").map { mapOf("id" to it, "name" to it, "type" to "system") } +
                    (0 until 120).map { mapOf("id" to "Label_$it", "name" to "label $it", "type" to "user") }))
                path == "/history" -> mapOf("history" to (history[account]?.second ?: emptyList()), "historyId" to (history[account]?.first ?: 1000L).toString())
                path.startsWith("/messages/") -> {
                    val m = messages["$email/${URLDecoder.decode(path.removePrefix("/messages/"), StandardCharsets.UTF_8)}"]
                        ?: return reply(ex, 404, mapOf("error" to mapOf("code" to 404)))
                    mapOf("id" to m.id, "threadId" to m.threadId, "labelIds" to m.labelIds, "snippet" to m.snippet, "internalDate" to m.internalDate.toString(), "sizeEstimate" to m.sizeEstimate,
                        "payload" to mapOf("mimeType" to m.mimeType, "headers" to m.headers.map { (k, v) -> mapOf("name" to k, "value" to v) }))
                }
                else -> return reply(ex, 404, mapOf("error" to mapOf("code" to 404)))
            }
            reply(ex, 200, body)
        }

        private fun reply(ex: HttpExchange, status: Int, body: Any) {
            val bytes = json.writeValueAsBytes(body)
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        @OptIn(ExperimentalPathApi::class)
        override fun close() {
            server.stop(0)
            (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
            tokens.deleteRecursively()
        }
    }

    /** The most heap used, and the process's resident peak (VmHWM), sampled every 50 ms. */
    private class Memory {
        private val running = AtomicBoolean(true)
        private val heapPeak = AtomicLong()
        private lateinit var thread: Thread
        fun start() {
            // The resident peak counted from here: what the build left is not the service's.
            runCatching { Files.writeString(Path.of("/proc/self/clear_refs"), "5") }
            for (p in ManagementFactory.getMemoryPoolMXBeans()) p.resetPeakUsage()
            thread = Thread.ofPlatform().daemon().start {
                while (running.get()) {
                    heapPeak.accumulateAndGet(ManagementFactory.getMemoryMXBean().heapMemoryUsage.used, ::maxOf)
                    Thread.sleep(50)
                }
            }
        }

        fun stop(): String {
            running.set(false)
            thread.join()
            val status = runCatching { Files.readAllLines(Path.of("/proc/self/status")) }.getOrDefault(emptyList())
            fun kb(name: String) = status.firstOrNull { it.startsWith("$name:") }?.substringAfter(':')?.trim()?.removeSuffix(" kB")?.trim()?.toLongOrNull()?.let { it / 1024 }
            val pools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }.sumOf { it.peakUsage.used } / 1_048_576
            val max = Runtime.getRuntime().maxMemory() / 1_048_576
            return "heap used at most ${heapPeak.get() / 1_048_576} MB (pools' peaks summed $pools MB; -Xmx $max MB); resident peak ${kb("VmHWM")} MB, now ${kb("VmRSS")} MB"
        }
    }

    companion object {
        /** Written where the bench builds a store: only such a store is measured, so never a real one. */
        internal const val BUILT = "scale-bench-built"

        /** Refuses a kept [dir] whose store the bench didn't build (MAIL_SCALE_BENCH_KEEP set to Mail's own directory). */
        internal fun keptStore(dir: Path) =
            check(!dir.resolve("mail.db").exists() || dir.resolve(BUILT).exists()) { "$dir holds a store ScaleBench didn't build: it measures only its own" }

        /** The changes a sync round brings, each account. */
        private const val CHANGES = 300
        private val first = listOf("Ada", "Ben", "Chen", "Dana", "Emeka", "Fatima", "Goran", "Hana", "Ines", "Jun", "Kofi", "Lena", "Mateo", "Nia", "Omar", "Priya", "Quinn", "Rosa", "Sven", "Tara")
        private val last = listOf("Abara", "Berg", "Costa", "Dube", "Evans", "Fischer", "Garcia", "Hall", "Ito", "Jensen", "Kim", "Lopez", "Moreau", "Novak", "Okafor", "Park", "Quint", "Rossi", "Silva", "Tanaka")
        private val domains = listOf("example.com", "example.org", "example.net", "mail.example", "corp.example", "school.example", "shop.example", "news.example")
    }
}
