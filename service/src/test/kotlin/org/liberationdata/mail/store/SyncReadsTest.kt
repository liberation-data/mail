package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ParsedMessage
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The sync's own reads kept as mail is stored (#362, [Reads]) say what the reads of every message said: what the content
 * fetch takes next and in what order, which messages wait for their threading headers and how many, the DMARC domains,
 * and how threads from headers differ from Gmail's. Each is compared with the read of every message ([MailStore.unbodiedScanned]
 * and the others) on a varied store, after each kind of write, on a store from before them once kept, and after a Mail
 * from before them has changed the mail.
 */
class SyncReadsTest {
    private val dir: Path = Files.createTempDirectory("sync-reads")
    private val gmail = Ids.account("me@example.com")
    private val imap = Ids.account("me@imap.example", "imap")
    private val accounts = listOf(gmail, imap)

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    private fun open() = MailStore(dir.resolve("mail.db")).also { s ->
        if (s.accounts().isEmpty()) {
            s.saveAccount(AccountNode(id = gmail, provider = "gmail", email = "me@example.com"))
            s.saveAccount(AccountNode(id = imap, provider = "imap", email = "me@imap.example"))
        }
    }

    /** Every read, kept and from every message, the same: each list in its order. */
    private fun MailStore.agrees(step: String) {
        for (a in accounts) {
            for (n in listOf(1, 3, 7, 20, 1000)) {
                assertEquals(unbodiedScanned(a, n).map { it.id }, unbodied(a, n).map { it.id }, "$step: unbodied($a, $n)")
                assertEquals(threadingUnreadScanned(a, n).map { it.id }, threadingUnread(a, n).map { it.id }, "$step: threadingUnread($a, $n)")
            }
            assertEquals(threadingUnreadCountScanned(a), threadingUnreadCount(a), "$step: threadingUnreadCount($a)")
            assertEquals(dmarcDomainsScanned(a).sorted(), dmarcDomains(a).sorted(), "$step: dmarcDomains($a)")
            assertEquals(threadingComparisonScanned(a), threadingComparison(a), "$step: threadingComparison($a)")
        }
    }

    private val rnd = Random(362)
    private var made = 0

    /**
     * [n] messages of [account] in a few threads: times with ties (one time, two senders), drafts that answer something
     * and whose answer isn't read, threading headers that link a thread's mail or don't (and that join two threads), a
     * DMARC pass from a handful of domains, mail in Spam and the Trash.
     */
    private fun mail(account: String, n: Int, threads: Int = 12): List<ParsedMessage> = (0 until n).map {
        val i = made++
        val t = "t${rnd.nextInt(threads)}"
        val labels = buildList {
            add(listOf("INBOX", "SENT", "DRAFT", "SPAM", "TRASH", "INBOX").random(rnd))
            if (rnd.nextBoolean()) add("UNREAD")
        }
        val headers = buildMap {
            put("from", "P${rnd.nextInt(4)} <p${rnd.nextInt(4)}@example.org>")
            put("to", "me@example.com")
            put("subject", "Subject ${rnd.nextInt(5)}")
            if (rnd.nextInt(10) > 0) put("message-id", "<m$i@x>")
            val earlier = rnd.nextInt(maxOf(1, i))
            when (rnd.nextInt(4)) {
                0 -> { put("in-reply-to", "<m$earlier@x>"); put("references", "<m$earlier@x>") }
                1 -> put("references", "<m${rnd.nextInt(maxOf(1, i))}@x> <m$earlier@x>")
                else -> {}
            }
        }
        // Times in a few hundred days, many alike: ties across senders.
        val at = 1_700_000_000_000L + rnd.nextInt(300) * 86_400_000L / 3 + (if (rnd.nextInt(5) == 0) 0 else rnd.nextInt(1000).toLong())
        val p = Mapping.parse(account, GmailMessage("m$i", t, labels, "snippet $i", at, 100, "text/plain", headers))
        val domain = if (rnd.nextInt(3) == 0) "brand${rnd.nextInt(6)}.example" else null
        // Some stored as before Mail read their threading headers; a draft whose answer isn't kept.
        val node = when (rnd.nextInt(6)) {
            0 -> p.node.copy(idsRead = null, dmarcDomain = domain)
            1 -> p.node.copy(answersId = null, dmarcDomain = domain)
            else -> p.node.copy(dmarcDomain = domain)
        }
        p.copy(node = node)
    }

    private fun MailStore.content(ids: List<String>) = saveContent(messages(ids).map { m ->
        MailStore.Content(m.id, m.threadId, BodyNode(m.id, m.threadId, m.account, m.at ?: 0, m.subject, "from", "text ${m.id}", true, null), emptyList())
    })

