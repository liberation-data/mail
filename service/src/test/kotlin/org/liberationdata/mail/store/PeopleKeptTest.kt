package org.liberationdata.mail.store

import org.liberationdata.mail.contacts.ContactBook
import org.liberationdata.mail.contacts.ContactSource
import org.liberationdata.mail.contacts.MailContacts
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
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
 * Who the mail is from and to, kept as mail is stored (#360), is what reading every message gave: the same people, by
 * the same names, with the same counts and times, so Compose suggests the same people in the same order. Checked on a
 * seeded mailbox in two accounts, through relabels, moves, deletes, splits, mail fetched again under other names and new
 * mail; for a store from before them (made once, stopped part way); and for one a Mail from before them changed.
 */
class PeopleKeptTest {
    private val dir: Path = Files.createTempDirectory("people-kept")
    private val a1 = Ids.account("me@example.com")
    private val a2 = Ids.account("work@example.org", "imap")
    private val accounts = listOf(a1, a2)

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    private val labelSets = listOf(
        listOf("INBOX"), listOf("INBOX", "UNREAD"), listOf("INBOX", "STARRED"), listOf("INBOX", "CATEGORY_PROMOTIONS"),
        listOf("INBOX", "CATEGORY_UPDATES"), listOf("CATEGORY_SOCIAL"), listOf("SENT"), listOf("SENT", "INBOX"), listOf("DRAFT"),
        listOf("SENT", "DRAFT"), listOf("TRASH"), listOf("SPAM"), listOf("SENT", "SPAM"), listOf(), listOf("IMPORTANT"), listOf("SENT", "TRASH"),
    )
    private val names = listOf("Pat %d", "P. %d", "Patricia %d", null)
    private val seq = AtomicInteger()

    private fun address(rnd: Random, pool: String) = "$pool${rnd.nextInt(14)}@example.net".let { if (rnd.nextInt(30) == 0) it.uppercase() else it }

    /** Someone by one of their names, or none; [written] ones are also from among those who never write. */
    private fun someone(rnd: Random, written: Boolean = false): String {
        val a = address(rnd, if (written && rnd.nextInt(3) == 0) "q" else "p")
        return names[rnd.nextInt(names.size)]?.format(a.substring(1).substringBefore('@').toIntOrNull() ?: 0)?.let { "$it <$a>" } ?: a
    }

    /** [n] messages of [a], in [threads] threads or threads of their own, many at the same few times. */
    private fun messages(a: String, rnd: Random, n: Int, threads: Int, ties: List<Long>): List<org.liberationdata.mail.gmail.ParsedMessage> = (0 until n).map {
        val i = seq.incrementAndGet()
        val labels = labelSets[rnd.nextInt(labelSets.size)]
        val mine = "SENT" in labels || "DRAFT" in labels || rnd.nextInt(20) == 0
        val at = if (rnd.nextInt(3) == 0) ties[rnd.nextInt(ties.size)] else 1_700_000_000_000L + rnd.nextLong(0, 3L * 365 * 86_400_000)
        val to = (0 until rnd.nextInt(4)).map { someone(rnd, written = true) } + listOfNotNull(Ids.emailOf(a).takeIf { rnd.nextInt(5) == 0 })
        val cc = (0 until rnd.nextInt(3)).map { someone(rnd, written = true) } + to.take(if (rnd.nextInt(6) == 0) 1 else 0)
        Mapping.parse(a, GmailMessage(
            "m$i", if (rnd.nextInt(3) == 0) "s$i" else "t${rnd.nextInt(threads)}", labels, "snippet $i", at, 100, "text/plain",
            buildMap {
                put("from", if (mine) "Me <${Ids.emailOf(a)}>" else someone(rnd))
                if (to.isNotEmpty()) put("to", to.joinToString(", "))
                if (cc.isNotEmpty()) put("cc", cc.joinToString(", "))
                put("subject", "Subject ${i % 30}")
                put("message-id", "<$a-m$i@x>")
            },
        ))
    }

    private val ties = List(5) { 1_700_000_000_000L + it * 86_400_000L * 97 }

    private fun fill(store: MailStore, rnd: Random, n: Int = 300, threads: Int = 110) {
        for (a in accounts) {
            store.saveAccount(AccountNode(id = a, provider = Ids.providerOf(a), email = Ids.emailOf(a)))
            store.saveFetched(a, messages(a, rnd, n, threads, ties))
        }
    }

    private fun ids(store: MailStore, a: String) =
        store.rowsForTest("MATCH (m:Message {account: \$a}) RETURN {id: m.id}", mapOf("a" to a)).map { it["id"] as String }.sorted()

    /** Relabels, moves, deletes, splits, mail fetched again by other names, and new mail, at random. */
    private fun churn(store: MailStore, rnd: Random) {
        for (a in accounts) {
            val ids = ids(store, a)
            if (ids.isEmpty()) continue
            store.setLabels(a, (0 until 25).associate { ids[rnd.nextInt(ids.size)] to labelSets[rnd.nextInt(labelSets.size)].toSet() })
            store.moveMessages(a, (0 until 5).associate { ids[rnd.nextInt(ids.size)].let { it to ("moved-$it" to labelSets[rnd.nextInt(labelSets.size)].toSet()) } })
            store.deleteMessages((0 until 10).map { ids[rnd.nextInt(ids.size)] }.toSet())
            for (id in (0 until 4).map { ids[rnd.nextInt(ids.size)] }) runCatching { store.splitOff(id) }
            // Fetched again: the same message (its id and thread), from someone by another name, to others.
            val again = (0 until 8).map { ids[rnd.nextInt(ids.size)] }.distinct().let(store::messages)
            store.saveFetched(a, again.map { m ->
                val p = messages(a, rnd, 1, 1, ties).single()
                p.copy(node = p.node.copy(id = m.id, providerId = m.providerId, threadId = m.threadId, at = m.at))
            })
            store.saveFetched(a, messages(a, rnd, 15, 110, ties))
        }
    }

    /** Both reads the same, for every account: who wrote by each name and who was written to, and the people Compose is given. */
    private fun assertSame(store: MailStore, why: String) {
        assertTrue(store.peopleAreKept, why)
        for (a in accounts) {
            val (heard, written) = store.correspondents(a)
            val from = store.heardFrom(a).map { it.copy(labels = People.labelsHeard(it.email, it.labels, store.sendersKept())) }
            val whole = from.filter { People.heardCounts(it.labels) }
            fun byName(h: List<MailStore.Heard>) = h.groupBy { it.email to it.name }.mapValues { (_, v) -> v.sumOf { it.count } to v.maxOf { it.last } }
            val (w, h) = byName(whole) to byName(heard)
            assertEquals(emptyMap(), (w.keys + h.keys).filter { w[it] != h[it] }.associateWith { w[it] to h[it] }, "$why: $a heard, every message's against kept")
            val ww = store.writtenTo(a).sortedBy { it.email }
            assertEquals(emptyList<MailStore.WrittenTo>() to emptyList(), (ww - written.toSet()) to (written - ww.toSet()), "$why: $a written to, every message's against kept")
            assertEquals(ww, written)
            assertEquals(
                MailContacts.contactsOf(from.sortedWith(compareBy<MailStore.Heard> { it.email }.thenBy(nullsFirst()) { it.name }), store.writtenTo(a).sortedBy { it.email }),
                MailContacts.contactsOf(heard, written),
                "$why: $a people",
            )
        }
        // And each correspondent is the sum of its threads' people.
        val sums = HashMap<String, Pair<String, People.Delta>>()
        for (p in store.rowsForTest("MATCH (p:ThreadPeople) RETURN properties(p)")) {
            val account = p["account"] as String
            for (e in People.decode(p["heard"] as String)) sums.getOrPut(People.idOf(account, e.email)) { e.email to People.Delta() }.second.heardNow += e
            for (e in People.decode(p["written"] as String)) sums.getOrPut(People.idOf(account, e.email)) { e.email to People.Delta() }.second.writtenNow += e
        }
        val wanted = sums.mapNotNull { (id, v) -> People.whole(id, id.substringBefore('|'), v.first, v.second.heardNow, v.second.writtenNow) }.sortedBy { it.id }
        val kept = store.rowsForTest("MATCH (c:Correspondent) RETURN properties(c)").map {
            CorrespondentNode(it["id"] as String, it["account"] as String, it["email"] as String, it["heard"] as String, (it["written"] as Number).toLong(), (it["writtenLast"] as Number?)?.toLong())
        }.sortedBy { it.id }
        assertEquals(wanted, kept, "$why: correspondents are their threads' sums")
    }

    @Test
    fun `whom a rule keeps in the Inbox is counted from as rules come and go, though filed for Quiet (#428)`() {
        val rnd = Random(428)
        MailStore(dir.resolve("mail.db")).use { store ->
            var rules = emptyList<QuietRule>()
            store.quietRules = { rules }
            fill(store, rnd)
            var moved = false
            repeat(6) { round ->
                val was = rules
                val senders = accounts.flatMap { store.heardFrom(it) }.filter { h -> quietOf(h.labels.toSet()) != null }.map { it.email }.distinct().sorted()
                rules = if (round == 5) emptyList() else senders.shuffled(rnd).take(1 + rnd.nextInt(3)).map { QuietRule("$round-$it", it) } + was.filter { rnd.nextBoolean() }
                val before = accounts.map { store.correspondents(it).first }
                store.applyQuietRules(was)
                moved = moved || before != accounts.map { store.correspondents(it).first }
                assertSame(store, "rules changed, round $round")
                churn(store, rnd)
                assertSame(store, "mail changed, round $round")
            }
            assertTrue(moved, "some were counted by a rule")
            // Changed with no one told, as when Mail stopped before it was done: put right at the next start.
            rules = store.heardFrom(a1).filter { quietOf(it.labels.toSet()) != null }.map { QuietRule("r", it.email) }.take(1)
            store.keepPeople()
            assertSame(store, "checked")
        }
    }

    @Test
    fun `a sender counted again whole partway through a change of rules is counted once (#428)`() {
        val x = "x@example.net"
        fun mail(id: String, at: Long, vararg labels: String) = Mapping.parse(a1, GmailMessage(
            id, "t-$id", labels.toList(), id, at, 100, "text/plain", mapOf("from" to x, "to" to "me@example.com", "subject" to id, "message-id" to "<$id@x>"),
        ))
        MailStore(dir.resolve("mail.db")).use { store ->
            val rule = QuietRule("r", x)
            var rules = listOf(rule)
            store.quietRules = { rules }
            store.saveAccount(AccountNode(id = a1, provider = "gmail", email = "me@example.com"))
            // The newest is in the first batch: once it goes, the sender's newest left has to be read.
            store.saveFetched(a1, listOf(mail("a", 900, "INBOX", "CATEGORY_UPDATES"), mail("b", 100, "INBOX", "CATEGORY_UPDATES"), mail("c", 500, "INBOX"), mail("d", 600, "INBOX")))
            rules = emptyList()
            store.applyQuietRules(listOf(rule), batch = 1)
            assertSame(store, "the rule gone")
            // The sync has the newest go between the rule's coming and its sender's mail being counted by it.
            rules = listOf(rule)
            store.deleteMessages(setOf(Ids.message(a1, "d")))
            store.applyQuietRules(emptyList(), batch = 1)
            assertSame(store, "the rule back")
        }
    }

    @Test
    fun `a rule that comes and goes while a store from before kept people is counted leaves each counted as it then says (#428)`() {
        val file = dir.resolve("mail.db")
        val rnd = Random(29)
        MailStore(file).use { store ->
            store.peopleUnkeptForTest = true
            fill(store, rnd)
            store.execForTest("MATCH (k:PeopleKept) DETACH DELETE k", emptyMap())
        }
        MailStore(file).use { store ->
            var rules = emptyList<QuietRule>()
            store.quietRules = { rules }
            val filed = accounts.flatMap { store.heardFrom(it) }.filter { quietOf(it.labels.toSet()) != null }.map { it.email }.distinct().sorted().take(4).map { QuietRule(it, it) }
            fun change(to: List<QuietRule>) = rules.let { was -> rules = to; store.applyQuietRules(was, batch = 7) }
            var batches = 0
            store.keepPeople(batch = 30, stop = {
                when (batches++) {
                    0 -> change(filed)
                    2 -> change(filed.drop(2))
                }
                false
            })
            assertTrue(batches > 2, "changed partway")
            assertSame(store, "made as the rules changed")
        }
    }

    @Test
    fun `who the mail is from and to, kept as it is stored, is what reading every message gives, through changes of every kind`() {
        val rnd = Random(360)
        MailStore(dir.resolve("mail.db")).use { store ->
            fill(store, rnd)
            // Varied: a name by several names, one by none, mail to the same address in To and Cc, and some written to that never wrote.
            val heard = store.heardFrom(a1).filter { People.heardCounts(it.labels) }
            assertTrue(heard.groupBy { it.email }.values.any { h -> h.mapTo(HashSet()) { it.name }.size >= 3 }, "several names")
            assertTrue(heard.any { it.name == null }, "no name")
            assertTrue(store.writtenTo(a1).any { it.email !in heard.map { h -> h.email } }, "written to only")
            assertTrue(heard.groupBy { it.email }.values.any { h -> h.groupBy { it.last }.values.any { it.size > 1 } }, "ties on time")
            assertSame(store, "filled")
            repeat(4) { round ->
                churn(store, rnd)
                assertSame(store, "after round $round of changes")
            }
            // Everything of one account gone: its people too; the other's stand.
            store.removeAccount(a2)
            assertTrue(store.rowsForTest("MATCH (c:Correspondent {account: \$a}) RETURN {id: c.id}", mapOf("a" to a2)).isEmpty())
            assertTrue(store.rowsForTest("MATCH (p:ThreadPeople {account: \$a}) RETURN {id: p.id}", mapOf("a" to a2)).isEmpty())
            assertTrue(store.correspondents(a2).let { it.first.isEmpty() && it.second.isEmpty() })
            for (a in accounts) store.saveAccount(AccountNode(id = a, provider = Ids.providerOf(a), email = Ids.emailOf(a)))
            store.saveFetched(a2, messages(a2, rnd, 40, 20, ties))
            assertSame(store, "after signing out of one and in again")
        }
    }

    @Test
    fun `the newest message by a name going makes the one before it the newest, and the last by it takes the name away`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            store.saveAccount(AccountNode(id = a1, provider = "gmail", email = "me@example.com"))
            fun m(id: String, thread: String, at: Long, from: String, labels: List<String> = listOf("INBOX")) =
                Mapping.parse(a1, GmailMessage(id, thread, labels, "", at, 1, "text/plain", mapOf("from" to from, "to" to "me@example.com, Bo <bo@example.net>")))
            store.saveFetched(a1, listOf(m("1", "t1", 100, "Ada <ada@example.org>"), m("2", "t2", 300, "Ada L <ada@example.org>"), m("3", "t1", 200, "Ada <ada@example.org>")))
            store.saveFetched(a1, listOf(m("4", "t3", 400, "Me <me@example.com>", listOf("SENT")), m("5", "t4", 500, "Me <me@example.com>", listOf("SENT"))))
            fun ada() = store.correspondents(a1).first.filter { it.email == "ada@example.org" }.map { Triple(it.name, it.count, it.last) }
            fun bo() = store.correspondents(a1).second.single { it.email == "bo@example.net" }.let { it.count to it.last }
            assertEquals(listOf(Triple("Ada", 2, 200L), Triple("Ada L", 1, 300L)), ada())
            assertEquals(2 to 500L, bo())
            store.deleteMessages(listOf(Ids.message(a1, "3")))
            assertEquals(listOf(Triple("Ada", 1, 100L), Triple("Ada L", 1, 300L)), ada())
            // Into Spam: no longer heard from.
            store.setLabels(a1, mapOf(Ids.message(a1, "2") to setOf("SPAM")))
            assertEquals(listOf(Triple("Ada", 1, 100L)), ada())
            store.setLabels(a1, mapOf(Ids.message(a1, "5") to setOf("SENT", "TRASH")))
            assertEquals(2 to 500L, bo(), "sent mail in the Trash was still sent")
            store.setLabels(a1, mapOf(Ids.message(a1, "5") to setOf("DRAFT")))
            assertEquals(1 to 400L, bo())
            store.deleteMessages(listOf(Ids.message(a1, "1"), Ids.message(a1, "4")))
            assertTrue(ada().isEmpty())
            assertFalse(store.correspondents(a1).second.any { it.email == "bo@example.net" })
            assertTrue(store.rowsForTest("MATCH (c:Correspondent {id: \$id}) RETURN {id: c.id}", mapOf("id" to People.idOf(a1, "bo@example.net"))).isEmpty(), "none left of him")
            assertSame(store, "after")
        }
    }

    @Test
    fun `Compose is given the same people, ranked the same, from the people kept as from every message`() {
        val file = dir.resolve("mail.db")
        val rnd = Random(152)
        fun people(store: MailStore) = MailContacts(store).use { m -> accounts.associateWith { m.people(setOf(it)) } + ("both" to m.people(accounts.toSet())) }
        val kept = MailStore(file).use { store ->
            fill(store, rnd)
            churn(store, rnd)
            assertTrue(store.peopleAreKept)
            people(store).also { forgetPeople(store) }
        }
        MailStore(file).use { store ->
            assertFalse(store.peopleAreKept)
            val read = people(store)
            assertTrue(read.values.all { it.size > 10 })
            assertEquals(read, kept)
            // And as ranked for what is typed.
            val own = accounts.map(Ids::emailOf).toSet()
            MailContacts(store).use { m ->
                val fromEvery = ContactBook(listOf(m))
                val fromKept = ContactBook(listOf(object : ContactSource { override fun people(accounts: Set<String>) = kept.getValue("both") }))
                for (q in listOf("p", "pat", "q1", "patricia 1", "example", "p. 3")) {
                    val ranked = fromEvery.suggest(q, accounts.toSet(), own, limit = 40, now = 1_800_000_000_000L)
                    assertTrue(ranked.isNotEmpty(), q)
                    assertEquals(ranked, fromKept.suggest(q, accounts.toSet(), own, limit = 40, now = 1_800_000_000_000L), q)
                }
            }
        }
    }

    private fun forgetPeople(store: MailStore) {
        // As a store from before them: none kept, and no marker.
        for (label in listOf("ThreadPeople", "Correspondent", "PeopleKept")) store.execForTest("MATCH (n:$label) DETACH DELETE n")
    }

    @Test
    fun `a store from before kept people has them made once, stopped part way and carried on, and reads every message till then`() {
        val file = dir.resolve("mail.db")
        val rnd = Random(7)
        MailStore(file).use { store ->
            fill(store, rnd, n = 250, threads = 80)
            forgetPeople(store)
        }
        val threads = MailStore(file).use { it.rowsForTest("MATCH (t:Thread) RETURN {id: t.id}").size }
        MailStore(file).use { store ->
            assertFalse(store.peopleAreKept)
            // Read from every message till then.
            assertEquals(store.heardFrom(a1).sortedWith(compareBy<MailStore.Heard> { it.email }.thenBy(nullsFirst()) { it.name }), store.correspondents(a1).first)
            var batches = 0
            assertEquals(100, store.keepPeople(batch = 50, stop = { batches++ >= 2 }))
            assertFalse(store.peopleAreKept)
            churn(store, rnd)
        }
        MailStore(file).use { store ->
            assertFalse(store.peopleAreKept)
            // Carried on, with mail changing between its batches.
            var batches = 0
            val n = store.keepPeople(batch = 40, stop = { if (batches++ in 1..3) churn(store, rnd); false })
            assertTrue(n >= threads, "$n of $threads")
            assertSame(store, "made")
            assertEquals(0, store.keepPeople(), "once made, only checked")
        }
        MailStore(file).use { store ->
            assertTrue(store.peopleAreKept, "and kept after a restart")
            assertEquals(0, store.keepPeople())
            churn(store, rnd)
            assertSame(store, "after a restart")
        }
    }

    @Test
    fun `an account signed out while they are made, and signed in again, has only its new mail's people`() {
        val file = dir.resolve("mail.db")
        val rnd = Random(9)
        MailStore(file).use { store ->
            fill(store, rnd, n = 200, threads = 60)
            forgetPeople(store)
        }
        MailStore(file).use { store ->
            var batches = 0
            store.keepPeople(batch = 30, stop = {
                when (batches++) {
                    1 -> store.removeAccount(a2)
                    3 -> {
                        store.saveAccount(AccountNode(id = a2, provider = Ids.providerOf(a2), email = Ids.emailOf(a2)))
                        store.saveFetched(a2, messages(a2, rnd, 40, 20, ties))
                    }
                }
                false
            })
            assertSame(store, "signed out and in while made")
            assertEquals(0, store.keepPeople(), "and nothing to keep again at the check")
        }
    }

    @Test
    fun `what a Mail from before kept people changed is kept again at the next start, told as changed, and a correspondent counted wrong is counted again`() {
        val file = dir.resolve("mail.db")
        val rnd = Random(12)
        MailStore(file).use { store ->
            fill(store, rnd, n = 200, threads = 60)
            assertEquals(0, store.keepPeople(), "nothing to keep again")
            // As an older Mail leaves it: mail relabelled, moved, gone, fetched again and come, and the threads' people as they were.
            store.peopleUnkeptForTest = true
            churn(store, rnd)
            store.peopleUnkeptForTest = false
            assertNotEquals(store.heardFrom(a1).filter { People.heardCounts(it.labels) }.sumOf { it.count }, store.correspondents(a1).first.sumOf { it.count }, "they differ")
            // And a count gone wrong.
            val bo = store.rowsForTest("MATCH (c:Correspondent {account: \$a}) WHERE c.written > 0 RETURN {id: c.id}", mapOf("a" to a1)).first()["id"] as String
            store.execForTest("MATCH (c:Correspondent {id: \$id}) SET c.written = c.written + 5", mapOf("id" to bo))
        }
        MailStore(file).use { store ->
            val told = ArrayList<String>()
            store.changes.listen { kind, ids -> if (kind == org.liberationdata.mail.store.Changes.Kind.MAIL) told += ids }.use {
                assertTrue(store.keepPeople() > 0)
            }
            assertTrue(told.isNotEmpty(), "told")
            assertSame(store, "checked at the start")
            assertEquals(0, store.keepPeople(), "and nothing the next time")
        }
    }

    @Test
    fun `a correspondent counted again at the start, its threads' people right, is told as changed, so the suggestions read again`() {
        val file = dir.resolve("mail.db")
        MailStore(file).use { store ->
            fill(store, Random(21), n = 120, threads = 40)
            val bo = store.rowsForTest("MATCH (c:Correspondent {account: \$a}) WHERE c.written > 0 RETURN {id: c.id}", mapOf("a" to a1)).first()["id"] as String
            store.execForTest("MATCH (c:Correspondent {id: \$id}) SET c.written = c.written + 5", mapOf("id" to bo))
        }
        MailStore(file).use { store ->
            // Read before the check, as the first suggestion may be: kept in memory till told.
            val wrong = store.correspondents(a1)
            val told = ArrayList<String>()
            store.changes.listen { kind, ids -> if (kind == Changes.Kind.MAIL) told += ids }.use { store.keepPeople() }
            assertNotEquals(wrong, store.correspondents(a1), "counted again")
            assertTrue(told.isNotEmpty() && told.all { Ids.accountOf(it) == a1 }, "told, as the account's mail: $told")
            assertSame(store, "checked")
        }
    }
}
