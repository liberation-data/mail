package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the window reads never waits for a write (#665): SQLite's readers go on beside its one writer. */
class ReadsBesideWritesTest {
    private val dir = Files.createTempDirectory("reads-beside-writes")
    private val acct = Ids.account("me@example.com")
    private val store = MailStore(dir.resolve("mail.db"))
    private fun mail(ids: IntRange) = ids.map { Mapping.parse(acct, GmailMessage("m$it", "t$it", listOf("INBOX"), "kiwi $it", 1000L * it, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "to" to "me@example.com", "subject" to "Kiwi $it"))) }

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        store.saveFetched(acct, mail(1..20))
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        store.close()
        dir.deleteRecursively()
    }

    /** Runs [block] with a write open on another thread that has written and not committed. */
    private fun <T> besideAWrite(block: () -> T): T {
        val (written, over) = CountDownLatch(1) to CountDownLatch(1)
        val writer = thread {
            store.transaction {
                store.saveFetched(acct, mail(21..40))
                written.countDown()
                over.await(120, TimeUnit.SECONDS)
            }
        }
        written.await(60, TimeUnit.SECONDS)
        try {
            return block()
        } finally {
            over.countDown()
            writer.join()
        }
    }

    @Test
    fun `an account, a thread, its messages and a list are read while a write is open`() = besideAWrite {
        val read = CompletableFuture.supplyAsync {
            store.account(acct)
            store.thread(Ids.thread(acct, "t1"))
            store.messagesOf(listOf(Ids.thread(acct, "t1")))
            store.placeCount(acct, Place.INBOX)
        }
        assertEquals(20L, read.get(30, TimeUnit.SECONDS).toLong())
    }

    @Test
    fun `many at once too`() = besideAWrite {
        val reads = (1..60).map { CompletableFuture.supplyAsync({ store.account(acct)?.email }, { Thread.ofVirtual().start(it) }) }
        assertEquals(setOf<String?>("me@example.com"), reads.map { it.get(30, TimeUnit.SECONDS) }.toSet())
    }
}
