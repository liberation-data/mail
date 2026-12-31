package org.liberationdata.mail.contacts

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.QuietRule
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Who the mail knows, over a temp store of made-up mail. */
class MailContactsTest {
    private val store = MailStore(Files.createTempDirectory("mail-contacts-test").resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val work = Ids.account("work@example.com", "imap")
    private val now = AtomicLong(1_000_000)
    private val mail = MailContacts(store, clock = now::get)

    init {
        for (a in listOf(acct, work)) store.saveAccount(AccountNode(id = a, provider = Ids.providerOf(a), email = Ids.emailOf(a)))
    }

    @AfterTest
    fun close() {
        mail.close()
        store.close()
    }

    private fun message(id: String, at: Long, from: String, to: String = "me@example.com", cc: String? = null, labels: List<String> = listOf("INBOX"), account: String = acct) =
        Mapping.parse(account, GmailMessage(id, "t$id", labels, "", at, 1, "text/plain", buildMap { put("from", from); put("to", to); cc?.let { put("cc", it) }; put("subject", "About $id") }))

    private fun came(id: String, at: Long, from: String, vararg labels: String = arrayOf("INBOX"), account: String = acct) =
        store.saveFetched(account, listOf(message(id, at, from, labels = labels.toList(), account = account)))

    private fun sent(id: String, at: Long, to: String, cc: String? = null, account: String = acct, vararg labels: String = arrayOf("SENT")) =
        store.saveFetched(account, listOf(message(id, at, "Me <${Ids.emailOf(account)}>", to, cc, labels.toList(), account)))

    private fun people(vararg accounts: String = arrayOf(acct)) = mail.people(accounts.toSet()).groupBy { it.addresses.single() }
    private fun known(email: String): Contact? = people()[email]?.single()

    @Test
    fun `who was written to, To and Cc, and who wrote, how often and when last`() {
        came("1", 100, "Ada L <ada@example.org>")
        came("2", 300, "Ada Lindqvist <ada@example.org>")
        sent("3", 200, "Ada <ada@example.org>, Bo <bo@example.net>", cc = "cy@example.net")
        sent("4", 250, "bo@example.net")
        // Last: when one last went, not came. Her names are her own, the latest first, not what To called her.
        assertEquals(Contact(listOf("Ada Lindqvist", "Ada L"), listOf("ada@example.org"), written = 1, heard = 2, last = 200), known("ada@example.org"))
        assertEquals(Contact(listOf("Bo"), listOf("bo@example.net"), written = 2, heard = 0, last = 250), known("bo@example.net"))
        assertEquals(Contact(emptyList(), listOf("cy@example.net"), written = 1, heard = 0, last = 200), known("cy@example.net"))
        // Nor is sent mail heard from oneself.
        assertFalse("me@example.com" in people())
    }

    @Test
    fun `not who is only in Quiet or Spam, or writes as a machine or a list, unless written to`() {
        val machines = listOf("no-reply@shop.example", "alerts+noreply@shop.example", "do_not_reply@shop.example", "bounces+8=x@shop.example", "mailer-daemon@example.org", "notifications@gitforge.example", "dev-request@example.org", "team@lists.example.org", "x@googlegroups.com")
        machines.forEachIndexed { i, a -> came("m$i", 100, a) }
        came("q", 100, "News <news@example.org>", "INBOX", "CATEGORY_PROMOTIONS")
        came("u", 100, "Updates <updates@example.org>", "CATEGORY_UPDATES")
        came("s", 100, "Spam <spam@example.org>", "SPAM")
        // The same as people.test.ts has.
        val persons = setOf("nora.reply@example.org", "ada@example.org", "owner@shop.example")
        persons.forEachIndexed { i, a -> came("d$i", 100, a) }
        assertEquals(persons, people().keys)
        sent("1", 200, "news@example.org, spam@example.org, no-reply@shop.example")
        // A draft is written to no one yet, and what Spam says I sent I didn't.
        sent("2", 200, "draft@example.org", labels = arrayOf("DRAFT"))
        sent("3", 200, "junk@example.org", labels = arrayOf("SENT", "SPAM"))
        assertEquals(persons + setOf("news@example.org", "spam@example.org", "no-reply@shop.example"), people().keys)
    }

    @Test
    fun `who a rule keeps in the Inbox counts, their mail that comes after the first look too (#428)`() {
        store.quietRules = { listOf(QuietRule("r", "news@example.org"), QuietRule("d", "@shop.example")) }
        came("1", 100, "Ada <ada@example.org>")
        assertEquals(setOf("ada@example.org"), people().keys)
        came("2", 200, "News <news@example.org>", "INBOX", "CATEGORY_PROMOTIONS")
        came("3", 200, "Shop <a@shop.example>", "INBOX", "CATEGORY_PROMOTIONS")
        came("4", 300, "News <news@example.org>", "SPAM")
        assertEquals(1, known("news@example.org")?.heard)
        assertEquals(setOf("ada@example.org", "news@example.org"), people().keys)
        // Read whole, it is the same.
        assertEquals(setOf("ada@example.org", "news@example.org"), MailContacts(store).use { m -> m.people(setOf(acct)).map { it.addresses.single() }.toSet() })
    }

    @Test
    fun `whom a rule comes to keep in the Inbox is suggested by mail they sent before it (#428)`() {
        came("1", 200, "Ada <ada@example.org>")
        came("2", 100, "News <news@example.org>", "CATEGORY_PROMOTIONS")
        assertEquals(setOf("ada@example.org"), people().keys)
        store.quietRules = { listOf(QuietRule("r", "news@example.org")) }
        store.applyQuietRules(emptyList())
        now.addAndGet(60_000)
        // Read again behind the answers.
        val until = System.nanoTime() + 10_000_000_000
        while (known("news@example.org") == null && System.nanoTime() < until) Thread.sleep(10)
        assertEquals(1, known("news@example.org")?.heard)
    }

    @Test
    fun `nor an address Mail wouldn't send to, or with something in it that doesn't show`() {
        sent("1", 100, "root@localhost, a\u202Eb@example.org, ok@example.org")
        assertEquals(setOf("ok@example.org"), people().keys)
    }

    @Test
    fun `mail that comes after the first look counts at once, and the list is the same one while none does`() {
        came("1", 100, "Ada <ada@example.org>")
        assertEquals(setOf("ada@example.org"), people().keys)
        assertSame(mail.people(setOf(acct)), mail.people(setOf(acct)))
        came("2", 200, "Bo <bo@example.net>")
        sent("3", 300, "Ada <ada@example.org>")
        sent("3", 300, "Ada <ada@example.org>") // The same one again, as a sync may bring it: once.
        assertEquals(setOf("ada@example.org", "bo@example.net"), people().keys)
        assertEquals(listOf(0 to 1, 1 to 0), people()["ada@example.org"]!!.map { it.written to it.heard })
    }

    @Test
    fun `old mail a sync brings, and what was deleted, are seen once the whole is read again, behind the answers`() {
        came("1", 100, "Ada <ada@example.org>")
        came("2", 200, "Bo <bo@example.net>")
        people()
        came("0", 50, "Cy <cy@example.net>")
        store.deleteMessages(listOf(Ids.message(acct, "1")))
        assertEquals(setOf("ada@example.org", "bo@example.net"), people().keys)
        now.addAndGet(60_000)
        val until = System.nanoTime() + 10_000_000_000
        while (people().keys != setOf("cy@example.net", "bo@example.net")) {
            assertTrue(System.nanoTime() < until, "not read again: ${people().keys}")
            Thread.sleep(10)
        }
    }

    @Test
    fun `someone is called what they call themselves, not what another calls them - just after new mail, and in another account`() {
        came("1", 100, "Ada Lindqvist <ada@example.org>")
        fun names() = people(acct, work)["ada@example.org"]!!.flatMap { it.names }
        assertEquals(listOf("Ada Lindqvist"), names())
        // A third party's name for her comes, then mail goes to her: by this account, and by the other.
        came("2", 200, "Bo <bo@example.net>")
        sent("3", 300, "Harbour Bank <ada@example.org>")
        assertEquals(listOf("Ada Lindqvist"), names())
        sent("4", 400, "Harbour Bank <ada@example.org>", account = work)
        assertEquals(listOf("Ada Lindqvist"), names())
    }

    @Test
    fun `someone who never wrote back is called what your own mail to them last did, not what another calls them (#161)`() {
        sent("1", 100, "Bo Berg <bo@example.net>, cy@example.net")
        sent("2", 200, "Ada <ada@example.org>", cc = "Bo from the choir <bo@example.net>")
        // By address alone since, to many at once, or with the address for a name: none of it a name.
        sent("3", 300, "bo@example.net, \"BO@example.net\" <bo@example.net>")
        sent("4", 350, "Dee Draft <bo@example.net>", labels = arrayOf("DRAFT"))
        came("5", 400, "Eve <eve@example.org>")
        store.saveFetched(acct, listOf(message("6", 500, "Eve <eve@example.org>", to = "Robert B. <bo@example.net>, Cyrus <cy@example.net>")))
        assertEquals(Contact(listOf("Bo from the choir"), listOf("bo@example.net"), written = 3, heard = 0, last = 300), known("bo@example.net"))
        // Never named by oneself: as anyone does, which is worth more than none.
        assertEquals(listOf("Cyrus"), known("cy@example.net")?.names)
        // Just after new mail.
        now.set(2_000_000)
        sent("7", 1_500_000, "Bo B <bo@example.net>")
        assertEquals("Bo B", people().getValue("bo@example.net").maxBy { it.last ?: 0 }.names.first())
        store.saveFetched(acct, listOf(message("8", 1_600_000, "Eve <eve@example.org>", to = "Bobby <bo@example.net>")))
        sent("9", 1_700_000, "bo@example.net")
        // The whole may be read again behind this, or not yet: the newest first either way.
        people().getValue("bo@example.net").sortedByDescending { it.last }.flatMap { it.names }.let { names ->
            assertEquals("Bo B", names.first())
            assertFalse("Bobby" in names)
        }
        // Their own mail says better than any.
        came("10", 1_800_000, "Bo Bergström <bo@example.net>")
        assertEquals(listOf("Bo Bergström"), people().getValue("bo@example.net").flatMap { it.names })
    }

    @Test
    fun `names that aren't one for each address, or none, call no one anything (#161)`() {
        sent("1", 100, "Bo Berg <bo@example.net>, Cy Core <cy@example.net>", cc = "Dee Dale <dee@example.net>")
        fun given() = store.namesGiven(acct, listOf("bo@example.net", "cy@example.net", "dee@example.net"))
        assertEquals(mapOf("bo@example.net" to "Bo Berg", "cy@example.net" to "Cy Core", "dee@example.net" to "Dee Dale"), given())
        // The first's name gone: the one left is not Bo's.
        store.execForTest("MATCH (m:Message) SET m.toNames = \$n", mapOf("n" to listOf("Cy Core")))
        assertEquals(mapOf("dee@example.net" to "Dee Dale"), given())
        store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null")
        assertEquals(emptyMap(), given())
        // As before Mail kept them: by the name last seen.
        assertEquals(listOf("Bo Berg"), known("bo@example.net")?.names)
    }

    @Test
    fun `the accounts' own addresses, which all their mail went to, aren't looked through for a name (#161)`() {
        sent("1", 100, "Note to self <me@example.com>")
        store.saveFetched(acct, listOf(message("2", 200, "Eve <eve@example.org>", to = "Me Myself <me@example.com>")))
        assertEquals(listOf("Me Myself"), known("me@example.com")?.names)
        // Nor another account of the person's, written to from this one.
        sent("3", 300, "Office <work@example.com>")
        store.saveFetched(work, listOf(message("4", 400, "Eve <eve@example.org>", to = "Me at Work <work@example.com>", account = work)))
        assertEquals(listOf("Me at Work"), MailContacts(store, clock = now::get).use { it.people(setOf(acct)) }.single { it.addresses == listOf("work@example.com") }.names)
    }

    @Test
    fun `what one account's mail calls someone is used in another too, before what another person calls them (#161)`() {
        sent("1", 100, "Bo Berg <bo@example.net>")
        store.saveFetched(work, listOf(message("2", 200, "Eve <eve@example.org>", to = "Robert B. <bo@example.net>", account = work)))
        sent("3", 300, "bo@example.net", account = work)
        assertEquals(listOf("Bo Berg"), people(acct, work).getValue("bo@example.net").flatMap { it.names })
        assertEquals(listOf("Robert B."), people(work).getValue("bo@example.net").flatMap { it.names })
    }

    @Test
    fun `every account's people, and an account no longer asked for takes its own with it`() {
        came("1", 100, "Ada <ada@example.org>")
        came("2", 100, "Bo <bo@example.net>", account = work)
        sent("3", 100, "ada@example.org", account = work)
        assertEquals(setOf("ada@example.org", "bo@example.net"), people(acct, work).keys)
        assertSame(mail.people(setOf(acct, work)), mail.people(setOf(acct, work)))
        assertEquals(setOf("ada@example.org"), people(acct).keys)
        store.removeAccount(work)
        assertEquals(setOf("ada@example.org"), people(acct).keys)
        assertEquals(emptySet(), people(work).keys)
    }
}
