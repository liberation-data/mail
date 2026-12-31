package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What keeps mail in the Inbox though it is filed for Quiet (#428): the rules, their file and the store sorted by them. */
class QuietRulesTest {
    private val dir: Path = Files.createTempDirectory("quiet-rules-test")
    private val file = dir.resolve(QuietRules.FILE)
    private val ada = QuietRule("r1", "ada@example.org", madeAt = 5)
    private val shop = QuietRule("r2", "@shop.example", "receipt")
    private val a = Ids.account("me@example.com")

    @Test
    fun `an address is one sender, a domain everyone at it and under it`() {
        assertTrue(ada.keeps("Ada@Example.org", null))
        assertFalse(ada.keeps("bob@example.org", null))
        assertFalse(ada.keeps("xada@example.org", null))
        assertFalse(ada.keeps(null, "Hello"))
        val all = shop.copy(subject = "")
        for (e in listOf("news@shop.example", "a@mail.shop.example")) assertTrue(all.keeps(e, null), e)
        for (e in listOf("a@myshop.example", "a@shop.example.org", "shop.example@example.org")) assertFalse(all.keeps(e, null), e)
    }

    @Test
    fun `its words each begin a word of the subject, whatever their case and accents`() {
        for (s in listOf("Your receipt", "RECEIPTS, order 5", "Re:receipt")) assertTrue(shop.keeps("a@shop.example", s), s)
        for (s in listOf("Sale!", "Unreceipted", "", null)) assertFalse(shop.keeps("a@shop.example", s), "$s")
        val two = shop.copy(subject = "Café, order")
        assertTrue(two.keeps("a@shop.example", "Orders at the cafe"))
        assertFalse(two.keeps("a@shop.example", "Orders"))
    }

    @Test
    fun `kept for the next start, and not over another window's change`() {
        val rules = QuietRules(file)
        assertEquals(QuietRuleList(), rules.get())
        val kept = QuietRuleList(1, listOf(ada, shop))
        assertEquals(kept, rules.put(0, listOf(ada.copy(from = " Ada@example.org "), shop.copy(subject = " receipt "))))
        assertEquals(kept, QuietRules(file).get())
        assertEquals(null, rules.put(0, emptyList()))
        assertEquals(kept, rules.get())
        // Which model suggested one is kept with it.
        val suggested = QuietRuleList(2, listOf(ada.copy(suggestedBy = "Gemma 4 E4B")))
        assertEquals(suggested, rules.put(1, suggested.rules))
        assertEquals(suggested, QuietRules(file).get())
        dir.toFile().deleteRecursively()
        assertFailsWith<UncheckedIOException> { rules.put(2, emptyList()) }
        assertEquals(suggested, rules.get())
    }

    @Test
    fun `one from nobody, with marks for words, too long, twice, or too many are refused`() {
        val rules = QuietRules(null)
        val bad = listOf(
            listOf(ada.copy(id = "")), listOf(ada.copy(id = "x".repeat(QuietRules.LONGEST_ID + 1))), listOf(ada.copy(from = "")), listOf(ada.copy(from = "ada")), listOf(ada.copy(from = "@")),
            listOf(ada.copy(from = "@com")), listOf(ada.copy(from = "a@b@example.org")), listOf(ada.copy(subject = "!?")), listOf(ada.copy(subject = "x".repeat(QuietRules.LONGEST_SUBJECT + 1))),
            listOf(ada.copy(suggestedBy = "x".repeat(QuietRules.LONGEST_MODEL + 1))),
            listOf(ada, ada), List(QuietRules.MOST + 1) { ada.copy(id = "$it") },
        )
        for (b in bad) assertFailsWith<IllegalArgumentException>("$b".take(80)) { rules.put(0, b) }
        assertEquals(QuietRuleList(), rules.get())
        // A sender's address as written, matched so: one with a mark that doesn't show is kept, as it was before #776.
        for (from in listOf("ad\u200ba@example.org", "\u201cada@example.org\u201d")) assertEquals(1, QuietRules(null).put(0, listOf(ada.copy(from = from)))?.rev, from)
        // A letter outside Java's first 65,536 is a word all the same, as the window has it.
        assertEquals(1, rules.put(0, listOf(ada.copy(subject = "\uD842\uDFB7")))?.rev)
    }

    @Test
    fun `mail being stored by the rules before a change is sorted by the change too`() = MailStore(dir.resolve("race.db")).use { store ->
        store.saveAccount(AccountNode(id = a, provider = "gmail", email = "me@example.com"))
        val reading = CountDownLatch(1)
        val changed = CountDownLatch(1)
        // The sync has read the rules, and is kept in its write until they are changed.
        store.quietRules = { emptyList<QuietRule>().also { reading.countDown(); changed.await() } }
        val sync = Thread.ofPlatform().start { store.saveFetched(a, listOf(mail("m1", "t1", "ada@example.org", "Accounts", "INBOX", "CATEGORY_UPDATES"))) }
        reading.await()
        store.quietRules = { listOf(ada) }
        // Let go once the sorting waits for it, or were it not to, after it.
        store.arriving = { if (Thread.currentThread() != sync) changed.countDown() }
        store.applyQuietRules()
        changed.countDown()
        sync.join()
        assertEquals(mapOf(Place.INBOX to listOf("t1"), Place.QUIET to emptyList()), store.places())
    }

    private fun mail(id: String, thread: String, from: String, subject: String, vararg labels: String, at: Long = 1_700_000_000_000L + id.drop(1).toLong()) = Mapping.parse(
        a, GmailMessage(id, thread, labels.toList(), "hi", at, 100, "text/plain", mapOf("from" to from, "to" to "me@example.com", "subject" to subject, "message-id" to "<$id@x>")),
    )

    private fun MailStore.places() = listOf(Place.INBOX, Place.QUIET).associateWith { p -> threads(a, p, 50, null).map { it.providerId }.sorted() }

    @Test
    fun `the store sorts by them, mail to come too, and back once one goes`() = MailStore(dir.resolve("mail.db")).use { store ->
        store.saveAccount(AccountNode(id = a, provider = "gmail", email = "me@example.com"))
        val rules = QuietRules(null)
        store.quietRules = { rules.get().rules }
        store.saveFetched(a, listOf(
            mail("m1", "t1", "Ada <ada@example.org>", "Accounts", "INBOX", "CATEGORY_UPDATES"),
            mail("m2", "t2", "a@shop.example", "Your receipt", "INBOX", "CATEGORY_PROMOTIONS"),
            mail("m3", "t3", "a@shop.example", "Sale", "INBOX", "CATEGORY_PROMOTIONS"),
            mail("m4", "t4", "bob@example.org", "Lunch", "INBOX"),
            // The newest message in the Inbox says, not one before it.
            mail("m5", "t5", "ada@example.org", "List", "INBOX", "CATEGORY_FORUMS"), mail("m6", "t5", "cleo@example.org", "Re: List", "INBOX", "CATEGORY_FORUMS"),
            mail("m7", "t7", "ada@example.org", "Old", "CATEGORY_UPDATES"),
        ))
        assertEquals(mapOf(Place.INBOX to listOf("t4"), Place.QUIET to listOf("t1", "t2", "t3", "t5")), store.places())
        assertEquals(emptyList(), store.correspondents(a).first.filter { it.email == "ada@example.org" })

        rules.put(0, listOf(ada, shop))
        val told = HashSet<String>()
        val mail = HashSet<String>()
        store.changes.listen { kind, ids -> told += ids; if (kind == Changes.Kind.MAIL) mail += ids }
        assertEquals(2, store.applyQuietRules(emptyList()))
        // The archived one too, and the one a later message keeps in Quiet: its sender's mail is counted now.
        assertEquals(listOf("t1", "t2", "t5", "t7").map { Ids.thread(a, it) }.toSet(), told)
        // Told as mail only where they moved: a window loads each it is told of, and a sender may have thousands archived.
        assertEquals(listOf("t1", "t2").map { Ids.thread(a, it) }.toSet(), mail)
        assertEquals(mapOf(Place.INBOX to listOf("t1", "t2", "t4"), Place.QUIET to listOf("t3", "t5")), store.places())
        assertEquals(mapOf("r1" to 1, "r2" to 1), store.keptIn(a).values.groupingBy { it }.eachCount())
        assertEquals(0, store.applyQuietRules(), "nothing left to move")
        // Suggested in Compose: heard from, though filed for Quiet. Three times: the archived one too.
        assertEquals(listOf(3), store.correspondents(a).first.filter { it.email == "ada@example.org" }.groupBy { it.email }.map { (_, h) -> h.sumOf { it.count } })

        store.saveFetched(a, listOf(mail("m8", "t8", "ada@example.org", "New", "INBOX", "CATEGORY_UPDATES")))
        assertTrue("t8" in store.places().getValue(Place.INBOX))
        assertEquals(2, store.keptIn(a).values.count { it == "r1" })
        // Archived, it is no longer one of those kept.
        store.setLabels(a, mapOf(Ids.message(a, "m8") to setOf("CATEGORY_UPDATES")))
        assertEquals(1, store.keptIn(a).values.count { it == "r1" })

        rules.put(1, listOf(shop))
        assertEquals(1, store.applyQuietRules(listOf(ada, shop)))
        assertEquals(emptyList(), store.correspondents(a).first.filter { it.email == "ada@example.org" })
        assertEquals(0, store.keepPeople(), "what is kept is what its mail says")
        assertEquals(mapOf(Place.INBOX to listOf("t2", "t4"), Place.QUIET to listOf("t1", "t3", "t5")), store.places())
        rules.put(2, emptyList())
        assertEquals(1, store.applyQuietRules())
        assertEquals(listOf("t1", "t2", "t3", "t5"), store.places()[Place.QUIET])
    }
}
