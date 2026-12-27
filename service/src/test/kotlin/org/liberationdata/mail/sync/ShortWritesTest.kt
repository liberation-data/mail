package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** What a server says of any number of messages at once, stored in short writes (#665): other writes go between them. */
class ShortWritesTest {
    private val dir = Files.createTempDirectory("short-writes")
    private val acct = Ids.account("me@example.com")
    private val store = MailStore(dir.resolve("mail.db"))
    private val n = 2 * SHORT_WRITE + 1
    private val ids = (1..n).map { Ids.message(acct, "m$it") }

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        store.saveFetched(acct, (1..n).map { Mapping.parse(acct, GmailMessage("m$it", "t$it", listOf("INBOX", "UNREAD"), "hi", 1000L * it, 100, "text/plain", mapOf("from" to "ada@example.org", "to" to "me@example.com"))) })
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        store.close()
        dir.deleteRecursively()
    }

    @Test
    fun `deleted, each batch in a write of its own, and forgotten with it`() {
        val forgotten = ArrayList<Int>()
        val left = ArrayList<Int>()
        store.deleteShortly(ids, { gone, _ -> forgotten += gone.size }) { block -> block(); left += store.messages(ids).size }
        assertEquals(listOf(SHORT_WRITE, SHORT_WRITE, 1), forgotten)
        assertEquals(listOf(SHORT_WRITE + 1, 1, 0), left)
        store.deleteShortly(emptyList(), { _, _ -> error("nothing to forget") }) { error("nothing to write") }
    }

    @Test
    fun `a reply stored with more than one write's mail goes on the side of a split its parent is on`() {
        fun mail(id: String, thread: String, at: Long, answers: String? = null) = Mapping.parse(acct, GmailMessage(id, thread, listOf("INBOX"), null, at, 100, "text/plain", mapOf("from" to "ada@example.org", "subject" to "Pears", "message-id" to "<$id@x>") + if (answers != null) mapOf("in-reply-to" to "<$answers@x>") else emptyMap()))
        store.saveFetched(acct, listOf(mail("a", "g", 1), mail("b", "g", 2, "a")))
        store.splitOff(Ids.message(acct, "b"))
        // Newest first, as a sync has them: the reply is in the first of them, what it answers in the last.
        val between = (n downTo 1).map { mail("o$it", "o$it", 100L + it) }
        store.saveFetchedShortly(acct, listOf(mail("d", "g", 10_000, "c")) + between + mail("c", "g", 50, "b")) { it() }
        val part = store.messages(listOf(Ids.message(acct, "b"))).single().threadId
        assertEquals(mapOf("a" to Ids.thread(acct, "g"), "b" to part, "c" to part, "d" to part), store.messages(listOf("a", "b", "c", "d").map { Ids.message(acct, it) }).associate { it.providerId to it.threadId })
        assertNotEquals(Ids.thread(acct, "g"), part)
    }

    @Test
    fun `new mail is stored a batch at a time, whichever is given first, and a conversation over two batches is one`() {
        val other = Ids.account("other@example.com", "imap")
        store.saveAccount(AccountNode(id = other, provider = "imap", email = "other@example.com"))
        // Each answers the one before it; newest first, as a sync has them.
        val mail = (n downTo 1).map { i ->
            Mapping.parse(other, GmailMessage("i$i", "i$i", listOf("INBOX"), null, 1000L * i, 100, "text/plain", mapOf("from" to "ada@example.org", "message-id" to "<$i@x>") + if (i > 1) mapOf("in-reply-to" to "<${i - 1}@x>") else emptyMap()))
        }
        val stored = ArrayList<Long>()
        store.saveFetchedShortly(other, mail) { block -> block(); stored += store.counts(other).messages }
        assertEquals(listOf(SHORT_WRITE.toLong(), 2L * SHORT_WRITE, n.toLong()), stored)
        assertEquals(n, store.conversationThreads(Ids.thread(other, "i1")).size)
    }

    @Test
    fun `labels are set a batch at a time, and not over a change made here between two`() {
        var writes = 0
        store.setLabelsShortly(acct, ids.associateWith { setOf("INBOX") }) { block ->
            // Archived here, once the first batch is in.
            if (++writes == 2) store.setLabels(acct, mapOf(ids.last() to setOf("UNREAD")))
            block()
        }
        assertEquals(3, writes)
        val now = store.labelsOf(ids)
        assertEquals(setOf("UNREAD"), now[ids.last()])
        assertEquals(setOf(setOf("INBOX")), now.filterKeys { it != ids.last() }.values.toSet())
    }

    @Test
    fun `a sync stopped between two leaves the rest for the next`() {
        var writes = 0
        assertEquals("stop", runCatching { store.deleteShortly(ids, { _, _ -> }) { block -> if (writes++ == 1) error("stop") else block() } }.exceptionOrNull()?.message)
        assertEquals(SHORT_WRITE + 1, store.messages(ids).size)
    }
}
