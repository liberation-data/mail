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
        assertEquals(0L, store.threadingUnreadCount(home))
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
}
