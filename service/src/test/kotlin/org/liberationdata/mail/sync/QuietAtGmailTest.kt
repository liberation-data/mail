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
    /** The messages Gmail won't have put back. */
    private val refuseUndo = HashSet<String>()

    /** What Gmail holds after a change can't be read back: the store isn't told. */
    private var deaf = false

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
            if (deaf) return
            store.setLabels(a, gmail.filterKeys { id -> store.messagesOf(listOf(threadId)).any { it.id == id } })
        }

        override fun undo(did: List<Did>, deadline: Long?) {
            asked += "undo ${did.joinToString(",") { it.providerId }}"
            if (did.any { it.providerId in refuseUndo }) throw ChangeFailedException("no")
            for (d in did) if (d.stillPrimary(gmail.getValue(d.message))) gmail[d.message] = gmail.getValue(d.message) + d.removed - d.added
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

    private fun mail(id: String, thread: String, from: String, subject: String, vararg labels: String, answers: String? = null) {
        val m = Mapping.parse(a, GmailMessage(id, thread, labels.toList(), "hi", 1_700_000_000_000L + id.drop(1).toLong(), 100, "text/plain", mapOf("from" to from, "to" to "me@example.com", "subject" to subject, "message-id" to "<$id@x>") + (answers?.let { mapOf("in-reply-to" to "<$it@x>", "references" to "<$it@x>") } ?: emptyMap())))
        gmail[Ids.message(a, id)] = labels.toSet()
        store.saveFetched(a, listOf(m))
    }

    private fun set(vararg next: QuietRule) {
        val was = rules
        rules = next.toList()
        store.applyQuietRules(was)
    }

    /** Filed so by the person in Gmail, and the sync has heard. */
    private fun filed(id: String, vararg labels: String) {
        gmail[Ids.message(a, id)] = labels.toSet()
        store.setLabels(a, mapOf(Ids.message(a, id) to labels.toSet()))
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
    fun `threads shown as one conversation are counted once, and each is moved`() {
        mail("m4", "t4", "news@shop.example", "Re: Sale", "INBOX", "CATEGORY_PROMOTIONS", answers = "m1")
        assertEquals(1, store.conversationsOf(listOf(Ids.thread(a, "t1"), Ids.thread(a, "t4"))).values.toSet().size)
        assertEquals(QuietCounts.Change(2, 0), change(shop))
        set(shop)
        assertEquals(QuietCounts.Of(2, 2), counts().byRule["r1"])
        pass()
        assertEquals(3, asked.size)
        assertEquals(QuietCounts.Of(2, 0), counts().byRule["r1"])
        assertEquals(QuietCounts.Change(0, 2), change())
        set()
        assertEquals(2, counts().back)
    }

    @Test
    fun `moved for one rule and then for another, the first one gone leaves it where the second keeps it`() {
        val bank = QuietRule("r2", "mail@bank.example", gmail = true)
        set(shop)
        pass()
        // The person files it otherwise, and then mail comes that the other rule keeps.
        filed("m1", "INBOX", "CATEGORY_FORUMS")
        mail("m5", "t1", "mail@bank.example", "Statement", "INBOX", "CATEGORY_UPDATES")
        set(shop, bank)
        pass()
        asked.clear()
        assertEquals(QuietCounts.Change(0, 1), change(bank))
        set(bank)
        pass()
        assertEquals(listOf("undo m2"), asked)
        assertEquals(setOf("INBOX", "CATEGORY_PERSONAL"), labels("m1"))
        set()
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_FORUMS"), labels("m1"))
        assertEquals(setOf("INBOX", "CATEGORY_UPDATES"), labels("m5"))
        assertEquals(emptyList(), QuietMoved(file).all())
    }

    @Test
    fun `put back only halfway and the rule made again, it is moved again`() {
        mail("m4", "t1", "news@shop.example", "Sale", "INBOX", "CATEGORY_PROMOTIONS")
        set(shop)
        pass()
        // Gmail takes one of its two messages back, and refuses the other.
        refuseUndo += "m1"
        set()
        pass()
        filed("m4", "INBOX", "CATEGORY_PROMOTIONS")
        refuseUndo.clear()
        moved = QuietMoved(file)
        set(shop)
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_PERSONAL"), labels("m4"))
        set()
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), labels("m1"))
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), labels("m4"))
    }

    @Test
    fun `what Gmail moved before Mail had heard of it goes back once it has, though the rule went before`() {
        // Gmail had m9 in the thread as it was moved for m1, which was in Primary already.
        filed("m1", "INBOX", "CATEGORY_PERSONAL")
        moved.note(a, Ids.thread(a, "t1"), Ids.message(a, "m1"), Did(Ids.message(a, "m9"), "m9", setOf("CATEGORY_PERSONAL"), setOf("CATEGORY_SOCIAL")))
        moved.done(a, Ids.thread(a, "t1"), Ids.message(a, "m1"))
        pass()
        assertEquals(emptyList(), asked)
        mail("m9", "t1", "news@shop.example", "Sale", "INBOX", "CATEGORY_PERSONAL")
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_SOCIAL"), labels("m9"))
        assertEquals(emptyList(), QuietMoved(file).all())
    }

    @Test
    fun `signed out of, what was noted of the account goes, from the file too, and no other's`() {
        set(shop)
        pass()
        moved.note("gmail:bo@example.org", "gmail:bo@example.org:t:1", "x", Did("x", "x", setOf("CATEGORY_PERSONAL")))
        moved.keepOnly(setOf(a, "gmail:bo@example.org"))
        assertEquals(3, QuietMoved(file).all().size)
        moved.keepOnly(setOf("gmail:bo@example.org"))
        assertEquals(1, moved.all().size)
        assertTrue("me@example.com" !in Files.readString(file))
        assertEquals(moved.all(), QuietMoved(file).all())
    }

    @Test
    fun `what was moved in one account is not another's to put back, nor to count`() {
        val b = Ids.account("bo@example.org")
        store.saveAccount(AccountNode(id = b, provider = "gmail", email = "bo@example.org"))
        set(shop)
        pass()
        asked.clear()
        assertEquals(QuietCounts.Change(0, 0), QuietCounts(store, moved).change(listOf(b), rules, emptyList()))
        set()
        QuietAtGmail(store, b, changer, moved, clock = { clock }).pass {}
        assertEquals(emptyList(), asked)
        assertEquals(2, moved.all().size)
    }

    @Test
    fun `a rule from before they changed Gmail leaves it alone until it is saved so`() {
        set(shop.copy(gmail = false))
        pass()
        assertEquals(emptyList(), asked)
        assertEquals(QuietCounts.All(mapOf("r1" to QuietCounts.Of(2, 0)), 0), counts())
        // Both are in the Inbox here already, by it; one that it keeps and one that it doesn't are told apart.
        assertEquals(QuietCounts.Change(2, 0, kept = 2), change(shop))
        set(shop.copy(subject = "receipt", gmail = false))
        assertEquals(QuietCounts.Change(2, 0, kept = 1), change(shop))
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
    fun `an answer lost and the store not told either, Gmail is asked before the move is forgotten`() {
        set(shop)
        refuse[Ids.thread(a, "t1")] = { throw IOException("gone") }
        assertFailsWith<IOException> { pass() }
        gmail[Ids.message(a, "m1")] = setOf("INBOX", "CATEGORY_PERSONAL")
        refuse.clear()
        set()
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), labels("m1"))
        assertEquals(emptyList(), moved.all())
    }

    @Test
    fun `an answer lost and the sync has heard it was moved, one the person then moves back stays there`() {
        set(shop)
        refuse[Ids.thread(a, "t1")] = { throw IOException("gone") }
        assertFailsWith<IOException> { pass() }
        refuse.clear()
        filed("m1", "INBOX", "CATEGORY_PERSONAL")
        pass()
        filed("m1", "INBOX", "CATEGORY_PROMOTIONS")
        asked.clear()
        pass()
        assertEquals(emptyList(), asked)
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), labels("m1"))
        assertEquals(QuietCounts.Of(2, 0), counts().byRule["r1"])
    }

    @Test
    fun `one Gmail never changes is asked for less and less often, though there is nothing else to do`() {
        set(shop.copy(subject = "sale"))
        refuse[Ids.thread(a, "t1")] = { throw ChangeFailedException("no") }
        val w = worker()
        // An hour's rounds of the sync.
        repeat(30) {
            w.pass {}
            clock += 120_000
        }
        assertTrue(asked.size in 2..7, "${asked.size}")
    }

    @Test
    fun `those Gmail never changes, however many, don't keep the rest from being moved or put back`() {
        val other = QuietRule("r2", "@other.example", gmail = true)
        set(shop, other)
        for (n in 10..10 + PutOff.DOWN) mail("m$n", "t$n", "x@other.example", "Sale", "INBOX", "CATEGORY_PROMOTIONS")
        pass()
        // Put back first, and refused each time.
        for (n in 10..10 + PutOff.DOWN) refuseUndo += "m$n"
        set(shop)
        mail("m4", "t4", "news@shop.example", "New", "INBOX", "CATEGORY_PROMOTIONS")
        val w = worker()
        repeat(10) {
            w.pass {}
            clock += 120_000
        }
        assertEquals(setOf("INBOX", "CATEGORY_PERSONAL"), labels("m4"))
    }

    @Test
    fun `moved and the store not told, the rule removed before the next sync, it goes back all the same`() {
        val before = HashMap(gmail)
        set(shop)
        deaf = true
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_PERSONAL"), labels("m1"))
        assertTrue(moved.all().all { it.done })
        deaf = false
        set()
        pass()
        assertEquals<Map<String, Set<String>>>(before, gmail)
        assertEquals(emptyList(), moved.all())
    }

    @Test
    fun `in a new store, mail listed and its headers not here yet says nothing of the rule, so nothing goes back`() {
        set(shop)
        pass()
        val notes = moved.all()
        store.removeAccount(a)
        store.saveAccount(AccountNode(id = a, provider = "gmail", email = "me@example.com"))
        store.saveStubs(a, listOf("m1" to "t1", "m2" to "t2").map { (m, t) -> org.liberationdata.mail.store.MessageNode(id = Ids.message(a, m), account = a, providerId = m, threadId = Ids.thread(a, t)) })
        asked.clear()
        pass()
        assertEquals(emptyList(), asked)
        assertEquals(notes, moved.all())
        // Nor is it said that any does, once some of a conversation's headers are here.
        moved.note(a, Ids.thread(a, "t1"), Ids.message(a, "m1"), Did(Ids.message(a, "m5"), "m5", setOf("CATEGORY_PERSONAL")))
        mail("m5", "t1", "bob@example.org", "Re: Sale", "CATEGORY_PERSONAL")
        assertEquals(0, counts().back)
        // With no rule left, any goes back, whoever it is from.
        assertEquals(1, change().back)
        rules = emptyList()
        assertEquals(1, counts().back)
    }

    @Test
    fun `what a rule of Mail's alone keeps, and another moves in Gmail, waits for that other`() {
        val old = QuietRule("r0", "@shop.example")
        set(old, shop)
        assertEquals(QuietCounts.All(mapOf("r0" to QuietCounts.Of(2, 0), "r1" to QuietCounts.Of(0, 2)), 0), counts())
        pass()
        assertEquals(QuietCounts.All(mapOf("r0" to QuietCounts.Of(2, 0)), 0), counts())
    }

    @Test
    fun `notes the disk won't have removed stay, so that a rule made next doesn't take them for its own`() {
        set(shop)
        pass()
        // A folder with something in it can't be written over.
        Files.delete(file)
        Files.createDirectories(file.resolve("x"))
        assertFailsWith<java.io.UncheckedIOException> { moved.keepOnly(emptySet()) }
        assertEquals(2, moved.all().size)
    }

    @Test
    fun `a conversation moved twice goes back as it was before the second, the last first`() {
        set(shop)
        pass()
        filed("m1", "INBOX", "CATEGORY_SOCIAL")
        mail("m4", "t1", "news@shop.example", "More", "INBOX", "CATEGORY_PROMOTIONS")
        // Moved before, but for another message: it is still to go.
        assertEquals(QuietCounts.Of(2, 1), counts().byRule["r1"])
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_PERSONAL"), labels("m1"))
        assertEquals(QuietCounts.Of(2, 0), counts().byRule["r1"])
        set()
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_SOCIAL"), labels("m1"))
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), labels("m4"))
    }

    @Test
    fun `filed otherwise between a refused try and the next, it goes back as it was at the last`() {
        set(shop)
        refuse[Ids.thread(a, "t1")] = { throw ChangeFailedException("no") }
        pass()
        refuse.clear()
        filed("m1", "INBOX", "CATEGORY_UPDATES")
        pass()
        set()
        moved = QuietMoved(file)
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_UPDATES"), labels("m1"))
    }

    @Test
    fun `what the person filed elsewhere since isn't counted as going back`() {
        set(shop)
        pass()
        filed("m1", "INBOX", "CATEGORY_SOCIAL")
        assertEquals(QuietCounts.Change(0, 1), change())
        set()
        assertEquals(1, counts().back)
    }

    @Test
    fun `rules the disk doesn't give are not none, so nothing goes back`() {
        set(shop)
        pass()
        asked.clear()
        // The store sorts by none meanwhile.
        rules = emptyList()
        assertFailsWith<IOException> { QuietAtGmail(store, a, changer, moved, rules = { throw IOException("no disk") }, clock = { clock }).pass {} }
        assertEquals(emptyList(), asked)
        assertEquals(2, moved.all().size)
    }

    @Test
    fun `with Gmail down it stops trying, however many conversations a rule keeps in Mail alone`() {
        val old = QuietRule("r0", "old@shop.example")
        for (n in 10..29) mail("m$n", "t$n", if (n % 2 == 0) "news@shop.example" else "old@shop.example", "Sale", "INBOX", "CATEGORY_PROMOTIONS")
        set(old, shop)
        for (n in 1..29) refuse[Ids.thread(a, "t$n")] = { throw ChangeFailedException("no") }
        pass()
        assertEquals(PutOff.DOWN, asked.size)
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
    fun `two rules taken away one after the other while it works, what the first left to the second goes back too`() {
        val bank = QuietRule("r2", "mail@bank.example", gmail = true)
        set(bank)
        mail("m4", "t4", "mail@bank.example", "Statement", "INBOX", "CATEGORY_UPDATES")
        pass()
        set(bank, shop)
        pass()
        mail("m5", "t4", "news@shop.example", "Sale", "INBOX", "CATEGORY_PROMOTIONS")
        pass()
        // The newest is deleted: the bank's says where the conversation is shown.
        filed("m5", "TRASH", "CATEGORY_PERSONAL")
        set(bank)
        var rests = 0
        // As it waits to put the second conversation back, the first being left to the bank's rule.
        worker().pass { if (++rests == 3) set() }
        pass()
        assertEquals(setOf("INBOX", "CATEGORY_UPDATES"), labels("m4"))
        assertEquals(setOf("TRASH", "CATEGORY_PROMOTIONS"), labels("m5"))
        assertEquals(emptyList(), moved.all())
    }

    @Test
    fun `a rule taken away and made again while the sync works puts nothing back, nor moves what the person moved back`() {
        set(shop)
        pass()
        filed("m1", "INBOX", "CATEGORY_PROMOTIONS")
        val notes = moved.all()
        set()
        asked.clear()
        var rests = 0
        // Undone, and done again, as it waits to put the first back.
        worker().pass { if (++rests == 2) set(shop) }
        assertEquals(emptyList(), asked)
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), labels("m1"))
        assertEquals(notes, moved.all())
    }

    @Test
    fun `a conversation split here since it was moved is counted as the two it is, and not moved again for the same message`() {
        mail("m4", "t1", "news@shop.example", "More", "INBOX", "CATEGORY_PROMOTIONS")
        set(shop.copy(subject = "more"))
        pass()
        assertEquals(listOf("move t1"), asked)
        assertTrue(store.splitOff(Ids.message(a, "m4")) is MailStore.SplitResult.Done)
        assertEquals(QuietCounts.Change(0, 2), change())
        // The person moves it back in Gmail: it stays there.
        filed("m4", "INBOX", "CATEGORY_PROMOTIONS")
        assertEquals(QuietCounts.Of(1, 0), counts().byRule["r1"])
        asked.clear()
        pass()
        assertEquals(emptyList(), asked)
        assertEquals(QuietCounts.Change(0, 1), change())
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
        // Cut short as this Mail wrote it (a full disk): the next line is one of its own. And a byte that is no text.
        val again = QuietMoved(file).also { it.all() }
        Files.write(file, "{\"account\":\"x".toByteArray() + 0xC3.toByte(), java.nio.file.StandardOpenOption.APPEND)
        again.done(a, "t9", "m9")
        assertEquals(again.all(), QuietMoved(file).all())
        assertEquals(all.size + 1, again.all().size)
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }
}
