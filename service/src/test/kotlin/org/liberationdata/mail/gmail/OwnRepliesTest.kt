package org.liberationdata.mail.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which arriving messages count as the user's own replies, against a made-up Gmail that records each mark-read. */
class OwnRepliesTest {
    private val json = jacksonObjectMapper()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val dir = Files.createTempDirectory("own-replies-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val work = Ids.account("me@work.example")
    private val own = setOf("me@work.example", "me@home.example")
    /** "id: removed labels" for every messages.modify. */
    private val marked = Collections.synchronizedList(mutableListOf<String>())
    private var enabled = true
    private var ownAddresses: () -> Set<String> = { own }
    /** Ids Gmail answers 404 for (gone since). */
    private val failing = mutableSetOf<String>()
    /** Gmail's threads with the messages in each, when they came and any label; and those asked for. */
    private val threads = mutableMapOf<String, List<Triple<String, Long, String?>>>()
    private val asked = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var onAsk: () -> Unit = {}
    private val logged = Collections.synchronizedList(mutableListOf<String>())

    init {
        server.createContext("/gmail") { ex ->
            ex.use {
                val id = ex.requestURI.path.split('/')[3]
                if (id in failing) {
                    ex.sendResponseHeaders(404, 2)
                    ex.responseBody.use { it.write("{}".toByteArray()) }
                    return@use
                }
                if (ex.requestMethod == "GET") {
                    asked += id
                    onAsk()
                    val body = json.writeValueAsBytes(mapOf("messages" to threads[id].orEmpty().map { (m, at, label) -> mapOf("id" to m, "labelIds" to listOfNotNull(label), "internalDate" to "$at") }))
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                    return@use
                }
                marked += "$id: " + json.readValue<Map<String, List<String>>>(ex.requestBody.readAllBytes())["removeLabelIds"].orEmpty().joinToString()
                ex.sendResponseHeaders(200, 2)
                ex.responseBody.use { it.write("{}".toByteArray()) }
            }
        }
        server.start()
        store.saveAccount(AccountNode(id = work, provider = "gmail", email = "me@work.example"))
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        store.close()
    }

    private fun msg(id: String, thread: String, at: Long, from: String, to: String, cc: String? = null, labels: List<String> = listOf("INBOX", "UNREAD"), answers: String? = null) =
        Mapping.parse(work, GmailMessage(id, thread, labels, "s", at, 100, "text/plain", listOfNotNull("from" to from, "to" to to, cc?.let { "cc" to it }, answers?.let { "in-reply-to" to it }).toMap() + ("subject" to "Saturday")))

    /** Stores [earlier] as already there, then [arriving] as the sync would, and tells the rule. */
    private fun arrive(earlier: List<ParsedMessage>, arriving: List<ParsedMessage>) {
        if (earlier.isNotEmpty()) store.saveFetched(work, earlier)
        store.saveFetched(work, arriving)
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        val gmail = GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
        OwnReplies(store, gmail, own = ownAddresses, enabled = { enabled }, log = { logged += it }).arrived(work, arriving)
    }

    private val rosemary = "Rosemary <rosemary@example.org>"

    @Test
    fun `my reply from my other account, with someone else on it, arrives read, in Gmail and in Mail`() {
        arrive(
            listOf(msg("g1", "t1", 1000, rosemary, "me@work.example", labels = listOf("INBOX"))),
            listOf(msg("g2", "t1", 2000, "Me <me@home.example>", rosemary, cc = "me@work.example")),
        )
        assertEquals(listOf("g2: UNREAD"), marked)
        assertTrue("UNREAD" !in store.labelsOf(listOf(Ids.message(work, "g2"))).values.single())
        assertEquals(false, store.thread(Ids.thread(work, "t1"))!!.unread)
    }

    @Test
    fun `a note to myself stays unread, and so does my reply to it`() {
        arrive(emptyList(), listOf(msg("n1", "t2", 1000, "me@home.example", "me@work.example")))
        arrive(emptyList(), listOf(msg("n2", "t2", 2000, "me@home.example", "me@work.example", cc = "ME@HOME.EXAMPLE")))
        assertEquals(emptyList(), marked)
    }

    @Test
    fun `a first message from me to someone else stays unread, as it is not a reply`() {
        arrive(emptyList(), listOf(msg("f1", "t3", 1000, "me@home.example", "me@work.example", cc = rosemary)))
        assertEquals(emptyList(), marked)
    }

    @Test
    fun `mail from anyone else stays unread, and mail already read is left alone`() {
        arrive(
            listOf(msg("g1", "t1", 1000, "me@home.example", rosemary)),
            listOf(
                msg("g2", "t1", 2000, rosemary, "me@home.example"),
                msg("g3", "t1", 3000, "me@home.example", rosemary, labels = listOf("INBOX")),
            ),
        )
        assertEquals(emptyList(), marked)
    }

    @Test
    fun `with the setting off, nothing is marked`() {
        enabled = false
        arrive(
            listOf(msg("g1", "t1", 1000, rosemary, "me@work.example")),
            listOf(msg("g2", "t1", 2000, "me@home.example", rosemary)),
        )
        assertEquals(emptyList(), marked)
    }

    @Test
    fun `a reply that arrives with the message it answers still counts`() {
        arrive(emptyList(), listOf(msg("g1", "t1", 1000, rosemary, "me@work.example"), msg("g2", "t1", 2000, "me@home.example", rosemary)))
        assertEquals(listOf("g2: UNREAD"), marked)
    }

    private fun listed(id: String, thread: String) =
        store.saveStubs(work, listOf(MessageNode(id = Ids.message(work, id), account = work, providerId = id, threadId = Ids.thread(work, thread), listOrder = 0, listedIn = "1")))

    @Test
    fun `a reply that arrives during a first sync counts, though what it answers is only listed yet`() {
        listed("g1", "t1")
        arrive(emptyList(), listOf(msg("g2", "t1", 2000, "me@home.example", rosemary, answers = "<g1@example.org>"), msg("f1", "t3", 2000, "me@home.example", rosemary)))
        assertEquals(listOf("g2: UNREAD"), marked)
    }

    @Test
    fun `a reply that arrives while the mailbox is still listed counts, though what it answers isn't even listed yet`() {
        store.saveAccount(store.account(work)!!.copy(phase = "listing"))
        threads += mapOf("t1" to listOf(Triple("g1", 1000, null), Triple("g2", 2000, "UNREAD")), "t4" to listOf(Triple("h1", 2000, "UNREAD")))
        failing += "t5"
        arrive(emptyList(), listOf(
            msg("g2", "t1", 2000, "me@home.example", rosemary, answers = "<g1@example.org>"),
            // What these answer isn't in this account, or its thread can't be read; and one answers nothing.
            msg("h1", "t4", 2000, "me@home.example", rosemary, answers = "<other@example.org>"),
            msg("i1", "t5", 2000, "me@home.example", rosemary, answers = "<gone@example.org>"),
            msg("f1", "t3", 2000, "me@home.example", rosemary),
        ))
        assertEquals(listOf("g2: UNREAD"), marked)
        assertEquals(setOf("t1", "t4"), asked.toSet())
        // Once all is listed the store says it, and Gmail isn't asked.
        store.saveAccount(store.account(work)!!.copy(phase = "fetching"))
        arrive(emptyList(), listOf(msg("h1", "t4", 2000, "me@home.example", rosemary, answers = "<other@example.org>")))
        assertEquals(2, asked.size)
    }

    @Test
    fun `while the mailbox is listed, only a message from before my reply, and no draft, makes it one, as later on`() {
        store.saveAccount(store.account(work)!!.copy(phase = "listing"))
        threads += mapOf(
            // Cc'd here in the middle of a conversation this account never had: an answer to it came since, and a draft is there.
            "t1" to listOf(Triple("g2", 2000, "UNREAD"), Triple("g3", 3000, "UNREAD")),
            "t2" to listOf(Triple("d1", 1000, "DRAFT"), Triple("h2", 2000, "UNREAD")),
            "t3" to listOf(Triple("i1", 1000, null), Triple("i2", 2000, "UNREAD"), Triple("i3", 3000, "UNREAD")),
        )
        arrive(emptyList(), listOf(
            msg("g2", "t1", 2000, "me@home.example", rosemary, answers = "<g1@example.org>"),
            msg("h2", "t2", 2000, "me@home.example", rosemary, answers = "<h1@example.org>"),
            // Two of mine at once, to a message not listed yet: both, and Gmail is asked once.
            msg("i2", "t3", 2000, "me@home.example", rosemary, answers = "<i1@example.org>"),
            msg("i3", "t3", 3000, "me@home.example", rosemary, answers = "<i2@example.org>"),
        ))
        assertEquals(listOf("i2: UNREAD", "i3: UNREAD"), marked)
        assertEquals(listOf("t1", "t2", "t3"), asked)
    }

    @Test
    fun `stopped while Gmail is asked what my replies answer, nothing more is asked, nor marked`() {
        store.saveAccount(store.account(work)!!.copy(phase = "listing"))
        for (i in 1..5) threads["t$i"] = listOf(Triple("a$i", 1000, null), Triple("b$i", 2000, "UNREAD"))
        val sync = Thread.currentThread()
        onAsk = { if (asked.size == 2) sync.interrupt() }
        arrive(emptyList(), (1..5).map { msg("b$it", "t$it", 2000, "me@home.example", rosemary, answers = "<a$it@example.org>") })
        assertEquals(listOf("t1", "t2"), asked)
        assertEquals(emptyList(), marked)
    }

    @Test
    fun `a first message from me stays unread though an answer to it is listed and not fetched yet`() {
        listed("g2", "t1")
        arrive(emptyList(), listOf(msg("g1", "t1", 1000, "me@home.example", "me@work.example", cc = rosemary)))
        assertEquals(emptyList(), marked)
    }

    @Test
    fun `threads with messages to come are found by index, as a first sync's store may hold 100,000 stubs`() {
        val plan = store.planOf(MailStore.THREADS_TO_COME, mapOf("ids" to listOf("a", "b")))
        assertTrue(plan.any { it.trim().startsWith("SEARCH") && "USING INDEX" in it }, plan.joinToString("\n"))
        assertTrue(plan.none { it.trim().startsWith("SCAN n") }, plan.joinToString("\n"))
    }

    @Test
    fun `a reply from me that Gmail put in Spam or Trash is left alone, as a spoof of my address would be there`() {
        arrive(
            listOf(msg("g1", "t1", 1000, rosemary, "me@work.example", labels = listOf("INBOX"))),
            listOf(
                msg("g2", "t1", 2000, "me@home.example", rosemary, labels = listOf("SPAM", "UNREAD")),
                msg("g3", "t1", 3000, "me@home.example", rosemary, labels = listOf("TRASH", "UNREAD")),
            ),
        )
        assertEquals(emptyList(), marked)
    }

    @Test
    fun `a mark-read Gmail refuses is left unread and not counted, and a failure never reaches the sync`() {
        failing += "g2"
        arrive(
            listOf(msg("g1", "t1", 1000, rosemary, "me@work.example", labels = listOf("INBOX"))),
            listOf(msg("g2", "t1", 2000, "me@home.example", rosemary), msg("g3", "t1", 3000, "me@home.example", rosemary)),
        )
        assertTrue("UNREAD" in store.labelsOf(listOf(Ids.message(work, "g2"))).values.single())
        assertTrue("UNREAD" !in store.labelsOf(listOf(Ids.message(work, "g3"))).values.single())
        assertEquals("Marked 1 own reply read in me@work.example", logged.last())

        ownAddresses = { throw IllegalStateException("accounts.json damaged") }
        arrive(emptyList(), listOf(msg("g4", "t1", 4000, "me@home.example", rosemary)))
        assertTrue(logged.last().startsWith("Couldn't look for own replies"), logged.last())
    }
}
