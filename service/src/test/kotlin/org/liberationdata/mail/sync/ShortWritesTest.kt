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
