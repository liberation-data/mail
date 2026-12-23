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
    private fun arrive(earlier: List<ParsedMessage>, arriving: List<ParsedMessage>, stored: Boolean = false) {
        if (earlier.isNotEmpty()) store.saveFetched(work, earlier)
        if (!stored) store.saveFetched(work, arriving)
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        val gmail = GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail")
        OwnReplies(store, gmail, own = ownAddresses, enabled = { enabled }, log = { logged += it }).arrived(work, arriving)
    }

    private val rosemary = "Rosemary <rosemary@example.org>"

    @Test
    fun `my reply arrives read when all that came before it in Gmail's thread was moved to a new conversation (#35)`() {
        // The thread t2 is a reply Gmail split off t1: joined to it by its headers, so it can be moved.
        store.saveFetched(work, listOf(
            msg("g1", "t1", 1000, rosemary, "me@work.example").let { it.copy(node = it.node.copy(messageId = "g1@x")) },
            msg("g2", "t2", 2000, rosemary, "me@work.example", answers = "<g1@x>").let { it.copy(node = it.node.copy(messageId = "g2@x")) },
        ))
        assertTrue(store.splitOff(Ids.message(work, "g2")) is MailStore.SplitResult.Done)
        arrive(emptyList(), listOf(msg("g3", "t2", 3000, "Me <me@home.example>", rosemary, cc = "me@work.example")))
        assertEquals(listOf("g3: UNREAD"), marked)
    }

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

    @Test
    fun `labels another write sets while the reply is marked read are kept, not written over with what was read before`() {
        val earlier = listOf(msg("g1", "t1", 1000, rosemary, "me@work.example", labels = listOf("INBOX")))
        val reply = listOf(msg("g2", "t1", 2000, "Me <me@home.example>", rosemary, cc = "me@work.example"))
        store.saveFetched(work, earlier)
        store.saveFetched(work, reply)
        val g2 = Ids.message(work, "g2")
        // The store held by another write (the user starring the reply) as the rule comes to it, till the rule waits on it.
        var rule: Thread? = null
        store.alone {
            rule = Thread { arrive(emptyList(), reply, stored = true) }.apply { start() }
            val waiting = System.nanoTime() + 10_000_000_000
            while (!(rule!!.state == Thread.State.WAITING && rule!!.stackTrace.any { it.className.startsWith(MailStore::class.java.name) })) {
                check(System.nanoTime() < waiting) { "the rule never came to the store's lock" }
                Thread.sleep(5)
            }
            store.setLabels(work, mapOf(g2 to setOf("INBOX", "UNREAD", "STARRED")))
        }
        rule!!.join(10_000)
        assertEquals(listOf("g2: UNREAD"), marked)
        assertEquals(setOf("INBOX", "STARRED"), store.labelsOf(listOf(g2)).values.single())
    }
}
