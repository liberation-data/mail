package org.liberationdata.mail.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.QuietMoved
import org.liberationdata.mail.store.QuietRule
import org.liberationdata.mail.store.conversationOf
import org.liberationdata.mail.sync.QuietAtGmail
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Mail's changes against a made-up Gmail on localhost that keeps each message's labels as Gmail would: every test
 * checks what Gmail holds afterwards and what Mail then shows, not only which calls went.
 */
class ThreadChangesTest {
    private val json = jacksonObjectMapper()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val dir = Files.createTempDirectory("changes-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val thread = Ids.thread(acct, "gt1")
    /** Gmail's labels: message id to its labels. Thread gt1 holds gm1 (older) and gm2. */
    private val gmail = Collections.synchronizedMap(linkedMapOf(
        "gm1" to mutableSetOf("INBOX", "CATEGORY_PROMOTIONS"),
        "gm2" to mutableSetOf("INBOX", "UNREAD", "CATEGORY_PROMOTIONS"),
    ))
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    /** An answer to give instead, for "METHOD /path". */
    private val refuse = Collections.synchronizedMap(mutableMapOf<String, Int>())
    /** Calls Gmail holds unanswered until the test ends. */
    private val hang = Collections.synchronizedSet(mutableSetOf<String>())
    /** Calls whose connection drops, unanswered, the first time they come. */
    private val drop = Collections.synchronizedSet(mutableSetOf<String>())
    private val ended = java.util.concurrent.CountDownLatch(1)
    /** Run once the thread's labels are read for an answer and before it is sent: where a sync can come between. */
    @Volatile private var afterRead: (() -> Unit)? = null
    /** Run once a thread's change is made in Gmail and before it is answered: before its labels are read back. */
    @Volatile private var afterModify: (() -> Unit)? = null

    init {
        server.createContext("/gmail") { ex -> ex.use { handle(it) } }
        server.createContext("/refresh") { ex ->
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { it.write("""{"access_token":"t2","expires_in":3600}""".toByteArray()) }
        }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.start()
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        fun gm(id: String, at: Long) = GmailMessage(id, "gt1", gmail.getValue(id).toList(), "s", at, 100, "text/plain", mapOf("from" to "Tess <tess@example.org>", "to" to "me@example.com", "subject" to "Saturday"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("gm1", 1000)), Mapping.parse(acct, gm("gm2", 2000))))
    }

    @Test
    fun `not junk on the junk of a conversation changes that message alone, and its Undo puts it back (#856)`() {
        gmail["gm2"] = mutableSetOf("SPAM", "UNREAD")
        store.setLabels(acct, mapOf(Ids.message(acct, "gm2") to setOf("SPAM", "UNREAD")))
        val junk = org.liberationdata.mail.store.Splits.junk(thread)
        val before = gmail.getValue("gm1").toSet()
        val did = mutableListOf<Did>()
        changes().apply(junk, ThreadChange(mailbox = "inbox"), null) { did += it }
        assertTrue("INBOX" in gmail.getValue("gm2") && "SPAM" !in gmail.getValue("gm2"))
        assertEquals(before, gmail.getValue("gm1").toSet())
        assertEquals(null, store.thread(junk))
        changes().undo(did, null)
        assertTrue("SPAM" in gmail.getValue("gm2") && "INBOX" !in gmail.getValue("gm2"))
        assertEquals("spam", store.thread(junk)!!.mailbox)
    }

    @Test
    fun `a conversation moved to Junk or its junk to the Trash, and each Undo, leaves the other messages as they were (#856)`() {
        val spam = setOf("SPAM", "UNREAD")
        gmail["gm2"] = spam.toMutableSet()
        store.setLabels(acct, mapOf(Ids.message(acct, "gm2") to spam))
        val junk = org.liberationdata.mail.store.Splits.junk(thread)
        val before = gmail.getValue("gm1").toSet()
        fun shown(t: String) = store.messagesOf(listOf(t)).map { it.providerId }
        // All of it junk: one conversation in Junk. Undo: the rest back, the junk apart again.
        val moved = mutableListOf<Did>()
        changes().apply(thread, ThreadChange(mailbox = "spam"), null) { moved += it }
        assertEquals(listOf("gm1", "gm2"), shown(thread))
        assertEquals("spam", store.thread(thread)!!.mailbox)
        assertNull(store.thread(junk))
        changes().undo(moved, null)
        assertEquals(before to spam, gmail.getValue("gm1").toSet() to gmail.getValue("gm2").toSet())
        assertEquals(listOf("gm1") to listOf("gm2"), shown(thread) to shown(junk))
        // The junk to the Trash and back: its thread gone meanwhile.
        val binned = mutableListOf<Did>()
        changes().apply(junk, ThreadChange(mailbox = "trash"), null) { binned += it }
        assertEquals(before, gmail.getValue("gm1").toSet())
        assertTrue("TRASH" in gmail.getValue("gm2"))
        assertNull(store.thread(junk))
        // Listed in the Trash on its own, also once the conversation is there.
        val inTrash = org.liberationdata.mail.store.Splits.binned(thread)
        assertEquals(listOf(inTrash), store.threads(acct, org.liberationdata.mail.store.Place.TRASH, 10, null).map { it.id })
        assertEquals(listOf("gm1") to listOf("gm2"), shown(thread) to shown(inTrash))
        val good = mutableListOf<Did>()
        changes().apply(thread, ThreadChange(mailbox = "trash"), null) { good += it }
        assertEquals(listOf("gm1") to listOf("gm2"), shown(thread) to shown(inTrash))
        assertTrue(store.thread(thread)!!.conversationOf != store.thread(inTrash)!!.conversationOf)
        changes().undo(good, null)
        changes().undo(binned, null)
        assertNull(store.thread(inTrash))
        assertEquals(before to spam, gmail.getValue("gm1").toSet() to gmail.getValue("gm2").toSet())
        assertEquals(listOf("gm1") to listOf("gm2"), shown(thread) to shown(junk))
    }

