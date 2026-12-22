package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * List pages read from the listings kept for each place (#359) give what reading every thread of the place gave, to
 * the row: the same threads, in the same order (ties on time by id), page after page, and the same counts, through
 * relabels, moves, stars, deletes and splits, for threads listed in several places at once, in two accounts.
 */
class ListPagesTest {
    private val dir: Path = Files.createTempDirectory("list-pages")
    private val a1 = Ids.account("me@example.com")
    private val a2 = Ids.account("work@example.org")
    private val accounts = listOf(a1, a2)

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    private val labelSets = listOf(
        listOf("INBOX"), listOf("INBOX", "UNREAD"), listOf("INBOX", "STARRED"), listOf("INBOX", "CATEGORY_PROMOTIONS"),
        listOf("INBOX", "CATEGORY_UPDATES"), listOf("SENT"), listOf("SENT", "INBOX"), listOf("DRAFT"), listOf("TRASH"),
        listOf("SPAM"), listOf(), listOf("STARRED"), listOf("IMPORTANT"), listOf("SENT", "STARRED"),
    )

    /** A mailbox of [n] messages per account, a third threads of one and the rest in [threads] threads, over about three years, many at the same few times. */
    private fun fill(store: MailStore, rnd: Random, n: Int = 400, threads: Int = 150) {
        val ties = List(6) { 1_700_000_000_000L + rnd.nextLong(0, 3L * 365 * 86_400_000) }
        for (a in accounts) {
            store.saveAccount(AccountNode(id = a, provider = "gmail", email = Ids.emailOf(a)))
            store.saveFetched(a, (0 until n).map { i ->
                val at = if (rnd.nextInt(4) == 0) ties[rnd.nextInt(ties.size)] else 1_700_000_000_000L + rnd.nextLong(0, 3L * 365 * 86_400_000)
                Mapping.parse(a, GmailMessage(
                    "m$i", if (rnd.nextInt(3) == 0) "s$i" else "t${rnd.nextInt(threads)}", labelSets[rnd.nextInt(labelSets.size)], "snippet $i", at, 100,
                    if (rnd.nextInt(5) == 0) "multipart/mixed" else "text/plain",
                    mapOf("from" to "P${i % 7} <p${i % 7}@example.net>", "subject" to "Subject ${i % 40}", "message-id" to "<$a-m$i@x>"),
                ))
            })
        }
    }

    /** Relabels, moves, deletes and splits, at random. */
    private fun churn(store: MailStore, rnd: Random) {
        for (a in accounts) {
            val ids = store.rowsForTest("MATCH (m:Message {account: \$a}) RETURN {id: m.id}", mapOf("a" to a)).map { it["id"] as String }.sorted()
            if (ids.isEmpty()) continue
            store.setLabels(a, (0 until 25).associate { ids[rnd.nextInt(ids.size)] to labelSets[rnd.nextInt(labelSets.size)].toSet() })
            store.moveMessages(a, (0 until 5).associate { ids[rnd.nextInt(ids.size)].let { it to ("moved-$it" to labelSets[rnd.nextInt(labelSets.size)].toSet()) } })
            store.deleteMessages((0 until 8).map { ids[rnd.nextInt(ids.size)] }.toSet())
            // A later message of a thread moved to a conversation of its own, as Move to a new conversation does.
            for (id in (0 until 4).map { ids[rnd.nextInt(ids.size)] }) runCatching { store.splitOff(id) }
        }
    }

    /** Every page of every place, by both reads, and the counts, the same. */
    private fun assertSame(store: MailStore, why: String) {
        for (a in accounts) for (place in Place.entries) {
            val scanned = store.threadsScanned(a, place, 10_000, null)
            assertEquals(scanned, store.threads(a, place, 10_000, null), "$why: $a $place, all at once")
            for (limit in listOf(2, 7, 40)) {
                var cursor: PageCursor? = null
                val paged = ArrayList<ThreadNode>()
                while (true) {
                    val page = store.threads(a, place, limit, cursor)
                    assertEquals(store.threadsScanned(a, place, limit, cursor), page, "$why: $a $place, $limit after $cursor")
                    paged += page
                    if (page.size < limit) break
                    cursor = page.last().let { PageCursor(it.lastAt!!, it.id) }
                }
                assertEquals(scanned, paged, "$why: $a $place by pages of $limit")
            }
            // And from a time, as a jump down the list asks (every row of that time after it).
            for (t in scanned.map { it.lastAt!! }.distinct().take(12)) {
                assertEquals(store.threadsScanned(a, place, 5, PageCursor.before(t)), store.threads(a, place, 5, PageCursor.before(t)), "$why: $a $place before $t")
                assertEquals(store.placeCountToScanned(a, place, t), store.placeCountTo(a, place, t), "$why: $a $place count to $t")
            }
            assertEquals(store.placeCountScanned(a, place), store.placeCount(a, place), "$why: $a $place count")
            assertEquals(store.placeCountToScanned(a, place, 0), store.placeCountTo(a, place, 0), "$why: $a $place count to 0")
        }
    }

    @Test
    fun `pages and counts from the listings are those of every thread read, through changes of every kind`() {
        val rnd = Random(359)
        MailStore(dir.resolve("mail.db")).use { store ->
            fill(store, rnd)
            // The mailbox is varied: ties on time, threads in several places at once, every place listing some.
            val threads = store.rowsForTest("MATCH (t:Thread) WHERE t.mailbox IS NOT NULL RETURN properties(t)")
            assertTrue(threads.groupBy { it["account"] to it["lastAt"] }.values.any { it.size > 3 }, "ties on time")
            assertTrue(threads.any { it["mailbox"] == "inbox" && it["inSent"] == true && it["flagged"] == true }, "a thread in the Inbox, Sent and Flagged")
            for (place in Place.entries) assertTrue(accounts.all { store.placeCount(it, place) > 0 }, "$place lists some")
            assertSame(store, "filled")
            repeat(4) { round ->
                churn(store, rnd)
                assertSame(store, "after round $round of changes")
            }
            // Everything of one account gone: its listings too; the other's stand.
            store.removeAccount(a2)
            assertTrue(store.rowsForTest("MATCH (l:Listing {account: \$a}) RETURN {id: l.id}", mapOf("a" to a2)).isEmpty())
            assertTrue(store.rowsForTest("MATCH (s:ListingSpan {account: \$a}) RETURN {id: s.id}", mapOf("a" to a2)).isEmpty())
            assertSame(store, "after signing out of one")
        }
    }

    /** Each span's count is how many listings it holds, and the listings are exactly those the summaries make. */
    private fun assertCounted(store: MailStore, why: String) {
        val listings = store.rowsForTest("MATCH (l:Listing) RETURN properties(l)")
        val held = listings.groupBy { Listings.SpanKey(it["account"] as String, it["place"] as String, (it["span"] as Number).toLong()).id }.mapValues { it.value.size.toLong() }
        val counted = store.rowsForTest("MATCH (s:ListingSpan) RETURN properties(s)").associate { it["id"] as String to (it["n"] as Number).toLong() }
        assertEquals(held, counted, "$why: counts")
        val wanted = store.rowsForTest("MATCH (t:Thread) RETURN {id: t.id}").map { it["id"] as String }
            .let(store::threadsById).flatMap(Listings::of).map { it.id }.sorted()
        assertEquals(wanted, listings.map { it["id"] as String }.sorted(), "$why: listings")
    }

    @Test
    fun `what a Mail from before listings changed in a store that keeps them is listed again at the next start, and a count gone wrong counted again`() {
        val file = dir.resolve("mail.db")
        var inbox = emptyList<ThreadNode>()
        MailStore(file).use { store ->
            fill(store, Random(11), n = 200, threads = 60)
            assertEquals(0, store.keepListings(), "nothing to list again")
            // As an older Mail leaves it: threads changed, made and deleted, and their listings and counts left as they were.
            inbox = store.threadsScanned(a1, Place.INBOX, 10_000, null)
            assertTrue(inbox.size >= 4)
            store.execForTest("MATCH (t:Thread {id: \$id}) SET t.lastAt = t.lastAt + 1", mapOf("id" to inbox[0].id)) // a reply, the same span
            store.execForTest("MATCH (t:Thread {id: \$id}) SET t.lastAt = 1600000000000", mapOf("id" to inbox[1].id)) // another span
            store.execForTest("MATCH (t:Thread {id: \$id}) SET t.mailbox = 'archive'", mapOf("id" to inbox[2].id)) // archived
            store.execForTest("MATCH (m:Message {threadId: \$id}) DETACH DELETE m", mapOf("id" to inbox[3].id)) // deleted
            store.execForTest("MATCH (t:Thread {id: \$id}) DETACH DELETE t", mapOf("id" to inbox[3].id))
            store.execForTest(
                "CREATE (t:Thread {id: \$id, account: \$a, providerId: 'new', mailbox: 'inbox', lastAt: 1700000000001, flagged: true, inSent: false, inDrafts: false, hasAttachments: false, unread: true, messageCount: 1})",
                mapOf("id" to "$a1:t:new", "a" to a1),
            ) // new mail
            // And a count gone wrong: one too many, and a span with listings and no count.
            store.execForTest("MATCH (s:ListingSpan {account: \$a, place: 'archive'}) WITH s LIMIT 1 SET s.n = s.n + 1", mapOf("a" to a2))
            store.execForTest("MATCH (s:ListingSpan {account: \$a, place: 'sent'}) WITH s LIMIT 1 DETACH DELETE s", mapOf("a" to a2))
        }
        MailStore(file).use { store ->
            val told = HashSet<String>()
            store.changes.listen { kind, ids -> if (kind == Changes.Kind.MAIL) told += ids }
            assertTrue(store.keepListings() >= 5, "listed again")
            // The window's lists, read before the check, are told to read again: else a thread listed nowhere stays so in them.
            assertTrue(told.containsAll(listOf(inbox[0].id, inbox[1].id, inbox[2].id, inbox[3].id, "$a1:t:new")), "told: $told")
            assertCounted(store, "after an older Mail")
            assertSame(store, "after an older Mail")
            assertEquals(0, store.keepListings(), "nothing more")
        }
    }

    @Test
    fun `a span's count is how many listings it holds, and a span with none has no count`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            fill(store, Random(7))
            churn(store, Random(8))
            assertCounted(store, "churned")
        }
    }

    @Test
    fun `a store from before listings pages as before, then has them made once, even with mail changing meanwhile`() {
        val file = dir.resolve("mail.db")
        val rnd = Random(1)
        MailStore(file).use { store ->
            fill(store, rnd)
            // As an older Mail left it: no listings, nor the note that they are kept.
            for (label in listOf("Listing", "ListingSpan", "ListingsKept")) store.execForTest("MATCH (n:$label) DETACH DELETE n")
        }
        MailStore(file).use { store ->
            assertEquals(0, store.rowsForTest("MATCH (l:Listing) RETURN {id: l.id}").size)
            // Read from the threads till then, so the same.
            assertSame(store, "before listings")
            // Stopped after two batches, mail changing between them: the next start goes on.
            var batches = 0
            store.keepListings(batch = 40) { batches++ == 2 }
            churn(store, rnd)
        }
        MailStore(file).use { store ->
            assertEquals(0, store.rowsForTest("MATCH (k:ListingsKept) RETURN {id: k.id}").size, "not done yet")
            var batches = 0
            val looked = store.keepListings(batch = 40) { batches++ == 3 && run { churn(store, rnd); false } }
            assertTrue(looked > 0)
            assertSame(store, "listed, mail changed part way")
            assertEquals(0, store.keepListings(), "once")
        }
        MailStore(file).use { store ->
            assertEquals(0, store.keepListings(), "kept, after a restart too")
            assertSame(store, "reopened")
        }
    }

    @Test
    fun `a new store keeps listings from the first`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            assertEquals(0, store.keepListings())
            fill(store, Random(3), n = 60, threads = 20)
            assertFalse(store.rowsForTest("MATCH (l:Listing) RETURN {id: l.id}").isEmpty())
            assertSame(store, "new")
        }
    }
}