    private fun MailStore.ids(account: String) = rowsForTest("MATCH (m:Message {account: \$a}) RETURN {i: m.id}", mapOf("a" to account)).map { it["i"] as String }.sorted()

    /** Every kind of write the store makes to its mail, each followed by the reads compared. */
    private fun MailStore.writes() {
        for (a in accounts) saveStubs(a, (0 until 30).map { MessageNode(id = Ids.message(a, "s$it"), account = a, providerId = "s$it", threadId = Ids.thread(a, "t${it % 5}"), listOrder = it.toLong()) })
        agrees("stubs")
        markUnfetchable(messages(listOf(Ids.message(gmail, "s1"), Ids.message(gmail, "s2"))).ifEmpty { listOf(MessageNode(id = Ids.message(gmail, "s1"), account = gmail, providerId = "s1", threadId = Ids.thread(gmail, "t1"))) })
        agrees("unfetchable")
        for (a in accounts) repeat(4) { saveFetched(a, mail(a, 60)) }
        agrees("fetched")
        // The store is as varied as asked: ties in what the content fetch takes, drafts waiting on their answer, threads
        // joined and unlinked, domains.
        for (a in accounts) {
            assertTrue(unbodiedScanned(a, 1000).zipWithNext().any { (x, y) -> x.at == y.at && x.fromEmail != y.fromEmail }, "ties")
            assertTrue(threadingUnreadScanned(a, 1000).any { it.idsRead == true }, "a draft whose answer isn't read")
            assertTrue(threadingComparisonScanned(a).let { it.joined > 0 && it.unlinked > 0 }, "${threadingComparisonScanned(a)}")
            assertTrue(dmarcDomainsScanned(a).size > 2)
        }
        // A message with no time: first of what the content fetch takes, as an `ORDER BY m.at DESC` puts it.
        val timeless = ids(gmail).first()
        execForTest("MATCH (m:Message {id: \$id}) SET m.at = null", mapOf("id" to timeless))
        setLabels(gmail, mapOf(timeless to setOf("INBOX")))
        agrees("no time")
        for (a in accounts) content(ids(a).shuffled(rnd).take(70))
        agrees("bodies")
        markBodyless(ids(gmail).shuffled(rnd).take(15))
        agrees("bodyless")
        forgetHtml(ids(gmail).shuffled(rnd).take(10))
        agrees("html forgotten")
        retryBodyless(gmail)
        agrees("bodyless retried")
        for (a in accounts) setLabels(a, ids(a).shuffled(rnd).take(40).associateWith { setOf(listOf("INBOX", "DRAFT", "TRASH", "SPAM").random(rnd)) })
        agrees("labels")
        for (a in accounts) {
            val unread = threadingUnreadScanned(a, 1000)
            saveThreading(unread.take(unread.size / 2).map { it.copy(idsRead = true, answersId = it.answersId.orEmpty(), references = listOf("<m${rnd.nextInt(made)}@x>")) })
        }
        agrees("threading headers read")
        // A split off and undone: its threads' conversations worked out again.
        val split = messages(ids(gmail)).first { it.fetched == true && it.messageId != null }
        splitOff(split.id)
        agrees("split")
        rejoin(split.id)
        agrees("rejoined")
        joinStoredConversations(gmail)
        joinStoredSubjects(imap)
        agrees("stored conversations joined")
        // Deleted: some whole threads, so a domain's last mail and a thread's goes.
        for (a in accounts) deleteMessages(ids(a).shuffled(rnd).take(90))
        agrees("deleted")
        for (a in accounts) saveFetched(a, mail(a, 40, threads = 30))
        agrees("more fetched")
    }

    @Test
    fun `the kept reads say what every message says, through every kind of write`() {
        open().use { store ->
            assertTrue(store.readsAreKept)
            store.writes()
            // Each start's check finds nothing to do on a store whose reads Mail kept.
            assertEquals(0, store.keepReads())
            store.agrees("checked")
        }
    }

