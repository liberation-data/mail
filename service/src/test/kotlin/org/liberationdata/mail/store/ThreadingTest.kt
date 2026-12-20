package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Headers
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.gmail.withThreading
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Threads from headers, step one: each message's Message-ID, In-Reply-To and References are kept, and messages are
 * linked by them in the graph, across accounts, held or not.
 */
class ThreadingTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private val home = Ids.account("me@example.com")
    private val work = Ids.account("me@work.example")

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("threading-test")
        store = MailStore(dir.resolve("mail.db"))
        store.saveAccount(AccountNode(id = home, provider = "gmail", email = "me@example.com"))
        store.saveAccount(AccountNode(id = work, provider = "gmail", email = "me@work.example"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        store.close()
        dir.deleteRecursively()
    }

    private fun gm(id: String, thread: String, headers: Map<String, String>) =
        GmailMessage(id, thread, listOf("INBOX"), "s", 1000, 10, "text/plain", mapOf("from" to "Ada <ada@example.org>", "subject" to "Hi") + headers)

    @Test
    fun `message ids are read from their brackets, in order, each once`() {
        assertEquals(listOf("a@x", "b@y"), Headers.messageIds(" <a@x>\r\n\t<b@y> <a@x>"))
        assertEquals(listOf("a@x"), Headers.messageIds("Your message of Tuesday <a@x>"))
        assertEquals(listOf("bare@x"), Headers.messageIds(" bare@x "))
        assertEquals(emptyList(), Headers.messageIds("no id here"))
        assertEquals(emptyList(), Headers.messageIds(null))
        // The left part is compared as written.
        assertEquals(listOf("Ab@x", "ab@x"), Headers.messageIds("<Ab@x> <ab@x>"))
    }

    @Test
    fun `a reply answers its In-Reply-To, or else the last of References`() {
        val base = MessageNode(id = "n", account = home, providerId = "p", threadId = "t")
        val a = base.withThreading(mapOf("message-id" to "<r@x>", "in-reply-to" to "<p@x>", "references" to "<o@x> <q@x>"))
        assertEquals("r@x", a.messageId)
        assertEquals("p@x", a.inReplyTo)
        assertEquals(listOf("o@x", "q@x"), a.references)
        assertEquals(true, a.idsRead)
        val b = base.withThreading(mapOf("message-id" to "<r@x>", "references" to "<o@x> <q@x>"))
        assertEquals("q@x", b.inReplyTo)
        val c = base.withThreading(emptyMap())
        assertNull(c.messageId)
        assertNull(c.references)
        assertEquals(true, c.idsRead)
    }

    @Test
    fun `the same message in two accounts is one MessageId, and a reply links to what it answers even before it is held`() {
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<shared@x>", "in-reply-to" to "<first@x>", "references" to "<first@x>")))))
        assertEquals("first@x", store.answers("shared@x"))
        assertEquals(emptyList(), store.copiesOf("first@x"), "a placeholder until the first message arrives")
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w1", "wt", mapOf("message-id" to "<shared@x>", "in-reply-to" to "<first@x>")))))
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w0", "wt", mapOf("message-id" to "<first@x>")))))
        assertEquals(listOf(Ids.message(home, "h1"), Ids.message(work, "w1")).sorted(), store.copiesOf("shared@x"))
        assertEquals(listOf(Ids.message(work, "w0")), store.copiesOf("first@x"))
        // Saving again (a relabel, a resync) adds no second link.
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<shared@x>", "in-reply-to" to "<first@x>")))))
        assertEquals(2, store.copiesOf("shared@x").size)
        assertEquals("first@x", store.answers("shared@x"))
    }

    @Test
    fun `a message that names itself in In-Reply-To answers nothing`() {
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<self@x>", "in-reply-to" to "<self@x>")))))
        assertNull(store.answers("self@x"))
    }

    @Test
    fun `messages stored before Mail kept the headers are listed, and are done once read`() {
        val old = storedBefore("h9", 0)
        assertEquals(1L, store.threadingUnreadCount(home))
        val unread = store.threadingUnread(home, 10)
        assertEquals(listOf("h9"), unread.map { it.providerId })
        store.saveThreading(unread.map { it.withThreading(mapOf("message-id" to "<old@x>")) })
        assertEquals(0L, store.threadingUnreadCount(home))
        assertEquals(listOf(old.id), store.copiesOf("old@x"))
        assertTrue(store.threadingUnread(home, 10).isEmpty())
    }

    @Test
    fun `headers read again leave a message's other changes meanwhile alone, and bring back none deleted meanwhile`() {
        storedBefore("h1", 0)
        storedBefore("h2", 1)
        val unread = store.threadingUnread(home, 10)
        assertEquals(2, unread.size)
        // While Gmail is asked, h1 is archived and h2 deleted (by the user, or by Gmail's history).
        store.setLabels(home, mapOf(Ids.message(home, "h1") to emptySet()))
        store.deleteMessages(listOf(Ids.message(home, "h2")))
        store.saveThreading(unread.map { it.withThreading(mapOf("message-id" to "<${it.providerId}@x>")) })
        assertEquals(mapOf(Ids.message(home, "h1") to emptySet<String>()), store.labelsOf(listOf(Ids.message(home, "h1"), Ids.message(home, "h2"))))
        assertEquals(listOf(Ids.message(home, "h1")), store.copiesOf("h1@x"))
        assertEquals(emptyList(), store.copiesOf("h2@x"))
        assertEquals(listOf("h1@x"), store.messageIdNodes(), "a message deleted meanwhile leaves no Message-ID behind")
        assertEquals(0L, store.threadingUnreadCount(home))
    }

    @Test
    fun `headers read again are stored as a fetch stores them, and read back`() {
        val headers = mapOf("message-id" to "<r@x>", "in-reply-to" to "<p@x>", "references" to "<o@x> <p@x>")
        storedBefore("h1", 0)
        store.saveThreading(store.threadingUnread(home, 10).map { it.withThreading(headers) })
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h2", "ht", headers))))
        val (again, fetched) = store.messages(listOf(Ids.message(home, "h1"), Ids.message(home, "h2"))).sortedBy { it.providerId }
        for (m in listOf(again, fetched)) {
            assertEquals("r@x", m.messageId, m.providerId)
            assertEquals("p@x", m.inReplyTo, m.providerId)
            assertEquals(listOf("o@x", "p@x"), m.references, m.providerId)
            assertEquals(true, m.idsRead, m.providerId)
        }
        assertEquals(store.messagesOf(listOf(Ids.thread(home, "ht"))).size, 2)
    }

    /** A message as Mail stored it before it kept threading headers: fetched, its headers never read. */
    private fun storedBefore(providerId: String, order: Long): MessageNode {
        val node = MessageNode(
            id = Ids.message(home, providerId), account = home, providerId = providerId, threadId = Ids.thread(home, "ht"),
            fetched = true, listOrder = order, at = 1000 + order, labelIds = listOf("INBOX"), subject = "Hi",
        )
        store.saveStubs(home, listOf(node))
        store.saveFetched(home, listOf(ParsedMessage(node, null, emptyList(), emptyList())))
        return node
    }

    @Test
    fun `removing an account removes its Message-IDs, keeping those another account still holds or points at`() {
        // home: only@x answers gone@x; shared@x answers kept@x, which only work's copy points at too.
        store.saveFetched(home, listOf(
            Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<only@x>", "in-reply-to" to "<gone@x>"))),
            Mapping.parse(home, gm("h2", "ht", mapOf("message-id" to "<shared@x>", "in-reply-to" to "<kept@x>"))),
        ))
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w1", "wt", mapOf("message-id" to "<shared@x>", "in-reply-to" to "<kept@x>")))))
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w2", "wt", mapOf("message-id" to "<mine@x>")))))
        store.removeAccount(home)
        assertEquals(listOf("kept@x", "mine@x", "shared@x"), store.messageIdNodes())
        assertEquals(listOf(Ids.message(work, "w1")), store.copiesOf("shared@x"))
        assertEquals("kept@x", store.answers("shared@x"))
        store.removeAccount(work)
        assertEquals(emptyList(), store.messageIdNodes())
    }

    @Test
    fun `removing an account keeps a Message-ID another account points at, but none of the links it brought`() {
        // home holds a@x (answers b@x) and b@x (answers c@x); only work's d@x refers to a@x. a@x stays as a
        // placeholder for d@x, but b@x and c@x came only from home's headers, so they go, as does a@x's link to b@x.
        store.saveFetched(home, listOf(
            Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<a@x>", "in-reply-to" to "<b@x>"))),
            Mapping.parse(home, gm("h2", "ht", mapOf("message-id" to "<b@x>", "in-reply-to" to "<c@x>"))),
            Mapping.parse(home, gm("h3", "ht", mapOf("message-id" to "<lonely@x>", "in-reply-to" to "<nobody@x>"))),
            // A loop of answers: freed in one pass all the same.
            Mapping.parse(home, gm("h4", "ht", mapOf("message-id" to "<p@x>", "in-reply-to" to "<q@x>"))),
            Mapping.parse(home, gm("h5", "ht", mapOf("message-id" to "<q@x>", "in-reply-to" to "<p@x>"))),
        ))
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w1", "wt", mapOf("message-id" to "<d@x>", "references" to "<a@x>")))))
        store.removeAccount(home)
        assertEquals(listOf("a@x", "d@x"), store.messageIdNodes())
        assertNull(store.answers("a@x"))
        assertEquals("a@x", store.answers("d@x"))
        // a@x arriving again (in work, say) brings its link back.
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w2", "wt", mapOf("message-id" to "<a@x>", "in-reply-to" to "<b@x>")))))
        assertEquals("b@x", store.answers("a@x"))
        store.removeAccount(work)
        assertEquals(emptyList(), store.messageIdNodes())
    }

    @Test
    fun `deleting messages removes their Message-IDs, keeping those another message still holds or points at`() {
        // Gmail deleting mail for good (history, Trash emptied) leaves none of its headers behind.
        store.saveFetched(home, listOf(
            Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<only@x>", "in-reply-to" to "<gone@x>"))),
            Mapping.parse(home, gm("h2", "ht", mapOf("message-id" to "<shared@x>", "in-reply-to" to "<kept@x>"))),
            Mapping.parse(home, gm("h3", "ht", mapOf("message-id" to "<stays@x>", "references" to "<only@x>"))),
        ))
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w1", "wt", mapOf("message-id" to "<shared@x>", "in-reply-to" to "<kept@x>")))))
        store.deleteMessages(listOf(Ids.message(home, "h1"), Ids.message(home, "h2")))
        // only@x stays as a placeholder h3 refers to, without its own link to gone@x.
        assertEquals(listOf("kept@x", "only@x", "shared@x", "stays@x"), store.messageIdNodes())
        assertNull(store.answers("only@x"))
        assertEquals("kept@x", store.answers("shared@x"))
        store.deleteMessages(listOf(Ids.message(home, "h3"), Ids.message(work, "w1")))
        assertEquals(emptyList(), store.messageIdNodes())
    }

    @Test
    fun `odd Message-ID characters are stored and linked as written`() {
        val odd = "a'b\"c\\d\$e{f}%g@x.example"
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<$odd>", "in-reply-to" to "<it's@x>")))))
        assertEquals(listOf(Ids.message(home, "h1")), store.copiesOf(odd))
        assertEquals("it's@x", store.answers(odd))
    }

    @Test
    fun `the same message twice in one batch links once`() {
        val m = Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<twice@x>", "in-reply-to" to "<p@x>", "references" to "<p@x>")))
        store.saveFetched(home, listOf(m, m))
        assertEquals(listOf(Ids.message(home, "h1")), store.copiesOf("twice@x"))
        assertEquals("p@x", store.answers("twice@x"))
    }

    private fun conv(account: String, thread: String) = store.thread(Ids.thread(account, thread))!!.conversationOf

    @Test
    fun `a message held by two accounts joins their threads into one conversation, under the smaller id`() {
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<shared@x>")))))
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w1", "wt", mapOf("message-id" to "<shared@x>")))))
        val expected = listOf(Ids.thread(home, "ht"), Ids.thread(work, "wt")).min()
        assertEquals(expected, conv(home, "ht"))
        assertEquals(expected, conv(work, "wt"))
        // A later change to a thread (a relabel works its summary out again) keeps its conversation.
        store.setLabels(work, mapOf(Ids.message(work, "w1") to setOf("INBOX", "STARRED")))
        assertEquals(expected, conv(work, "wt"))
    }

    @Test
    fun `a reply Gmail put in another thread joins, whichever arrives first, and a third thread joins both`() {
        // The reply first: its original isn't held yet, so nothing joins until it arrives.
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h2", "t-reply", mapOf("message-id" to "<r@x>", "in-reply-to" to "<o@x>")))))
        assertEquals(Ids.thread(home, "t-reply"), conv(home, "t-reply"))
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h1", "t-orig", mapOf("message-id" to "<o@x>")))))
        val joined = listOf(Ids.thread(home, "t-reply"), Ids.thread(home, "t-orig")).min()
        assertEquals(joined, conv(home, "t-reply"))
        assertEquals(joined, conv(home, "t-orig"))
        // A later reply that only refers to the first message, in a third thread, brings all three together.
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h3", "a-third", mapOf("message-id" to "<z@x>", "references" to "<o@x>")))))
        val all = listOf(Ids.thread(home, "t-reply"), Ids.thread(home, "t-orig"), Ids.thread(home, "a-third")).min()
        for (t in listOf("t-reply", "t-orig", "a-third")) assertEquals(all, conv(home, t), t)
    }

    @Test
    fun `unrelated threads stay conversations of their own`() {
        store.saveFetched(home, listOf(
            Mapping.parse(home, gm("h1", "t1", mapOf("message-id" to "<a@x>"))),
            Mapping.parse(home, gm("h2", "t2", mapOf("message-id" to "<b@x>", "in-reply-to" to "<elsewhere@x>"))),
        ))
        assertEquals(Ids.thread(home, "t1"), conv(home, "t1"))
        assertEquals(Ids.thread(home, "t2"), conv(home, "t2"))
    }

    @Test
    fun `headers read again for mail stored before join conversations too`() {
        val a = MessageNode(id = Ids.message(home, "h1"), account = home, providerId = "h1", threadId = Ids.thread(home, "t1"), fetched = true, listOrder = 0)
        val b = MessageNode(id = Ids.message(work, "w1"), account = work, providerId = "w1", threadId = Ids.thread(work, "t9"), fetched = true, listOrder = 0)
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h1", "t1", emptyMap())).let { it.copy(node = it.node.copy(messageId = null, idsRead = null)) }))
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w1", "t9", emptyMap())).let { it.copy(node = it.node.copy(messageId = null, idsRead = null)) }))
        store.saveThreading(listOf(a.withThreading(mapOf("message-id" to "<same@x>"))))
        store.saveThreading(listOf(b.withThreading(mapOf("message-id" to "<same@x>"))))
        assertEquals(conv(home, "t1"), conv(work, "t9"))
    }

    @Test
    fun `stored messages linked before conversations were kept are joined by one pass`() {
        // As step one stored them: linked by Message-ID, threads not joined (conversation cleared on both).
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<same@x>")))))
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w1", "wt", mapOf("message-id" to "<same@x>")))))
        val joined = conv(home, "ht")
        assertEquals(joined, conv(work, "wt"))
        store.clearConversationsForTest()
        assertTrue(conv(home, "ht") != conv(work, "wt"))
        assertEquals(1, store.joinStoredConversations(work, batch = 1))
        assertEquals(joined, conv(home, "ht"))
        assertEquals(joined, conv(work, "wt"))
    }

    @Test
    fun `a joined thread keeps its conversation when more of its mail arrives`() {
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h1", "ht", mapOf("message-id" to "<shared@x>")))))
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w1", "wt", mapOf("message-id" to "<shared@x>")))))
        val joined = conv(home, "ht")
        // A message of its own in the work thread, related to nothing: the thread is saved again, and stays joined.
        store.saveFetched(work, listOf(Mapping.parse(work, gm("w2", "wt", mapOf("message-id" to "<alone@x>")))))
        assertEquals(joined, conv(work, "wt"))
        assertEquals(joined, conv(home, "ht"))
    }

    @Test
    fun `threads a join moves to another conversation are published as changed, so the app loads them again`() {
        // b-thread holds the original; a reply arrives in a-thread, whose id is smaller: b-thread's conversation moves.
        store.saveFetched(home, listOf(Mapping.parse(home, gm("h1", "b-thread", mapOf("message-id" to "<o@x>")))))
        val events = mutableListOf<Pair<Changes.Kind, Set<String>>>()
        store.changes.listen { kind, ids -> events += kind to ids }.use {
            store.saveFetched(home, listOf(Mapping.parse(home, gm("h2", "a-thread", mapOf("message-id" to "<r@x>", "in-reply-to" to "<o@x>")))))
        }
        assertEquals(Ids.thread(home, "a-thread"), conv(home, "b-thread"))
        // As content: only a window already holding the thread loads it again.
        assertTrue(events.any { (kind, ids) -> kind == Changes.Kind.CONTENT && Ids.thread(home, "b-thread") in ids }, events.toString())
        // Headers read again, and the pass over stored mail, publish what they join too, and no mail: the pass over a
        // whole mailbox would otherwise have the app fetch every old thread it moves.
        events.clear()
        store.clearConversationsForTest()
        store.changes.listen { kind, ids -> events += kind to ids }.use { store.joinStoredConversations(home) }
        assertTrue(events.any { (kind, ids) -> kind == Changes.Kind.CONTENT && Ids.thread(home, "b-thread") in ids }, events.toString())
        assertTrue(events.none { it.first == Changes.Kind.MAIL }, events.toString())
    }

    @Test
    fun `two conversations of several threads each join as one, every thread of both moved`() {
        // c-1 and c-2 are one conversation (c-1); b-1 and b-2 another (b-1). A message in z-thread answers into the
        // first and refers to the second: all five end up under the smallest id, home's c-1 (`gmail:me@example.com` sorts
        // first), and every thread that moved is published: b-1 (a conversation by its own id), b-2 (named b-1) and z.
        store.saveFetched(home, listOf(
            Mapping.parse(home, gm("h1", "c-1", mapOf("message-id" to "<c1@x>"))),
            Mapping.parse(home, gm("h2", "c-2", mapOf("message-id" to "<c2@x>", "in-reply-to" to "<c1@x>"))),
        ))
        store.saveFetched(work, listOf(
            Mapping.parse(work, gm("w1", "b-1", mapOf("message-id" to "<b1@x>"))),
            Mapping.parse(work, gm("w2", "b-2", mapOf("message-id" to "<b2@x>", "in-reply-to" to "<b1@x>"))),
        ))
        assertEquals(Ids.thread(home, "c-1"), conv(home, "c-2"))
        assertEquals(Ids.thread(work, "b-1"), conv(work, "b-2"))
        val events = mutableListOf<Pair<Changes.Kind, Set<String>>>()
        store.changes.listen { kind, ids -> events += kind to ids }.use {
            store.saveFetched(home, listOf(Mapping.parse(home, gm("h3", "z-thread", mapOf("message-id" to "<z@x>", "in-reply-to" to "<c2@x>", "references" to "<b2@x> <c2@x>")))))
        }
        val all = listOf(Ids.thread(home, "c-1"), Ids.thread(home, "c-2"), Ids.thread(work, "b-1"), Ids.thread(work, "b-2"), Ids.thread(home, "z-thread")).min()
        assertEquals(Ids.thread(home, "c-1"), all)
        for ((a, t) in listOf(home to "c-1", home to "c-2", work to "b-1", work to "b-2", home to "z-thread")) assertEquals(all, conv(a, t), t)
        val moved = events.filter { it.first == Changes.Kind.CONTENT }.flatMap { it.second }.toSet()
        assertEquals(setOf(Ids.thread(work, "b-1"), Ids.thread(work, "b-2"), Ids.thread(home, "z-thread")), moved)
    }

    @Test
    fun `the pass over stored mail joins a chain met a batch at a time, publishing only the threads that move`() {
        // Each message answers the next one down, each in its own thread; the pass meets one message per batch, in id
        // order (h1 first): a-thread joins b-thread in one batch, and c-thread joins that conversation in the next.
        store.saveFetched(home, listOf(
            Mapping.parse(home, gm("h3", "c-thread", mapOf("message-id" to "<a@x>"))),
            Mapping.parse(home, gm("h2", "b-thread", mapOf("message-id" to "<b@x>", "in-reply-to" to "<a@x>"))),
            Mapping.parse(home, gm("h1", "a-thread", mapOf("message-id" to "<c@x>", "in-reply-to" to "<b@x>"))),
        ))
        store.clearConversationsForTest()
        val events = mutableListOf<Pair<Changes.Kind, Set<String>>>()
        store.changes.listen { kind, ids -> events += kind to ids }.use { assertEquals(3, store.joinStoredConversations(home, batch = 1)) }
        for (t in listOf("a-thread", "b-thread", "c-thread")) assertEquals(Ids.thread(home, "a-thread"), conv(home, t), t)
        val moved = events.filter { it.first == Changes.Kind.CONTENT }.flatMap { it.second }.toSet()
        assertEquals(setOf(Ids.thread(home, "b-thread"), Ids.thread(home, "c-thread")), moved)
    }

    @Test
    fun `a join finds the threads it moves, and a draft the message it answers, by index, never by a scan`() {
        // A lookup not by an index scans every thread for each conversation moved: an OR of the two keys did, and a new
        // account's batches of 200 took 10 to 30 seconds each in a store of 25,000 threads, holding the write lock
        // throughout. SQLite says SEARCH for a lookup by an index; SCAN (other than of the UNWIND's list) is a scan.
        val params = mapOf("ids" to listOf("a", "b"))
        for (q in listOf(MailStore.MEMBERS_BY_CONVERSATION, MailStore.MEMBERS_BY_ID, MailStore.BY_MESSAGE_ID)) {
            val plan = store.planOf(q, params)
            assertTrue(plan.any { it.trim().startsWith("SEARCH") && "USING INDEX" in it }, "$q\n${plan.joinToString("\n")}")
            assertTrue(plan.none { it.trim().startsWith("SCAN") && "VIRTUAL TABLE" !in it }, "$q\n${plan.joinToString("\n")}")
        }
    }
}
