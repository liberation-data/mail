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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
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
    private val opened = LinkedBlockingQueue<String>()
    private val senders = SendersAgain(store, acct, { asked += it; headers(it) }, opened, { logged += it }, { now }, retryMillis = 1)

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

    private fun proven(id: String) = store.messages(listOf(Ids.message(acct, id))).single().provenDomain()

    @Test
    fun `recent mail is read again, older mail counts for nothing until it is opened, and mail read strictly is left alone`() {
        old("new", 1)
        old("two", 2, "jo@example.net, cy@example.net")
        old("gone", 3)
        froms -= "gone"
        old("old", 91)
        old("older", 400, "jo@example.net, cy@example.net")
        store.saveFetched(acct, listOf(Mapping.parse(acct, message("fine", "Jo <jo@example.net>", now - day))))
        assertEquals("example.net" to MessageNode.SENDER_STRICTLY, stored("fine"))
        for (id in listOf("new", "two", "gone", "old", "older")) assertNull(proven(id), id)
        assertEquals("example.net", proven("fine"))
        val told = Collections.synchronizedSet(HashSet<String>())
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.CONTENT) told += ids }
        var rests = 0
        senders.run({ false }) { rests++ }
        assertEquals(listOf("new", "two", "gone"), asked, "newest first")
        assertTrue(rests >= 3)
        assertEquals("example.net" to MessageNode.SENDER_STRICTLY, stored("new"))
        for (none in listOf("two", "gone")) assertEquals(null to null, stored(none), none)
        assertEquals("example.net", proven("new"))
        for (later in listOf("old", "older")) assertNull(proven(later), later)
        assertEquals(setOf(Ids.thread(acct, "tnew")), told.toSet(), "the rest look as they did")
        // What the store keeps of its domains goes with it.
        assertEquals(store.dmarcDomainsScanned(acct).toSet(), store.dmarcDomains(acct).toSet())
        senders.run({ false }) {}
        assertEquals(3, asked.size, "once")
    }

    @Test
    fun `mail is read as it is opened, however old, before the account's work is up too, and what fails until it is read`() {
        for ((i, id) in listOf("a", "b", "c", "d").withIndex()) old(id, 100 + i)
        old("two", 200, "jo@example.net, cy@example.net")
        old("new", 1)
        fun open(vararg ids: String) = opened.addAll(ids.map { Ids.message(acct, it) })
        fun until(what: String, done: () -> Boolean) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (!done()) { assertTrue(System.nanoTime() < end, what); Thread.sleep(10) }
        }
        var stopped = false
        fun start() = thread { try { senders.whenOpened { stopped } } catch (_: InterruptedException) {} catch (_: SyncStoppedException) {} }
        fun stop(worker: Thread) { stopped = true; worker.interrupt(); worker.join(5_000); assertTrue(!worker.isAlive); stopped = false }

        open("two", "new", "new")
        var worker = start()
        until("those from before it was up") { proven("new") != null }
        assertEquals(null to null, stored("two"))
        assertEquals(listOf("new", "two"), asked)
        // One refused holds up no others.
        val works = headers
        headers = { if (it == "a") throw GmailException(503, "busy") else works(it) }
        open("a", "b")
        until("the other") { proven("b") != null }
        until("and again") { asked.count { it == "a" } >= 3 }
        // No network: not each of them asked about.
        headers = { throw java.io.IOException("no network") }
        asked.clear()
        logged.clear()
        open("c", "d")
        until("failing") { logged.size >= 3 }
        assertEquals(asked.size, logged.size)
        assertTrue("d" !in asked, "$asked")
        stop(worker)
        assertNull(proven("c"))
        headers = works
        worker = start()
        until("by the next run") { listOf("a", "c", "d").all { proven(it) != null } }
        assertEquals(listOf("example.net"), store.dmarcDomains(acct))
        stop(worker)
        assertTrue(opened.isEmpty())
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
        assertEquals(listOf("a", "b", "c", "b"), asked)
        assertEquals(2, logged.size)
        assertEquals("example.net" to null, stored("b"))
        assertEquals(null to null, stored("c"), "refused for good")
        headers = works
        senders.run({ false }) {}
        assertEquals("example.net" to MessageNode.SENDER_STRICTLY, stored("b"))
    }

    @Test
    fun `what can't be stored (the disk is full) is tried again`() {
        old("a", 1)
        var failing = 1
        store.arriving = { if (failing-- > 0) throw IllegalStateException("the disk is full") }
        senders.run({ false }) {}
        assertEquals("example.net", proven("a"))
        assertEquals(1, logged.size)
    }

    @Test
    fun `stopped while it asks, nothing of that is stored`() {
        old("m1", 1)
        assertFailsWith<SyncStoppedException> { senders.run({ asked.isNotEmpty() }) {} }
        assertEquals("example.net" to null, stored("m1"))
    }
}