    @Test
    fun `a store from before the kept reads has them made once, stopped part way or not, and they say what every message says`() {
        open().use { store -> store.writes() }
        // As a Mail from before them left it: no flags, no thread reads or sums, no marker; and a thread summarised
        // before summaries had inSent.
        open().use { store ->
            store.execForTest("MATCH (m:Message) SET m.unbodiedSpan = null, m.threadingUnread = null")
            store.execForTest("MATCH (t:Thread) SET t.inConversation = null")
            for (label in listOf("ThreadReads", "AccountReads", "DmarcDomain", "UnbodiedSpan", "ReadsKept")) store.execForTest("MATCH (n:$label) DETACH DELETE n")
            store.execForTest("MATCH (t:Thread {account: \$a}) WHERE t.mailbox IS NOT NULL SET t.inSent = null", mapOf("a" to imap))
        }
        open().use { store ->
            assertFalse(store.readsAreKept)
            // Till they are kept, each read reads every message, as before; and the start summarises old threads again.
            store.agrees("before")
            assertTrue(store.resummarise(imap) > 0)
            store.execForTest("MATCH (t:Thread {account: \$a}) WHERE t.mailbox IS NOT NULL SET t.inSent = null", mapOf("a" to imap))
            // Stopped after its first batch: not kept, and the reads still right.
            var asked = 0
            assertEquals(5, store.keepReads(batch = 5) { asked++ > 0 })
            assertFalse(store.readsAreKept)
            store.agrees("part way")
            store.saveFetched(gmail, mail(gmail, 30))
            store.agrees("part way, more mail")
            assertTrue(store.keepReads(batch = 7) > 0)
            assertTrue(store.readsAreKept)
            store.agrees("kept")
            assertEquals(0, store.rowsForTest("MATCH (t:Thread) WHERE t.mailbox IS NOT NULL AND t.inSent IS NULL RETURN {i: t.id}").size, "summarised again on the way")
            assertEquals(0, store.resummarise(imap))
            store.writes()
        }
        open().use { store ->
            assertTrue(store.readsAreKept)
            store.agrees("opened again")
            assertEquals(0, store.keepReads())
        }
    }

    @Test
    fun `each start's check puts right what a Mail from before them changed, and tells it`() {
        open().use { store ->
            store.writes()
            // A Mail from before the kept reads, run on the store meanwhile: it changes mail and leaves the reads.
            store.readsUnkeptForTest = true
            store.saveFetched(gmail, mail(gmail, 40))
            store.content(store.ids(gmail).takeLast(20))
            store.deleteMessages(store.ids(imap).take(30))
            store.setLabels(imap, store.ids(imap).take(20).associateWith { setOf("DRAFT") })
            store.execForTest("MATCH (t:Thread {account: \$a}) WHERE t.mailbox IS NOT NULL SET t.inSent = null", mapOf("a" to gmail))
            store.readsUnkeptForTest = false
            assertTrue(accounts.any { a ->
                store.unbodied(a, 1000).map { it.id } != store.unbodiedScanned(a, 1000).map { it.id } ||
                    store.dmarcDomains(a).sorted() != store.dmarcDomainsScanned(a).sorted() ||
                    store.threadingComparison(a) != store.threadingComparisonScanned(a)
            }, "the reads say otherwise till the check")
            val told = HashSet<String>()
            val n = store.changes.listen { kind, ids -> if (kind == Changes.Kind.MAIL) told += ids }.use { store.keepReads() }
            assertTrue(n > 0)
            assertTrue(told.isNotEmpty())
            store.agrees("checked")
            assertEquals(0, store.rowsForTest("MATCH (t:Thread) WHERE t.mailbox IS NOT NULL AND t.inSent IS NULL RETURN {i: t.id}").size)
            // The spans that wait for nothing any more are dropped; what is kept is found right next time.
            val spans = store.rowsForTest("MATCH (s:UnbodiedSpan {account: \$a}) RETURN {s: s.span}", mapOf("a" to gmail)).map { (it["s"] as Number).toLong() }.toSet()
            val waiting = store.unbodiedScanned(gmail, 100_000).map { it.at?.let(Listings::spanOf) ?: Reads.TIMELESS }.toSet()
            assertEquals(waiting, spans)
            assertEquals(0, store.keepReads())
        }
    }

    @Test
    fun `each start's check puts right every kind of write a Mail from before them makes`() {
        open().use { store ->
            store.writes()
            store.readsUnkeptForTest = true
            // Threading headers read, bodies refused, forgotten and retried, a message listed in another thread.
            val unread = store.threadingUnreadScanned(gmail, 1000)
            store.saveThreading(unread.take(5).map { it.copy(idsRead = true, answersId = it.answersId.orEmpty(), references = listOf("<m0@x>")) })
            store.markBodyless(store.ids(imap).take(5))
            store.forgetHtml(store.ids(gmail).take(5))
            store.retryBodyless(gmail)
            val moving = store.messages(store.ids(gmail)).first { it.fetched == true }
            store.saveStubs(gmail, listOf(moving.copy(threadId = Ids.thread(gmail, "elsewhere"))))
            // Conversations as a Mail from before writes them: joined without inConversation, and forgotten with it left.
            val counted = store.rowsForTest("MATCH (r:ThreadReads {account: \$a}) WHERE r.headersRead = true RETURN {i: r.id}", mapOf("a" to gmail)).map { it["i"] as String }.toSet()
            val alone = store.rowsForTest("MATCH (t:Thread {account: \$a}) WHERE t.conversation IS NULL RETURN {i: t.id}", mapOf("a" to gmail)).map { it["i"] as String }.filter { it in counted }
            store.execForTest("MATCH (t:Thread {id: \$t}) SET t.conversation = \$c", mapOf("t" to alone[0], "c" to alone[1]))
            val joined = store.rowsForTest("MATCH (t:Thread {account: \$a, inConversation: true}) RETURN {i: t.id}", mapOf("a" to gmail)).map { it["i"] as String }
            store.execForTest("MATCH (t:Thread {id: \$t}) SET t.conversation = null", mapOf("t" to joined.first { it != alone[0] }))
            // Signed out and in again: its mail gone and fetched again, its reads (which a Mail from before doesn't know) left.
            for (label in listOf("Message", "Thread", "Body", "Label")) store.execForTest("MATCH (n:$label) WHERE n.account = \$a DETACH DELETE n", mapOf("a" to imap))
            store.saveFetched(imap, mail(imap, 50))
            store.readsUnkeptForTest = false
            // Till the check, the reads may say otherwise, but none fails.
            for (a in accounts) store.threadingComparison(a)
            assertTrue(store.keepReads() > 0)
            store.agrees("checked")
            assertEquals(0, store.keepReads())
        }
    }

