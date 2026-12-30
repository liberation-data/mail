package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.Did
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.ThreadChanger
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.QuietMoved
import org.liberationdata.mail.store.QuietRule
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Gmail changed as the rules over Quiet say (#428), against a made-up Gmail that keeps labels as it would. */
class QuietAtGmailTest {
    private val dir = Files.createTempDirectory("quiet-at-gmail-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val file = dir.resolve(QuietMoved.FILE)
    private var moved = QuietMoved(file)
    private val a = Ids.account("me@example.com")
    private val shop = QuietRule("r1", "news@shop.example", gmail = true)
    private var rules = listOf<QuietRule>()
    private var clock = 0L

    /** Gmail: each message's labels, by Mail's id. */
    private val gmail = HashMap<String, Set<String>>()
    private val asked = mutableListOf<String>()
    /** What Gmail does instead of a change of this thread. */
    private val refuse = HashMap<String, () -> Unit>()

    /** What [org.liberationdata.mail.gmail.ThreadChanges] does of a move to Primary, and its undo. */
    private val changer = object : ThreadChanger {
        override fun apply(threadId: String, change: ThreadChange, deadline: Long?, did: (Did) -> Unit) {
            assertEquals(ThreadChange(quiet = "none"), change)
            asked += "move ${threadId.substringAfterLast(':')}"
            for (m in store.messagesOf(listOf(threadId))) {
                val has = gmail.getValue(m.id)
                val (add, remove) = setOf("CATEGORY_PERSONAL") - has to has.filterTo(HashSet()) { it.startsWith("CATEGORY_") && it != "CATEGORY_PERSONAL" }
                if (add.isNotEmpty() || remove.isNotEmpty()) did(Did(m.id, m.providerId, add, remove))
                refuse[threadId]?.invoke()
                gmail[m.id] = has + add - remove
            }
            store.setLabels(a, gmail.filterKeys { id -> store.messagesOf(listOf(threadId)).any { it.id == id } })
        }

        override fun undo(did: List<Did>, deadline: Long?) {
            asked += "undo ${did.joinToString(",") { it.providerId }}"
            for (d in did) gmail[d.message] = gmail.getValue(d.message) + d.removed - d.added
            store.setLabels(a, gmail.filterKeys { id -> did.any { it.message == id } })
        }
    }

    private fun worker() = QuietAtGmail(store, a, changer, moved, clock = { clock })
    private fun pass() = worker().pass {}

    init {
        store.saveAccount(AccountNode(id = a, provider = "gmail", email = "me@example.com"))
        store.quietRules = { rules }
        mail("m1", "t1", "news@shop.example", "Sale", "INBOX", "CATEGORY_PROMOTIONS")
        mail("m2", "t2", "news@shop.example", "Receipt", "INBOX", "CATEGORY_UPDATES", "UNREAD")
        mail("m3", "t3", "bob@example.org", "List", "INBOX", "CATEGORY_FORUMS")
    }

    @AfterTest
    fun close() = store.close()

    private fun mail(id: String, thread: String, from: String, subject: String, vararg labels: String) {
        val m = Mapping.parse(a, GmailMessage(id, thread, labels.toList(), "hi", 1_700_000_000_000L + id.drop(1).toLong(), 100, "text/plain", mapOf("from" to from, "to" to "me@example.com", "subject" to subject, "message-id" to "<$id@x>")))
        gmail[Ids.message(a, id)] = labels.toSet()
        store.saveFetched(a, listOf(m))
    }

    private fun set(vararg next: QuietRule) {
        val was = rules
        rules = next.toList()
        store.applyQuietRules(was)
    }

    private fun labels(id: String) = gmail.getValue(Ids.message(a, id))
    private fun counts() = QuietCounts(store, moved).now(listOf(a), rules)
    private fun change(vararg next: QuietRule) = QuietCounts(store, moved).change(listOf(a), rules, next.toList())
    private fun quiet() = store.threads(a, Place.QUIET, 50, null).map { it.providerId }.sorted()

    @Test
    fun `what a rule keeps goes to Primary in Gmail, and back as it was once the rule goes, after a restart too`() {
        val before = HashMap(gmail)
        assertEquals(QuietCounts.Change(2, 0), change(shop))
        set(shop)
        assertEquals(QuietCounts.All(mapOf("r1" to QuietCounts.Of(2, 2)), 0), counts())
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_PERSONAL"), labels("m1"))
        assertEquals(setOf("INBOX", "CATEGORY_PERSONAL", "UNREAD"), labels("m2"))
        assertEquals(before[Ids.message(a, "m3")], labels("m3"))
        // Still the rule's, though no category says so now.
        assertEquals(QuietCounts.All(mapOf("r1" to QuietCounts.Of(2, 0)), 0), counts())
        assertEquals(QuietCounts.Change(0, 2), change())
        assertEquals(QuietCounts.Change(0, 0), change(shop))
        // Nothing more to do.
        pass()
        assertEquals(listOf("move t1", "move t2"), asked.sorted())
        set()
        assertEquals(QuietCounts.All(emptyMap(), 2), counts())
        moved = QuietMoved(file)
        pass()
        assertEquals<Map<String, Set<String>>>(before, gmail)
        assertEquals(listOf("t1", "t2", "t3"), quiet())
        assertEquals(emptyList(), QuietMoved(file).all())
        assertEquals(QuietCounts.All(emptyMap(), 0), counts())
    }

    @Test
    fun `a rule from before they changed Gmail leaves it alone until it is saved so`() {
        set(shop.copy(gmail = false))
        pass()
        assertEquals(emptyList(), asked)
        assertEquals(QuietCounts.All(mapOf("r1" to QuietCounts.Of(2, 0)), 0), counts())
        assertEquals(QuietCounts.Change(2, 0), change(shop))
        set(shop)
        pass()
        assertEquals(2, asked.size)
    }

    @Test
    fun `a rule narrowed puts back only what it no longer keeps`() {
        set(shop)
        pass()
        val narrow = shop.copy(subject = "receipt")
        assertEquals(QuietCounts.Change(0, 1), change(narrow))
        set(narrow)
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), labels("m1"))
        assertEquals(setOf("INBOX", "CATEGORY_PERSONAL", "UNREAD"), labels("m2"))
        assertEquals(listOf("t1", "t3"), quiet())
    }

    @Test
    fun `mail to come is moved, and one the person files elsewhere in Gmail stays there`() {
        set(shop)
        pass()
        mail("m4", "t4", "news@shop.example", "New", "INBOX", "CATEGORY_PROMOTIONS")
        // Moved back by hand, on a phone say, and the sync has heard.
        gmail[Ids.message(a, "m1")] = setOf("INBOX", "CATEGORY_SOCIAL")
        store.setLabels(a, mapOf(Ids.message(a, "m1") to setOf("INBOX", "CATEGORY_SOCIAL")))
        asked.clear()
        pass()
        assertEquals(listOf("move t4"), asked)
        assertEquals(QuietCounts.Of(3, 0), counts().byRule["r1"])
        set()
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_SOCIAL"), labels("m1"))
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), labels("m4"))
        assertEquals(emptyList(), moved.all())
    }

    @Test
    fun `archived since, it goes back to its category and stays archived`() {
        set(shop)
        pass()
        gmail[Ids.message(a, "m1")] = setOf("CATEGORY_PERSONAL")
        store.setLabels(a, mapOf(Ids.message(a, "m1") to setOf("CATEGORY_PERSONAL")))
        assertEquals(1, counts().byRule["r1"]?.keeps)
        set()
        pass()
        assertEquals(setOf("CATEGORY_PROMOTIONS"), labels("m1"))
    }

    @Test
    fun `one Gmail won't change waits its turn, and the rest go on`() {
        set(shop)
        refuse[Ids.thread(a, "t1")] = { throw ChangeFailedException("no") }
        val w = worker()
        w.pass {}
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), labels("m1"))
        assertTrue("CATEGORY_PERSONAL" in labels("m2"))
        assertEquals(QuietCounts.Of(2, 1), counts().byRule["r1"])
        refuse.clear()
        clock += PutOff.MOST_MILLIS
        w.pass {}
        assertTrue("CATEGORY_PERSONAL" in labels("m1"))
        assertEquals(QuietCounts.Of(2, 0), counts().byRule["r1"])
    }

    @Test
    fun `an answer lost, what may have been done is put back all the same`() {
        set(shop)
        refuse[Ids.thread(a, "t1")] = { throw IOException("gone") }
        assertFailsWith<IOException> { pass() }
        // Gmail had taken it.
        gmail[Ids.message(a, "m1")] = setOf("INBOX", "CATEGORY_PERSONAL")
        store.setLabels(a, mapOf(Ids.message(a, "m1") to setOf("INBOX", "CATEGORY_PERSONAL")))
        refuse.clear()
        moved = QuietMoved(file)
        set()
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), labels("m1"))
    }

    @Test
    fun `a rule taken away while it works moves nothing more`() {
        set(shop)
        var rests = 0
        // Before the pass, and before each conversation.
        worker().pass { if (++rests == 3) set() }
        assertEquals(1, asked.size)
        pass()
        assertEquals(listOf("t1", "t2", "t3"), quiet())
    }

    @Test
    fun `works each time it is woken, whatever went wrong before, until it is stopped`() {
        val passes = java.util.concurrent.LinkedBlockingQueue<Int>()
        val w = worker()
        var n = 0
        val t = Thread.ofPlatform().start {
            runCatching { w.run { passes += ++n; if (n == 1) throw IOException("away"); if (n == 3) throw SyncStoppedException() } }
        }
        for (i in 1..3) {
            w.wake()
            assertEquals(i, passes.poll(10, TimeUnit.SECONDS))
        }
        t.join(10_000)
        assertTrue(!t.isAlive)
    }

    @Test
    fun `a line cut short is passed over, and the rest kept`() {
        set(shop)
        pass()
        val all = moved.all()
        Files.writeString(file, Files.readString(file) + "{\"account\":\"x")
        assertEquals(all, QuietMoved(file).all())
        assertTrue(Files.readString(file).endsWith("}\n"))
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }
}
