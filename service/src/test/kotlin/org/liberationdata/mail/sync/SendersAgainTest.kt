package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Mail stored before From was read strictly, checked again (#551): made-up mail, no server. */
class SendersAgainTest {
    private val dir = Files.createTempDirectory("senders-again-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("ada@example.org")
    private val now = 1_780_000_000_000
    private val day = 24 * 3600_000L
    /** From as each message has it, by provider id. */
    private val froms = HashMap<String, String>()
    private val asked = Collections.synchronizedList(mutableListOf<String>())
    private val logged = Collections.synchronizedList(mutableListOf<String>())
    private var headers: (String) -> GmailMessage? = { id -> froms[id]?.let { message(id, it, 0) } }
    private val senders = SendersAgain(store, acct, { asked += it; headers(it) }, { logged += it }, { now }, retryMillis = 1)

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "ada@example.org"))
    }

    @AfterTest
    fun close() {
        store.close()
        dir.toFile().deleteRecursively()
    }

    private fun message(id: String, from: String, at: Long) = GmailMessage(id, "t$id", listOf("INBOX"), "s", at, 1, "text/plain", mapOf("from" to from), authResults = "mx.google.com; dmarc=pass header.from=example.net")

    /** Mail stored by a Mail from before: it passed for example.net, however [from] reads now. */
    private fun old(id: String, daysAgo: Int, from: String = "Jo <jo@example.net>") {
        froms[id] = from
        store.saveFetched(acct, listOf(Mapping.parse(acct, message(id, "Jo <jo@example.net>", now - daysAgo * day))))
        store.execForTest("MATCH (m:Message {id: \$id}) SET m.senderRead = null", mapOf("id" to Ids.message(acct, id)))
    }

    private fun stored(id: String) = store.messages(listOf(Ids.message(acct, id))).single().let { it.dmarcDomain to it.senderRead }

    @Test
    fun `recent mail is read again, older mail put off until it is opened, and mail read strictly left alone`() {
        old("new", 1)
        old("two", 2, "jo@example.net, cy@example.net")
        old("gone", 3)
        froms -= "gone"
        old("old", 91)
        old("older", 400, "jo@example.net, cy@example.net")
        store.saveFetched(acct, listOf(Mapping.parse(acct, message("fine", "Jo <jo@example.net>", now - day))))
        assertEquals("example.net" to MessageNode.SENDER_STRICTLY, stored("fine"))
        val told = Collections.synchronizedSet(HashSet<String>())
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.CONTENT) told += ids }
        var rests = 0
        senders.run({ false }) { rests++ }
        assertEquals(listOf("new", "two", "gone"), asked, "newest first")
        assertTrue(rests >= 3)
        assertEquals("example.net" to MessageNode.SENDER_STRICTLY, stored("new"))
        for (none in listOf("two", "gone")) assertEquals(null to null, stored(none), none)
        for (later in listOf("old", "older")) assertEquals(null to MessageNode.SENDER_LATER, stored(later), later)
        assertTrue(told.containsAll(listOf("two", "old").map { Ids.thread(acct, "t$it") }))
        // What the store keeps of its domains goes with it.
        assertEquals(setOf("example.net"), store.dmarcDomains(acct).toSet())
        assertEquals(store.dmarcDomainsScanned(acct).toSet(), store.dmarcDomains(acct).toSet())
        senders.run({ false }) {}
        assertEquals(3, asked.size, "once")
    }

    @Test
    fun `older mail is read as it is opened, once, and again at the next opening if that fails`() {
        for (id in listOf("a", "b")) old(id, 100)
        old("two", 100, "jo@example.net, cy@example.net")
        senders.run({ false }) {}
        assertEquals(emptyList(), store.dmarcDomains(acct))
        var stopped = false
        val worker = thread { try { senders.whenOpened { stopped } } catch (_: InterruptedException) {} }
        fun open(vararg ids: String) = senders.opened(ids.map { Ids.message(acct, it) })
        fun until(what: String, done: () -> Boolean) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (!done()) { assertTrue(System.nanoTime() < end, what); Thread.sleep(10) }
        }
        val works = headers
        headers = { throw GmailException(503, "busy") }
        open("a")
        until("it failed") { logged.size == 1 }
        assertEquals(null to MessageNode.SENDER_LATER, stored("a"))
        headers = works
        open("a", "two")
        until("both read") { stored("two").second == null }
        assertEquals("example.net" to MessageNode.SENDER_STRICTLY, stored("a"))
        assertEquals(null to null, stored("two"))
        open("a", "two")
        open("b")
        until("the next") { stored("b").first != null }
        assertEquals(listOf("a", "a", "two", "b"), asked)
        assertEquals(listOf("example.net"), store.dmarcDomains(acct))
        stopped = true
        worker.interrupt()
        worker.join(5_000)
        assertTrue(!worker.isAlive)
    }

    @Test
    fun `it passes only for the sender shown`() {
        old("m1", 1, "Cy <cy@example.net>")
        senders.run({ false }) {}
        assertEquals(null to null, stored("m1"))
    }

    @Test
    fun `one that fails is tried again, then passed over until the next start, and the rest go on`() {
        for ((i, id) in listOf("a", "b", "c").withIndex()) old(id, i + 1)
        val works = headers
        headers = { if (it == "b") throw GmailException(503, "busy") else if (it == "c") throw GmailException(400, "bad id") else works(it) }
        senders.run({ false }) {}
        assertEquals(listOf("a", "b", "b", "c"), asked)
        assertEquals(2, logged.size)
        assertEquals("example.net" to null, stored("b"))
        assertEquals(null to null, stored("c"), "refused for good")
        headers = works
        senders.run({ false }) {}
        assertEquals("example.net" to MessageNode.SENDER_STRICTLY, stored("b"))
    }

    @Test
    fun `stopped while it asks, nothing of that is stored`() {
        old("m1", 1)
        assertFailsWith<SyncStoppedException> { senders.run({ asked.isNotEmpty() }) {} }
        assertEquals("example.net" to null, stored("m1"))
    }
}