    @Test
    fun `till the check, the content fetch is never given a message whose body a Mail from before them stored or gave up`() {
        open().use { store ->
            store.writes()
            // Flagged still, as the content fetch skips each such message unstored, it would be given them again and again.
            store.readsUnkeptForTest = true
            for (a in accounts) {
                val newest = store.unbodiedScanned(a, 15).map { it.id }
                store.content(newest.take(10))
                store.markBodyless(newest.drop(10))
            }
            store.readsUnkeptForTest = false
            for (a in accounts) for (n in listOf(1, 3, 20, 1000)) {
                assertEquals(store.unbodiedScanned(a, n).map { it.id }, store.unbodied(a, n).map { it.id }, "unbodied($a, $n)")
            }
        }
    }

    @Test
    fun `till the check, the threading catch-up is never given or counts a message whose headers a Mail from before them read`() {
        open().use { store ->
            store.writes()
            // Flagged still, each would be read from the server again, and counted as left, keeping the comparison waiting.
            store.readsUnkeptForTest = true
            for (a in accounts) {
                val unread = store.threadingUnreadScanned(a, 1000)
                assertTrue(unread.size > 2)
                store.saveThreading(unread.take(unread.size / 2).map { it.copy(idsRead = true, answersId = it.answersId.orEmpty()) })
                store.markUnfetchable(unread.drop(unread.size / 2).take(1))
            }
            store.readsUnkeptForTest = false
            for (a in accounts) {
                for (n in listOf(1, 3, 20, 1000)) assertEquals(store.threadingUnreadScanned(a, n).map { it.id }, store.threadingUnread(a, n).map { it.id }, "threadingUnread($a, $n)")
                assertEquals(store.threadingUnreadCountScanned(a), store.threadingUnreadCount(a), "threadingUnreadCount($a)")
            }
        }
    }

    @Test
    fun `a message the provider puts in another thread takes its reads along, listed or fetched there`() {
        open().use { store ->
            store.writes()
            // Fetched mail, each alone in its thread with headers read and a domain, then listed in another thread.
            fun alone(id: String, t: String) = Mapping.parse(gmail, GmailMessage(id, t, listOf("INBOX"), null, 1_700_000_000_000L, 100, "text/plain",
                mapOf("from" to "A <a@example.org>", "message-id" to "<$id@moved>"))).let { it.copy(node = it.node.copy(dmarcDomain = "moved-$id.example")) }
            store.saveFetched(gmail, listOf(alone("mv1", "tmv1"), alone("mv2", "tmv2")))
            store.agrees("to be moved")
            store.saveStubs(gmail, listOf(MessageNode(id = Ids.message(gmail, "mv1"), account = gmail, providerId = "mv1", threadId = Ids.thread(gmail, "tmv1b"), listOrder = 1)))
            store.agrees("listed in another thread")
            store.saveFetched(gmail, listOf(alone("mv2", "tmv2b")))
            store.agrees("fetched in another thread")
            assertEquals(0, store.keepReads())
        }
    }

    @Test
    fun `a sign-out leaves nothing of the account's reads`() {
        open().use { store ->
            store.writes()
            store.removeAccount(imap)
            for (label in listOf("ThreadReads", "AccountReads", "DmarcDomain", "UnbodiedSpan")) {
                assertEquals(0, store.rowsForTest("MATCH (n:$label {account: \$a}) RETURN {i: n.id}", mapOf("a" to imap)).size, label)
                assertNotEquals(0, store.rowsForTest("MATCH (n:$label {account: \$a}) RETURN {i: n.id}", mapOf("a" to gmail)).size, label)
            }
        }
    }
}