    @Test
    fun `the Trash's row for junk shows only what Gmail has in its Trash, and nothing done to it deletes mail for good (#856)`() {
        gmail["gm2"] = mutableSetOf("SPAM")
        store.setLabels(acct, mapOf(Ids.message(acct, "gm2") to setOf("SPAM")))
        val junk = org.liberationdata.mail.store.Splits.junk(thread)
        val binned = org.liberationdata.mail.store.Splits.binned(thread)
        requests.clear()
        changes().apply(junk, ThreadChange(mailbox = "trash"))
        // Gmail's own Trash, and the message still there.
        assertEquals(listOf("POST /messages/gm2/trash"), requests.filter { it.endsWith("/trash") })
        assertTrue("TRASH" in gmail.getValue("gm2"))
        assertEquals(listOf("gm2"), store.messagesOf(listOf(binned)).map { it.providerId })
        // To the Trash again, and each other thing that can be asked of the row.
        val inPlace = listOf(ThreadChange(mailbox = "trash"), ThreadChange(mailbox = "spam"), ThreadChange(unread = true), ThreadChange(flagged = true), ThreadChange(unread = false, flagged = false)) +
            ThreadChange.QUIET.map { ThreadChange(quiet = it) }
        for (change in inPlace) {
            changes().apply(binned, change)
            assertEquals("trash", store.thread(binned)!!.mailbox)
            assertTrue("TRASH" in gmail.getValue("gm2"), "$change")
        }
        changes().apply(binned, ThreadChange(mailbox = "inbox"))
        assertTrue("TRASH" !in gmail.getValue("gm2"))
        // Out of Gmail's Trash, it has no row in Mail's.
        assertNull(store.thread(binned))
        assertEquals(emptyList(), requests.filterNot { it.startsWith("GET ") || it.startsWith("POST ") })
        assertEquals(emptyList(), requests.filter { "delete" in it.lowercase() })
    }

    @Test
    fun `the one thing Mail deletes for good in Gmail is a draft's copy, never a message or a conversation`() {
        val gmailCode = java.io.File("src/main/kotlin/org/liberationdata/mail/gmail")
        val client = gmailCode.resolve("GmailClient.kt").readText()
        val all = gmailCode.walk().filter { it.isFile }.joinToString("\n") { it.readText() }
        assertEquals(listOf("/drafts/"), Regex("\"DELETE\", \"(/[a-z]+/)").findAll(client).map { it.groupValues[1] }.toList())
        // The one DELETE in all of Mail's Gmail code, however it is built; batchDelete is a POST.
        assertEquals(1, Regex("\"DELETE\"|\\.DELETE\\(").findAll(all).count())
        assertEquals(false, "batchDelete" in all)
    }

    @Test
    fun `a conversation changed while its junk is apart leaves the junk as it is, and so does Undo (#856)`() {
        gmail["gm2"] = mutableSetOf("SPAM", "UNREAD")
        store.setLabels(acct, mapOf(Ids.message(acct, "gm2") to setOf("SPAM", "UNREAD")))
        val before = gmail.getValue("gm1").toSet()
        for (change in listOf(ThreadChange(mailbox = "trash"), ThreadChange(mailbox = "archive"), ThreadChange(unread = false, flagged = true))) {
            val did = mutableListOf<Did>()
            changes().apply(thread, change, null) { did += it }
            assertEquals(setOf("SPAM", "UNREAD"), gmail.getValue("gm2").toSet(), "$change")
            changes().undo(did, null)
            assertEquals(before to setOf("SPAM", "UNREAD"), gmail.getValue("gm1").toSet() to gmail.getValue("gm2").toSet(), "$change")
        }
    }

