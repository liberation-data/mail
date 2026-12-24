package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.search.HasFile
import org.liberationdata.mail.search.MailSearch
import org.liberationdata.mail.search.MediaKind
import org.liberationdata.mail.search.MediaSearch
import org.liberationdata.mail.search.Narrow
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The span each message and file is in, and the searches with no words that read by it (#361): the same as reading all of them. */
class TimeSpansTest {
    private val dir: Path = Files.createTempDirectory("time-spans")
    private val file = dir.resolve("mail.db")
    private val acct = Ids.account("me@example.com")
    private val work = Ids.account("work@example.com")
    private val both = listOf(acct, work)
    private val day = 24L * 3_600_000
    private val now = 1_800_000_000_000L

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    @Test
    fun `the spans of a time come newest first, each once, none left out`() {
        val top = TimeSpans.of(now)
        assertEquals((0..TimeSpans.LAST).toList().reversed(), TimeSpans.newestFirst(null, null, now).flatten().toList())
        assertEquals(top - 1, TimeSpans.newestFirst(null, null, now).first().last(), "up to the month before now at once")
        assertEquals(listOf(2, 4, 8), TimeSpans.newestFirst(null, null, now).map { it.size }.drop(1).take(3).toList())
        assertEquals((top - 20..top - 3).toList().reversed(), TimeSpans.newestFirst(now - 20 * Listings.SPAN_MS, now - 3 * Listings.SPAN_MS, now).flatten().toList())
        assertEquals(listOf(listOf(top)), TimeSpans.newestFirst(now, now, now).toList())
        assertEquals(emptyList(), TimeSpans.newestFirst(now, now - 2 * Listings.SPAN_MS, now).toList(), "none is from after its end")
        // Before 1970 and after 2100, the first and the last.
        assertEquals(listOf(0L, 0L, TimeSpans.LAST, TimeSpans.LAST), listOf(Long.MIN_VALUE, -1, Long.MAX_VALUE, 5_000_000_000_000).map(TimeSpans::of))
    }

    private fun MailStore.mail(id: String, account: String, at: Long, r: Random) {
        val labels = listOfNotNull("INBOX".takeIf { r.nextInt(4) > 0 }, "UNREAD".takeIf { r.nextInt(3) == 0 }, "STARRED".takeIf { r.nextInt(5) == 0 }, "TRASH".takeIf { r.nextInt(12) == 0 })
        val thread = "t${r.nextInt(70)}"
        saveFetched(account, listOf(Mapping.parse(account, GmailMessage(id, thread, labels, "", at, 100, "text/plain", mapOf("from" to "p${r.nextInt(4)}@example.org", "to" to "me@example.com", "subject" to "About $thread")))))
        val m = Ids.message(account, id)
        val files = (0 until r.nextInt(3)).map { i ->
            val (name, type) = listOf("a.pdf" to "application/pdf", "b.jpg" to "image/jpeg", "c.txt" to "text/plain", "d.zip" to "application/zip")[r.nextInt(4)]
            AttachmentNode("$m:a:$i", m, account, Ids.thread(account, thread), at, "$i", null, name, type, 3, inline = false, listed = r.nextInt(6) > 0)
        }
        saveContent(listOf(MailStore.Content(m, Ids.thread(account, thread), BodyNode(m, Ids.thread(account, thread), account, at, "About $thread", "p", "words", true), files)))
    }

    /** Mail over six years, some of it at one time, before 1970 or after 2100. */
    private fun MailStore.fill(r: Random, n: Int = 220) {
        for (a in both) if (account(a) == null) saveAccount(AccountNode(id = a, provider = "gmail", email = Ids.emailOf(a), phase = "ready", historyId = "1"))
        for (i in 0 until n) mail("m$i", both[i % 2], when (i) { 0 -> -5 * day; 1 -> 5_000_000_000_000; 2, 3, 4 -> now; else -> now - r.nextLong(6 * 365) * day }, r)
    }

    private val times = listOf(null to null, now - 365 * day to null, null to now - 900 * day, now - 800 * day to now - 300 * day, now to now + 1, now + day to now, null to 0L, now + 1 to null)

    private fun MailStore.scannedFiles(since: Long?, until: Long?) = scanned(since, until).map { it.id }

    private fun MailStore.scanned(since: Long?, until: Long?): List<AttachmentNode> = both.flatMap { listedFilesForTest(it) }
        .filter { it.listed == true && (since == null || it.at!! >= since) && (until == null || it.at!! < until) }
        .sortedWith(compareByDescending<AttachmentNode> { it.at }.thenByDescending { it.id })

    private fun MailStore.listedFilesForTest(account: String): List<AttachmentNode> =
        attachmentsOf(newestMessageIds(listOf(account), emptyList(), null, null, 10_000).map { it.first }).values.flatten()

    private fun MailStore.assertAsScanned() {
        for ((since, until) in times) {
            val scanned = newestMessageIds(both, emptyList(), since, until, 10_000)
            assertEquals(scanned, messageIdsBySpan(both, since, until, 10_000, now).toList(), "$since..$until")
            assertEquals(scanned.take(7), messageIdsBySpan(both, since, until, 7, now).toList())
            assertEquals(scannedFiles(since, until), filesBySpan(both, since, until, 10_000, now).map { it.id }.toList(), "$since..$until")
        }
        // Those after each file, as a page of Media goes on from the last one's: equal times by id, each file once.
        val files = filesBySpan(both, null, null, 10_000, now).toList()
        for ((i, f) in files.withIndex()) {
            assertEquals(files.drop(i + 1).map { it.id }, filesBySpan(both, null, null, 10_000, now, before = PageCursor(f.at!!, f.id)).map { it.id }.toList(), "after ${f.id}")
        }
        val shown = scanned(null, null).filter { f ->
            messages(listOf(f.messageId)).single().labelIds.orEmpty().none { it == Gmail.TRASH } && threadsById(listOf(f.threadId!!)).single().mailbox !in setOf(null, "trash", "spam")
        }
        for (kind in MediaKind.entries) {
            val ofKind = shown.filter { kind == MediaKind.ALL || MediaKind.ofFile(it.mimeType, it.name) == kind }.map { it.id }
            assertTrue(ofKind.isNotEmpty(), "$kind")
            for (limit in listOf(3, 10_000)) assertEquals(ofKind, media(kind, limit), "$kind by $limit")
        }
    }

    /** Media's files of [kind], a page of [limit] at a time. */
    private fun MailStore.media(kind: MediaKind, limit: Int): List<String> {
        val search = MediaSearch(this, batch = 7, scan = 50)
        val pages = generateSequence(search.find(both.toSet(), kind, "", limit)) { p -> p.next?.let { search.find(both.toSet(), kind, "", limit, it) } }
        return pages.flatMap { it.files }.map { it.file.id }.toList()
    }

    /** Every search with no words the window can ask, each in one page and a page at a time. */
    private fun MailStore.searches(): Map<Narrow, List<MailSearch.Found>> = buildMap {
        for ((since, until) in times) for (from in listOf(emptySet(), setOf("p1@example.org", "p2@example.org"))) for (kind in listOf(null, HasFile.PDF, HasFile.ATTACHMENT)) {
            for ((unread, flagged) in listOf(false to false, true to false, false to true, true to true)) {
                val narrow = Narrow(from, since, until, unread, flagged, kind)
                val search = MailSearch(this@searches, null)
                val all = search.find(both.toSet(), "", narrow, 1000, now = now)
                // Looked at a few at a time, so a page ends within a batch and a batch within a thread.
                val few = MailSearch(this@searches, null, batch = 20)
                val pages = (0..all.size step 9).flatMap { few.find(both.toSet(), "", narrow, 9, offset = it, now = now) }
                assertEquals(all.map { it.thread.id to it.messageId }, pages.map { it.thread.id to it.messageId }, "$narrow")
                assertEquals(all.map { it.thread.id }.distinct(), all.map { it.thread.id })
                put(narrow, all)
            }
        }
    }

    @Test
    fun `by its span or by reading all of it, the newest mail is the same`() {
        MailStore(file).use { store ->
            store.fill(Random(361))
            store.assertAsScanned()
            val threads = both.flatMap { a -> store.threadsById((0 until 70).map { Ids.thread(a, "t$it") }) }.associateBy { it.id }
            val newest = store.messages(store.newestMessageIds(both, emptyList(), null, null, 10_000).map { it.first }).sortedWith(compareByDescending<MessageNode> { it.at }.thenByDescending { it.id })
            val files = store.attachmentsOf(newest.map { it.id })
            for ((narrow, found) in store.searches()) {
                // Read from every message, as the rules say it.
                val matching = newest.filter { m -> narrow.takes(m) && narrow.takes(threads.getValue(m.threadId)) && (narrow.kind == null || files[m.id].orEmpty().any(narrow.kind!!::takes)) }
                val wanted = when {
                    narrow == Narrow.NOTHING -> emptyList()
                    narrow == Narrow(unread = narrow.unread, flagged = narrow.flagged) ->
                        threads.values.filter(narrow::takes).sortedWith(compareByDescending<ThreadNode> { it.lastAt }.thenByDescending { it.id }).map { it.id to it.latestMessageId }
                    else -> matching.groupBy { it.threadId }.map { (t, all) -> t to all.first().id }
                }
                assertEquals(wanted, found.map { it.thread.id to it.messageId }, "$narrow")
            }
            assertEquals(0, store.keepTimeSpans(), "all kept as they were stored")
        }
    }

    @Test
    fun `a store from before spans is searched by reading all of it until they are kept, once, then by them`() {
        MailStore(file).use { store ->
            store.fill(Random(7))
            store.execForTest("MATCH (m:Message) SET m.timeSpan = null")
            store.execForTest("MATCH (a:Attachment) SET a.timeSpan = null")
            store.execForTest("MATCH (k:TimeSpansKept) DETACH DELETE k")
        }
        lateinit var before: Map<Narrow, List<MailSearch.Found>>
        MailStore(file).use { store ->
            store.assertAsScanned()
            before = store.searches()
            // Stopped part way, it is searched as before; the rest is kept at the next start.
            var batches = 0
            assertEquals(80, store.keepTimeSpans(batch = 40) { batches++ == 3 })
            store.assertAsScanned()
        }
        MailStore(file).use { store ->
            // Some stored meanwhile are kept as they are stored.
            assertTrue(store.keepTimeSpans(batch = 40) > 100)
            store.assertAsScanned()
            assertEquals(before, store.searches())
            assertEquals(0, store.keepTimeSpans())
        }
        MailStore(file).use { store -> store.assertAsScanned() }
    }

    @Test
    fun `what is in Sent between two times is the same read by spans, and in a store from before them (#179)`() {
        fun message(id: String, at: Long, vararg labels: String) = Mapping.parse(acct, GmailMessage(id, "t-$id", labels.toList(), null, at, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "Tess <tess@example.org>", "cc" to "bo@example.org", "subject" to "Plans", "message-id" to "<$id@example.com>")))
        val wanted = listOf("s2", "s1").map { MailStore.SentMessage(Ids.message(acct, it), "Plans", listOf("tess@example.org", "bo@example.org")) }
        fun MailStore.found() = sentBetween(acct, now - 40 * day, now)
        MailStore(file).use { store ->
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
            store.saveFetched(acct, listOf(
                message("early", now - 40 * day - 1, "SENT"), message("s1", now - 40 * day, "SENT"), message("s2", now - 1, "SENT", "INBOX"), message("late", now, "SENT"),
                message("draft", now - day, "SENT", "DRAFT"), message("inbox", now - day, "INBOX"),
            ))
            assertEquals(wanted, store.found())
            store.execForTest("MATCH (m:Message) SET m.timeSpan = null")
            store.execForTest("MATCH (k:TimeSpansKept) DETACH DELETE k")
        }
        MailStore(file).use { store -> assertEquals(wanted, store.found()) }
    }

    @Test
    fun `mail stored, stored again and signed out of while spans are kept is found by them after`() {
        val r = Random(23)
        MailStore(file).use { store ->
            store.fill(r)
            for (label in listOf("Message", "Attachment")) store.execForTest("MATCH (n:$label) SET n.timeSpan = null")
            store.execForTest("MATCH (k:TimeSpansKept) DETACH DELETE k")
        }
        MailStore(file).use { store ->
            var batches = 0
            store.keepTimeSpans(batch = 20) {
                // New mail, and some of the ids already read, now of another time.
                if (batches++ in 1..4) for (i in 0 until 12) store.mail("m${i * 10 + (batches % 2) * 200}", both[i % 2], now - r.nextLong(900) * day, r)
                if (batches == 8) store.removeAccount(work)
                false
            }
            assertEquals(listOf(acct), store.accounts().map { it.id })
            store.assertAsScanned()
            assertEquals(0, store.keepTimeSpans(), "none left without its own")
        }
    }

    @Test
    fun `mail a Mail from before spans stored meanwhile is given its own at the next start`() {
        MailStore(file).use { store -> store.fill(Random(11), 60) }
        MailStore(file).use { store ->
            // As it stores them: none, or what it was before the message's time changed.
            store.execForTest("MATCH (m:Message {id: '${Ids.message(acct, "m10")}'}) SET m.timeSpan = null")
            store.execForTest("MATCH (m:Message {id: '${Ids.message(work, "m11")}'}) SET m.timeSpan = 3")
            store.execForTest("MATCH (a:Attachment {messageId: '${Ids.message(acct, "m10")}'}) SET a.timeSpan = null")
            val files = store.attachmentsOf(listOf(Ids.message(acct, "m10"))).values.sumOf { it.size }
            assertEquals(2 + files, store.keepTimeSpans())
            store.assertAsScanned()
        }
    }
}