    @AfterTest
    fun stop() {
        ended.countDown()
        server.stop(0)
        store.close()
    }

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path.removePrefix("/gmail")
        val call = "${ex.requestMethod} $path"
        requests += call
        refuse[call]?.let { return answer(ex, it, mapOf("error" to mapOf("code" to it))) }
        // Closed with no answer: the client sees the connection go.
        if (drop.remove(call)) return
        if (call in hang) ended.await(30, java.util.concurrent.TimeUnit.SECONDS)
        fun edit(ids: Collection<String>) {
            val body = json.readValue<Map<String, List<String>>>(ex.requestBody.readAllBytes())
            for (id in ids) gmail.getValue(id).apply { addAll(body["addLabelIds"].orEmpty()); removeAll(body["removeLabelIds"].orEmpty().toSet()) }
        }
        when {
            call == "GET /threads/gt1" -> {
                val read = synchronized(gmail) { gmail.map { (id, ls) -> mapOf("id" to id, "labelIds" to ls.toList()) } }
                afterRead?.invoke()
                answer(ex, 200, mapOf("messages" to read))
            }
            call == "POST /threads/gt1/modify" -> edit(gmail.keys).also { afterModify?.invoke() }.also { answer(ex, 200, mapOf("id" to "gt1")) }
            call.startsWith("POST /messages/") && call.endsWith("/modify") -> edit(listOf(path.split('/')[2])).also { answer(ex, 200, mapOf<String, Any>()) }
            // As Gmail's reference has it: trash and untrash take an empty body.
            (call == "POST /threads/gt1/trash" || call == "POST /threads/gt1/untrash") && ex.requestBody.readAllBytes().isNotEmpty() ->
                answer(ex, 400, mapOf("error" to "body"))
            call == "POST /threads/gt1/trash" -> gmail.values.forEach { it.add("TRASH"); it.removeAll(setOf("INBOX", "SPAM")) }.also { answer(ex, 200, mapOf<String, Any>()) }
            call == "POST /threads/gt1/untrash" -> gmail.values.forEach { it.remove("TRASH") }.also { answer(ex, 200, mapOf<String, Any>()) }
            call.startsWith("POST /messages/") && call.endsWith("/trash") -> gmail.getValue(path.split('/')[2]).add("TRASH").also { answer(ex, 200, mapOf<String, Any>()) }
            call.startsWith("POST /messages/") && call.endsWith("/untrash") -> gmail.getValue(path.split('/')[2]).remove("TRASH").also { answer(ex, 200, mapOf<String, Any>()) }
            else -> answer(ex, 404, mapOf("error" to "no"))
        }
    }

    private fun answer(ex: HttpExchange, status: Int, body: Any) {
        val bytes = json.writeValueAsBytes(body)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun changes(waited: Boolean = true, limiter: RateLimiter = RateLimiter(1e6, burst = 1e6)): ThreadChanges {
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:${server.address.port}/refresh","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        return ThreadChanges(store, GmailClient(OAuthToken(token), limiter, base = "http://127.0.0.1:${server.address.port}/gmail"), waited)
    }

    private fun shown() = store.thread(thread)!!

    @Test
    fun `a rule over Quiet moves it to Primary in Gmail, and once it goes puts back just that (#428)`() {
        var rules = listOf(QuietRule("r", "@example.org", gmail = true))
        store.quietRules = { rules }
        store.applyQuietRules()
        val moved = QuietMoved(dir.resolve(QuietMoved.FILE))
        val worker = QuietAtGmail(store, acct, changes(waited = false), moved)
        val before = gmail.mapValues { it.value.toSet() }
        worker.pass {}
        assertEquals(mapOf("gm1" to setOf("INBOX", "CATEGORY_PERSONAL"), "gm2" to setOf("INBOX", "UNREAD", "CATEGORY_PERSONAL")), gmail.toMap())
        assertEquals(1, requests.count { it == "POST /threads/gt1/modify" })
        assertNull(shown().quiet)
        // Read meanwhile: it stays read.
        changes().apply(thread, ThreadChange(unread = false))
        rules = emptyList()
        store.applyQuietRules()
        worker.pass {}
        assertEquals<Map<String, Set<String>>>(before.mapValues { it.value - "UNREAD" }, gmail.toMap())
        assertEquals("newsletter", shown().quiet)
        assertEquals(emptyList(), moved.all())
    }

    @Test
    fun `every call of a rule's change waits behind what is kept for whoever waits, and none of a person's does (#428)`() {
        for (waited in listOf(true, false)) {
            requests.clear()
            var now = 0L
            // The calls that had to wait, by how many went before each.
            val waits = sortedSetOf<Int>()
            // Never quite full once a call is made, and all of it but what an urgent call needs is kept.
            val limiter = RateLimiter(1000.0, burst = 1000.0, kept = 1000.0, nanoTime = { now }, sleep = { waits += requests.size; now += it * 1_000_000 })
            limiter.acquire(1, urgent = true)
            val changes = changes(waited, limiter)
            val did = done(ThreadChange(quiet = "none"), changes)
            changes.undo(did)
            assertEquals(2, did.size)
            assertTrue(requests.size >= 6, requests.toString())
            assertEquals(if (waited) emptyList() else requests.indices.toList(), waits.toList())
        }
    }

    @Test
    fun `a rule's change goes by what Gmail holds, not by a store that hasn't heard, both ways (#428)`() {
        // Filed otherwise a moment ago, and a reply come: Mail knows of neither.
        gmail["gm1"] = mutableSetOf("INBOX", "CATEGORY_SOCIAL")
        gmail["gm3"] = mutableSetOf("INBOX", "UNREAD", "CATEGORY_UPDATES")
        val before = gmail.mapValues { it.value.toSet() }
        val did = done(ThreadChange(quiet = "none"), changes(waited = false))
        assertTrue(gmail.values.all { "CATEGORY_PERSONAL" in it && it.count { l -> l.startsWith("CATEGORY_") } == 1 })
        assertEquals(setOf("gm1", "gm2", "gm3"), did.map { it.providerId }.toSet())
        changes(waited = false).undo(did)
        assertEquals(before, gmail.mapValues { it.value.toSet() })
        // Again, and the person files one elsewhere before it is put back.
        val more = done(ThreadChange(quiet = "none"), changes(waited = false))
        gmail["gm2"] = mutableSetOf("INBOX", "UNREAD", "CATEGORY_FORUMS")
        changes(waited = false).undo(more)
        assertEquals(before + ("gm2" to setOf("INBOX", "UNREAD", "CATEGORY_FORUMS")), gmail.mapValues { it.value.toSet() })
    }

    @Test
    fun `a message Mail hasn't heard of, junk already, is no part of a move to Spam`() {
        gmail["gm3"] = mutableSetOf("SPAM")
        assertEquals(setOf("gm1", "gm2"), done(ThreadChange(mailbox = "spam")).map { it.providerId }.toSet())
    }

    @Test
    fun `a message Mail hasn't heard of, in the Trash and the Inbox both, is no part of a move to the Trash`() {
        gmail["gm3"] = mutableSetOf("TRASH", "INBOX")
        assertEquals(setOf("gm1", "gm2"), done(ThreadChange(mailbox = "trash")).map { it.providerId }.toSet())
    }

    @Test
    fun `a rule moves and puts back only the messages of a conversation split off a Gmail thread, by what Gmail holds (#428)`() {
        val split = (store.splitOff(Ids.message(acct, "gm2")) as MailStore.SplitResult.Done).split
        gmail["gm2"] = mutableSetOf("INBOX", "CATEGORY_FORUMS")
        gmail["gm3"] = mutableSetOf("INBOX", "CATEGORY_UPDATES")
        val before = gmail.mapValues { it.value.toSet() }
        val did = mutableListOf<Did>()
        changes(waited = false).apply(org.liberationdata.mail.store.Splits.part(thread, split), ThreadChange(quiet = "none"), null) { did += it }
        assertEquals(before + ("gm2" to setOf("INBOX", "CATEGORY_PERSONAL")), gmail.mapValues { it.value.toSet() })
        assertEquals(listOf("gm2"), did.map { it.providerId })
        changes(waited = false).undo(did)
        assertEquals(before, gmail.mapValues { it.value.toSet() })
    }

    @Test
    fun `an answer lost and the change asked for again, a rule still puts it back as it was before the first (#428)`() {
        var rules = listOf(QuietRule("r", "@example.org", gmail = true))
        store.quietRules = { rules }
        store.applyQuietRules()
        val moved = QuietMoved(dir.resolve(QuietMoved.FILE))
        var clock = 0L
        val worker = QuietAtGmail(store, acct, changes(waited = false), moved, clock = { clock })
        val before = gmail.mapValues { it.value.toSet() }
        // Made, and neither its answer nor what Gmail holds then came: the store still has it in Quiet.
        val made = gmail.mapValues { (_, ls) -> (ls.filterNot { it.startsWith("CATEGORY_") } + "CATEGORY_PERSONAL").toMutableSet() }
        afterRead = {
            afterRead = null
            gmail.putAll(made)
            for (call in listOf("POST /threads/gt1/modify", "GET /threads/gt1")) refuse[call] = 400
        }
        worker.pass {}
        assertEquals("newsletter", store.filedBy(listOf(thread)).getValue(thread).let { org.liberationdata.mail.store.quietOf(it.labelIds) })
        assertEquals(listOf(false), moved.all().map { it.done })
        refuse.clear()
        // Refused, it waits a while.
        clock += 60_000
        worker.pass {}
        assertEquals(listOf(true), moved.all().map { it.done })
        assertEquals(made.toMap(), gmail.toMap())
        rules = emptyList()
        store.applyQuietRules()
        worker.pass {}
        assertEquals(before, gmail.mapValues { it.value.toSet() })
    }

    @Test
    fun `a conversation a rule moved, in the Trash or deleted in Gmail since, stays there, and its note goes (#428)`() {
        var rules = listOf(QuietRule("r", "@example.org", gmail = true))
        store.quietRules = { rules }
        store.applyQuietRules()
        val moved = QuietMoved(dir.resolve(QuietMoved.FILE))
        val worker = QuietAtGmail(store, acct, changes(waited = false), moved)
        worker.pass {}
        // Mail hears of neither before the rule goes.
        gmail["gm1"] = mutableSetOf("TRASH", "CATEGORY_PERSONAL")
        gmail.remove("gm2")
        rules = emptyList()
        store.applyQuietRules()
        worker.pass {}
        assertEquals<Map<String, Set<String>>>(mapOf("gm1" to setOf("TRASH", "CATEGORY_PROMOTIONS")), gmail.toMap())
        assertEquals(emptyList(), moved.all())
    }

    @Test
    fun `read marks every message read, unread only the latest, in Gmail and then in Mail`() {
        assertTrue(shown().unread == true)
        changes().apply(thread, ThreadChange(unread = false))
        assertTrue(gmail.values.none { "UNREAD" in it })
        assertFalse(shown().unread == true)
        changes().apply(thread, ThreadChange(unread = true))
        assertEquals(setOf("gm2"), gmail.filterValues { "UNREAD" in it }.keys)
        assertTrue(shown().unread == true)
    }

    @Test
    fun `junk takes it out of the Inbox into Spam, and not junk (its Undo) brings it back`() {
        changes().apply(thread, ThreadChange(mailbox = "spam"))
        assertTrue(gmail.values.all { "SPAM" in it && "INBOX" !in it })
        assertEquals("spam", shown().mailbox)
        changes().apply(thread, ThreadChange(mailbox = "inbox"))
        assertTrue(gmail.values.all { "INBOX" in it && "SPAM" !in it })
        assertEquals("inbox", shown().mailbox)
        // Archived from Spam: out of Spam too, not left there.
        changes().apply(thread, ThreadChange(mailbox = "spam"))
        changes().apply(thread, ThreadChange(mailbox = "archive"))
        assertTrue(gmail.values.all { "INBOX" !in it && "SPAM" !in it })
        assertEquals("archive", shown().mailbox)
    }

    @Test
    fun `a flag stars the latest message, and unflagging unstars every one`() {
        gmail.getValue("gm1").add("STARRED")
        changes().apply(thread, ThreadChange(flagged = true))
        assertEquals(setOf("gm1", "gm2"), gmail.filterValues { "STARRED" in it }.keys)
        changes().apply(thread, ThreadChange(flagged = false))
        assertTrue(gmail.values.none { "STARRED" in it })
        assertFalse(shown().flagged == true)
    }

    @Test
    fun `unread and a flag go on the latest message received or sent, not a draft, which goes when it is sent or discarded`() {
        gmail["gm3"] = mutableSetOf("DRAFT")
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("gm3", "gt1", listOf("DRAFT"), "s", 3000, 100, "text/plain", mapOf("from" to "me@example.com", "to" to "tess@example.org", "subject" to "Re: Saturday")))))
        changes().apply(thread, ThreadChange(unread = true, flagged = true))
        assertEquals(setOf("gm2"), gmail.filterValues { "STARRED" in it }.keys)
        assertTrue("UNREAD" !in gmail.getValue("gm3"))
    }

    @Test
    fun `a conversation split off a Gmail thread is changed a message at a time, the rest of Gmail's thread left alone`() {
        val split = (store.splitOff(Ids.message(acct, "gm2")) as MailStore.SplitResult.Done).split
        val part = org.liberationdata.mail.store.Splits.part(thread, split)
        changes().apply(part, ThreadChange(mailbox = "archive", unread = false))
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), gmail.getValue("gm1"))
        assertEquals(setOf("CATEGORY_PROMOTIONS"), gmail.getValue("gm2"))
        assertEquals("archive", store.thread(part)!!.mailbox)
        assertEquals("inbox", shown().mailbox)
        changes().apply(part, ThreadChange(mailbox = "trash"))
        changes().apply(part, ThreadChange(mailbox = "inbox"))
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), gmail.getValue("gm2"))
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), gmail.getValue("gm1"))
        assertTrue(requests.none { it.startsWith("POST /threads/") }, "never Gmail's whole thread: ${requests}")
        val writes = requests.filter { !it.startsWith("GET ") }.toSet()
        assertEquals(setOf("POST /messages/gm2/modify", "POST /messages/gm2/trash", "POST /messages/gm2/untrash"), writes)
        assertTrue(writes.all { w -> GmailClient.WRITES.any { it.matches(w) } })
        // Gmail's thread itself, while split, is changed a message at a time too.
        changes().apply(thread, ThreadChange(mailbox = "archive"))
        assertEquals(setOf("CATEGORY_PROMOTIONS"), gmail.getValue("gm1"))
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), gmail.getValue("gm2"))
    }

    @Test
    fun `a message listed and not fetched yet, in a Gmail thread split here, is left alone until it is on its side (#473)`() {
        store.splitOff(Ids.message(acct, "gm2"))
        gmail["gm3"] = mutableSetOf("INBOX", "UNREAD")
        store.saveStubs(acct, listOf(org.liberationdata.mail.store.MessageNode(id = Ids.message(acct, "gm3"), account = acct, providerId = "gm3", threadId = thread)))
        for (change in listOf(ThreadChange(unread = false, flagged = true), ThreadChange(mailbox = "archive"), ThreadChange(mailbox = "spam"), ThreadChange(mailbox = "inbox"), ThreadChange(mailbox = "trash"))) {
            val did = mutableListOf<Did>()
            changes().apply(thread, change, null) { did += it }
            assertEquals(setOf("INBOX", "UNREAD"), gmail.getValue("gm3"), "$change")
            assertTrue(did.none { it.providerId == "gm3" }, "$change")
        }
        assertTrue(requests.none { it.startsWith("POST /threads/") }, "$requests")
    }

    @Test
    fun `archive, trash and back to the Inbox`() {
        changes().apply(thread, ThreadChange(mailbox = "archive"))
        assertTrue(gmail.values.none { "INBOX" in it })
        assertEquals("archive", shown().mailbox)
        changes().apply(thread, ThreadChange(mailbox = "trash"))
        assertEquals("trash", shown().mailbox)
        changes().apply(thread, ThreadChange(mailbox = "inbox"))
        assertTrue(gmail.values.all { "INBOX" in it && "TRASH" !in it })
        assertEquals("inbox", shown().mailbox)
        assertEquals(listOf("POST /threads/gt1/untrash", "POST /threads/gt1/modify"), requests.filter { it.startsWith("POST") }.drop(2))
    }

    @Test
    fun `out of Quiet into Primary, and back as a newsletter`() {
        assertEquals("newsletter", shown().quiet)
        changes().apply(thread, ThreadChange(quiet = "none"))
        assertTrue(gmail.values.all { "CATEGORY_PERSONAL" in it && "CATEGORY_PROMOTIONS" !in it })
        assertNull(shown().quiet)
        changes().apply(thread, ThreadChange(quiet = "newsletter"))
        assertTrue(gmail.values.all { "CATEGORY_PROMOTIONS" in it && "CATEGORY_PERSONAL" !in it })
        assertEquals("newsletter", shown().quiet)
    }

    @Test
    fun `a change Gmail refuses says so, and Mail shows what Gmail holds`() {
        refuse["POST /threads/gt1/modify"] = 400
        val e = assertFailsWith<ChangeFailedException> { changes().apply(thread, ThreadChange(mailbox = "archive")) }
        assertTrue("HTTP 400" in e.message!!)
        assertFalse(e.gone)
        // The sign-in withdrawn: left to the API, which says to sign in again.
        refuse["POST /threads/gt1/modify"] = 401
        assertEquals(401, assertFailsWith<GmailException> { changes().apply(thread, ThreadChange(mailbox = "archive")) }.status)
        assertEquals("inbox", shown().mailbox)
        refuse["POST /threads/gt1/trash"] = 404
        assertEquals("That conversation is gone from Gmail.", assertFailsWith<ChangeFailedException> { changes().apply(thread, ThreadChange(mailbox = "trash")) }.also { assertTrue(it.gone) }.message)
    }

    @Test
    fun `a server error is tried again, as a label change can be made twice`() {
        var first = true
        refuse["POST /threads/gt1/modify"] = 503
        Thread { Thread.sleep(300); refuse.remove("POST /threads/gt1/modify"); first = false }.start()
        changes().apply(thread, ThreadChange(mailbox = "archive"))
        assertFalse(first)
        assertEquals("archive", shown().mailbox)
    }

    @Test
    fun `a dropped connection is tried again, as a label change can be made twice`() {
        drop += "POST /threads/gt1/modify"
        changes().apply(thread, ThreadChange(mailbox = "archive"))
        assertEquals(2, requests.count { it == "POST /threads/gt1/modify" })
        assertTrue(gmail.values.none { "INBOX" in it })
        assertEquals("archive", shown().mailbox)
    }

    @Test
    fun `no call to Gmail goes on past the deadline, so none lands after the window put the thread back`() {
        hang += "POST /threads/gt1/modify"
        val started = System.nanoTime()
        val e = assertFailsWith<ChangeFailedException> {
            changes().apply(thread, ThreadChange(mailbox = "archive", unread = false), deadline = started + 300_000_000L)
        }
        assertEquals(ThreadChanges.TOO_SLOW, e.message)
        // Each try waits for its answer only until the deadline, and a backoff never past it: no 60 s timeouts.
        assertTrue(System.nanoTime() - started < 5_000_000_000L)
        // The labels are still read back: Mail shows what Gmail holds.
        assertEquals("GET /threads/gt1", requests.last())
        assertEquals("inbox", shown().mailbox)
        assertEquals(1, requests.count { it == "POST /threads/gt1/modify" })
    }

    @Test
    fun `every write it makes is one the client lists, and none deletes`() {
        val c = changes()
        c.apply(thread, ThreadChange(unread = false, flagged = true, mailbox = "trash"))
        c.apply(thread, ThreadChange(unread = true, flagged = false, mailbox = "inbox", quiet = "none"))
        val writes = requests.filter { !it.startsWith("GET ") }.toSet()
        assertEquals(setOf("POST /threads/gt1/modify", "POST /messages/gm2/modify", "POST /threads/gt1/trash", "POST /threads/gt1/untrash"), writes)
        assertTrue(writes.all { w -> GmailClient.WRITES.any { it.matches(w) } })
        assertTrue(requests.none { it.startsWith("DELETE") || "/delete" in it || "batchDelete" in it })
    }

    @Test
    fun `no id can make a write's path name another call`() {
        fun allowed(w: String) = GmailClient.WRITES.any { it.matches(w) }
        assertTrue(allowed("POST /threads/18c2f0a9b/modify") && allowed("POST /messages/18c2f0a9b/modify"))
        // A message to the Trash and back, for a thread split here: Gmail empties the Trash, Mail deletes nothing.
        assertTrue(allowed("POST /messages/18c2f0a9b/trash") && allowed("POST /messages/18c2f0a9b/untrash"))
        for (w in listOf(
            "POST /threads/../modify", "POST /messages/./modify", "POST /threads/%2E%2E/trash", "POST /messages/a%2Fb/modify",
            "POST /threads/x/modify/../../messages/send", "POST /messages/x/send", "POST /threads/x/delete", "POST /messages/x/delete",
            "POST /messages/../threads/x/trash", "POST /messages/x/trash/../../send",
        )) assertFalse(allowed(w), w)
    }

    @Test
    fun `labels a sync writes while the change's are read back are not written over with the older answer`() {
        // Read back, then before that answer is written: the message is starred in Gmail, and a sync writes it so.
        afterRead = {
            afterRead = null
            gmail.getValue("gm2").add("STARRED")
            store.setLabels(acct, mapOf(Ids.message(acct, "gm2") to gmail.getValue("gm2").toSet()))
        }
        changes().apply(thread, ThreadChange(mailbox = "archive"))
        assertTrue(gmail.values.none { "INBOX" in it })
        // The newer labels stay; the message the sync didn't write has the read-back answer.
        assertEquals(setOf("UNREAD", "CATEGORY_PROMOTIONS", "STARRED"), store.labelsOf(listOf(Ids.message(acct, "gm2"))).values.single())
        assertEquals(setOf("CATEGORY_PROMOTIONS"), store.labelsOf(listOf(Ids.message(acct, "gm1"))).values.single())
        assertTrue(shown().flagged == true)
    }

    @Test
    fun `a message a sync fetches while the change's labels are read back is not written over with the older answer`() {
        // As above, but the sync fetches the message whole (one it is to fetch anyway: its label changes are left to that).
        afterRead = {
            afterRead = null
            gmail.getValue("gm2").add("STARRED")
            val m = GmailMessage("gm2", "gt1", gmail.getValue("gm2").toList(), "s", 2000, 100, "text/plain", mapOf("from" to "Tess <tess@example.org>", "to" to "me@example.com", "subject" to "Saturday"))
            store.saveFetched(acct, listOf(Mapping.parse(acct, m)))
        }
        changes().apply(thread, ThreadChange(mailbox = "archive"))
        assertEquals(setOf("UNREAD", "CATEGORY_PROMOTIONS", "STARRED"), store.labelsOf(listOf(Ids.message(acct, "gm2"))).values.single())
        assertTrue(shown().flagged == true)
    }

    @Test
    fun `labels a sync writes before the change's are read back are written over with the newer answer`() {
        // The change made, then before it is read back: a sync writes what it read of Gmail before the change.
        afterModify = {
            afterModify = null
            store.setLabels(acct, mapOf(Ids.message(acct, "gm2") to setOf("INBOX", "UNREAD", "CATEGORY_PROMOTIONS")))
        }
        changes().apply(thread, ThreadChange(mailbox = "archive"))
        assertEquals(setOf("UNREAD", "CATEGORY_PROMOTIONS"), store.labelsOf(listOf(Ids.message(acct, "gm2"))).values.single())
        assertEquals("archive", shown().mailbox)
    }

    /** Makes [change], and gives what it did, for [ThreadChanges.undo]. */
    private fun done(change: ThreadChange, changes: ThreadChanges = changes()): List<Did> = mutableListOf<Did>().also { did -> changes.apply(thread, change, null) { did += it } }

    /** A message come to the thread since, in Gmail and here. */
    private fun arrives(id: String, vararg labels: String) {
        gmail[id] = labels.toMutableSet()
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage(id, "gt1", labels.toList(), "s", 3000, 100, "text/plain", mapOf("from" to "Tess <tess@example.org>", "to" to "me@example.com", "subject" to "Re: Saturday")))))
    }

    @Test
    fun `Undo puts back each message as it was, and leaves alone a reply that came since (#337)`() {
        gmail["gm1"] = mutableSetOf("SENT")
        gmail["gm2"] = mutableSetOf("INBOX", "UNREAD", "STARRED", "CATEGORY_UPDATES")
        store.setLabels(acct, gmail.mapKeys { Ids.message(acct, it.key) }.mapValues { it.value.toSet() })
        val was = gmail.mapValues { it.value.toSet() }
        for (change in listOf(ThreadChange(mailbox = "archive"), ThreadChange(mailbox = "trash"), ThreadChange(mailbox = "spam"), ThreadChange(unread = false), ThreadChange(unread = true), ThreadChange(flagged = false), ThreadChange(flagged = true), ThreadChange(quiet = "none"), ThreadChange(quiet = "newsletter"))) {
            val did = done(change)
            arrives("gm3", "INBOX", "UNREAD", "STARRED", "CATEGORY_PROMOTIONS")
            changes().undo(did)
            assertEquals(was + ("gm3" to setOf("INBOX", "UNREAD", "STARRED", "CATEGORY_PROMOTIONS")), gmail.mapValues { it.value.toSet() }, "$change")
            assertEquals(was["gm2"], store.messages(listOf(Ids.message(acct, "gm2"))).single().labelIds.orEmpty().toSet(), "$change")
            gmail.remove("gm3")
            store.deleteMessages(listOf(Ids.message(acct, "gm3")))
        }
        assertTrue(requests.filter { !it.startsWith("GET ") }.all { w -> GmailClient.WRITES.any { it.matches(w) } })
    }

    @Test
    fun `Undo of a message brought back from the Trash trashes it again, and only it`() {
        gmail.getValue("gm2").apply { clear(); add("TRASH") }
        store.setLabels(acct, mapOf(Ids.message(acct, "gm1") to setOf("TRASH"), Ids.message(acct, "gm2") to setOf("TRASH")))
        gmail.getValue("gm1").apply { clear(); add("TRASH") }
        val did = done(ThreadChange(mailbox = "inbox"))
        arrives("gm3", "INBOX")
        changes().undo(did)
        assertEquals(setOf("gm1", "gm2"), gmail.filterValues { "TRASH" in it }.keys)
        assertEquals(setOf("INBOX"), gmail.getValue("gm3").toSet())
    }

    @Test
    fun `two steps on a thread are taken back one at a time, the last first`() {
        val was = gmail.mapValues { it.value.toSet() }
        val first = done(ThreadChange(mailbox = "archive"))
        val between = gmail.mapValues { it.value.toSet() }
        val second = done(ThreadChange(mailbox = "trash"))
        changes().undo(second)
        assertEquals(between, gmail.mapValues { it.value.toSet() })
        changes().undo(first)
        assertEquals(was, gmail.mapValues { it.value.toSet() })
    }

    @Test
    fun `Undo leaves a message where it was moved since and says so, but takes back the rest (#353)`() {
        val did = done(ThreadChange(mailbox = "archive", unread = false))
        gmail.getValue("gm2").add("TRASH")
        store.setLabels(acct, mapOf(Ids.message(acct, "gm2") to gmail.getValue("gm2").toSet()))
        assertEquals(Steps.MOVED_SINCE, assertFailsWith<ChangeFailedException> { changes().undo(did) }.message)
        assertEquals(setOf("INBOX", "CATEGORY_PROMOTIONS"), gmail.getValue("gm1").toSet())
        assertEquals(setOf("TRASH", "UNREAD", "CATEGORY_PROMOTIONS"), gmail.getValue("gm2").toSet())
    }

    @Test
    fun `Undo of a change whose answer was lost takes it back, and of one never made changes nothing`() {
        val was = gmail.mapValues { it.value.toSet() }
        val did = mutableListOf<Did>()
        // Made in Gmail, then said to have failed.
        refuse["POST /threads/gt1/modify"] = 500
        assertFailsWith<ChangeFailedException> { changes().apply(thread, ThreadChange(mailbox = "archive"), null) { did += it } }
        changes().undo(did)
        assertEquals(was, gmail.mapValues { it.value.toSet() })
        gmail.values.forEach { it.remove("INBOX") }
        store.setLabels(acct, gmail.mapKeys { Ids.message(acct, it.key) }.mapValues { it.value.toSet() })
        changes().undo(did)
        assertEquals(was, gmail.mapValues { it.value.toSet() })
    }

    @Test
    fun `Undo puts back what is left when a message was deleted since, and says so only when all are`() {
        val did = done(ThreadChange(mailbox = "archive"))
        store.deleteMessages(listOf(Ids.message(acct, "gm2")))
        changes().undo(did)
        assertTrue("INBOX" in gmail.getValue("gm1"))
        store.deleteMessages(listOf(Ids.message(acct, "gm1")))
        assertFailsWith<ChangeFailedException> { changes().undo(did) }
    }

    @Test
    fun `Not junk puts it in the Inbox's Primary tab, whatever tab Gmail had it in, and Undo back in Spam in that one (#850)`() {
        done(ThreadChange(mailbox = "spam"))
        assertEquals(mapOf("gm1" to setOf("SPAM", "CATEGORY_PROMOTIONS"), "gm2" to setOf("SPAM", "UNREAD", "CATEGORY_PROMOTIONS")), gmail.mapValues { it.value.toSet() })
        assertEquals("spam", store.thread(thread)!!.mailbox)
        // What the window sends for a move to the Inbox from anywhere but there: out of Quiet too.
        val did = done(ThreadChange(mailbox = "inbox", quiet = "none"))
        assertEquals(mapOf("gm1" to setOf("INBOX", "CATEGORY_PERSONAL"), "gm2" to setOf("INBOX", "UNREAD", "CATEGORY_PERSONAL")), gmail.mapValues { it.value.toSet() })
        assertEquals("inbox" to null, store.thread(thread)!!.let { it.mailbox to it.quiet })
        changes().undo(did)
        assertEquals(mapOf("gm1" to setOf("SPAM", "CATEGORY_PROMOTIONS"), "gm2" to setOf("SPAM", "UNREAD", "CATEGORY_PROMOTIONS")), gmail.mapValues { it.value.toSet() })
    }

    @Test
    fun `Undo of Move to Trash, or Junk, brings out a reply Gmail moved with the thread before Mail had it, synced since or not`() {
        for ((synced, mailbox) in listOf(false to "trash", false to "spam", true to "trash", true to "spam")) {
            store.deleteMessages(listOf(Ids.message(acct, "gm3")))
            gmail["gm3"] = mutableSetOf("INBOX", "UNREAD")
            val did = done(ThreadChange(mailbox = mailbox))
            assertTrue(mailbox.uppercase() in gmail.getValue("gm3"))
            if (synced) arrives("gm3", *gmail.getValue("gm3").toTypedArray())
            changes().undo(did)
            assertEquals(emptySet(), gmail.filterValues { "TRASH" in it }.keys, "synced $synced")
            // In the Inbox again, not archived unseen.
            assertEquals(setOf("INBOX", "UNREAD"), gmail.getValue("gm3").toSet(), "synced $synced")
        }
    }

    @Test
    fun `Undo of Move to Trash, or Junk, brings out a reply a sync stored, as it was before, while the thread was moved`() {
        for (mailbox in listOf("trash", "spam")) {
            store.deleteMessages(listOf(Ids.message(acct, "gm3")))
            gmail["gm3"] = mutableSetOf("INBOX", "UNREAD")
            // Between Gmail's being asked and the move: Mail has it in the Inbox until the next sync.
            afterRead = { afterRead = null; arrives("gm3", "INBOX", "UNREAD") }
            val did = done(ThreadChange(mailbox = mailbox))
            assertTrue(mailbox.uppercase() in gmail.getValue("gm3"))
            changes().undo(did)
            assertEquals(setOf("INBOX", "UNREAD"), gmail.getValue("gm3").toSet(), mailbox)
        }
    }

    @Test
    fun `Undo of Move to Trash leaves there what the person had trashed in Gmail before Mail heard of it`() {
        // gm0: not here yet (the first sync hasn't come to it). gm1: here, still in the Inbox as far as Mail knows.
        gmail["gm0"] = mutableSetOf("TRASH")
        gmail["gm1"] = mutableSetOf("TRASH")
        val did = done(ThreadChange(mailbox = "trash"))
        changes().undo(did)
        assertEquals(setOf("gm0", "gm1"), gmail.filterValues { "TRASH" in it }.keys)
        assertEquals(setOf("INBOX", "UNREAD", "CATEGORY_PROMOTIONS"), gmail.getValue("gm2").toSet())
    }

    @Test
    fun `Undo in a split-off conversation leaves in the Trash what the person had put there before Mail heard of it`() {
        val split = (store.splitOff(Ids.message(acct, "gm2")) as MailStore.SplitResult.Done).split
        gmail["gm2"] = mutableSetOf("TRASH")
        gmail["gm3"] = mutableSetOf("INBOX")
        val did = mutableListOf<Did>()
        changes().apply(org.liberationdata.mail.store.Splits.part(thread, split), ThreadChange(mailbox = "trash"), null) { did += it }
        changes().undo(did)
        assertEquals(setOf("TRASH"), gmail.getValue("gm2").toSet())
        assertEquals(setOf("INBOX"), gmail.getValue("gm3").toSet())
    }

    @Test
    fun `Undo leaves a message where another device moved it and says so, though Mail hasn't heard of it yet (#353)`() {
        val did = done(ThreadChange(mailbox = "archive"))
        gmail.getValue("gm2").add("TRASH")
        assertEquals(Steps.MOVED_SINCE, assertFailsWith<ChangeFailedException> { changes().undo(did) }.message)
        assertTrue("INBOX" in gmail.getValue("gm1"))
        assertEquals(setOf("TRASH", "UNREAD", "CATEGORY_PROMOTIONS"), gmail.getValue("gm2").toSet())
        // The window shows it where it is.
        assertEquals(gmail.getValue("gm2").toSet(), store.messages(listOf(Ids.message(acct, "gm2"))).single().labelIds!!.toSet())
    }

    @Test
    fun `nothing is said of a message another device put back already, nor of one moved since a step that only marked it (#353)`() {
        val archived = done(ThreadChange(mailbox = "archive"))
        gmail.getValue("gm2").add("INBOX")
        changes().undo(archived)
        assertTrue(gmail.values.all { "INBOX" in it })
        val read = done(ThreadChange(unread = false))
        gmail.getValue("gm2").add("TRASH")
        changes().undo(read)
        assertEquals(setOf("TRASH", "UNREAD"), gmail.getValue("gm2").toSet() intersect setOf("TRASH", "UNREAD"))
    }

    @Test
    fun `Undo of Move to Trash brings out a reply listed since but not fetched yet`() {
        gmail["gm3"] = mutableSetOf("INBOX", "UNREAD")
        val did = done(ThreadChange(mailbox = "trash"))
        store.saveStubs(acct, listOf(org.liberationdata.mail.store.MessageNode(id = Ids.message(acct, "gm3"), account = acct, providerId = "gm3", threadId = thread)))
        changes().undo(did)
        assertEquals(setOf("INBOX", "UNREAD"), gmail.getValue("gm3").toSet())
    }

    @Test
    fun `Undo of a step on a thread split since takes back each part`() {
        val was = gmail.mapValues { it.value.toSet() }
        val did = done(ThreadChange(mailbox = "trash"))
        val split = (store.splitOff(Ids.message(acct, "gm2")) as MailStore.SplitResult.Done).split
        changes().undo(did)
        assertEquals(was, gmail.mapValues { it.value.toSet() })
        assertEquals(listOf("inbox", "inbox"), listOf(thread, org.liberationdata.mail.store.Splits.part(thread, split)).map { store.thread(it)!!.mailbox })
    }

    @Test
    fun `Undo puts back the rest when Gmail no longer has one message, though Mail still does, and says so when it has none`() {
        val did = done(ThreadChange(mailbox = "archive"))
        gmail.remove("gm2")
        changes().undo(did)
        assertTrue("INBOX" in gmail.getValue("gm1"))
        gmail.remove("gm1")
        assertEquals("That conversation is gone from Gmail.", assertFailsWith<ChangeFailedException> { changes().undo(did) }.also { assertTrue(it.gone) }.message)
    }

    @Test
    fun `Undo takes back a change that was made though neither its answer nor Gmail's labels came`() {
        val was = gmail.mapValues { it.value.toSet() }
        val did = mutableListOf<Did>()
        refuse["POST /threads/gt1/modify"] = 400
        refuse["GET /threads/gt1"] = 400
        assertFailsWith<ChangeFailedException> { changes().apply(thread, ThreadChange(mailbox = "archive"), null) { did += it } }
        gmail.values.forEach { it.remove("INBOX") }
        assertEquals("inbox", shown().mailbox)
        refuse.clear()
        changes().undo(did)
        assertEquals(was, gmail.mapValues { it.value.toSet() })
    }

    @Test
    fun `Undo in a conversation split off a Gmail thread leaves the rest of Gmail's thread alone`() {
        val split = (store.splitOff(Ids.message(acct, "gm2")) as MailStore.SplitResult.Done).split
        val part = org.liberationdata.mail.store.Splits.part(thread, split)
        val was = gmail.mapValues { it.value.toSet() }
        for (mailbox in listOf("archive", "trash")) {
            val did = mutableListOf<Did>()
            changes().apply(part, ThreadChange(mailbox = mailbox), null) { did += it }
            assertEquals(listOf("gm2"), did.map { it.providerId }, mailbox)
            changes().undo(did)
            assertEquals(was, gmail.mapValues { it.value.toSet() }, mailbox)
        }
    }

    @Test
    fun `the steps kept are the latest, each thread's apart, and one taken back has nothing more to take back`() {
        val steps = Steps(most = 2)
        val d = Did("m", "p")
        steps.begin("a", "t1")(d)
        steps.begin("a", "t2")
        assertEquals(listOf(d), steps.of("a", "t1"))
        assertEquals(emptyList(), steps.of("a", "t2"))
        assertEquals(null, steps.of("a", "t3"))
        steps.undone("a", "t1")
        assertEquals(emptyList(), steps.of("a", "t1"))
        steps.begin("b", "t1")
        steps.begin("c", "t1")
        assertEquals(null, steps.of("a", "t1"))
        assertEquals(emptyList(), steps.of("b", "t1"))
    }
}
