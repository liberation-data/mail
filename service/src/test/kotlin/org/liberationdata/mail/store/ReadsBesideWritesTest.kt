package org.liberationdata.mail.store

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The window's reads never wait for the sync's writes (issue #37): on SQLite's write-ahead log a read outside a
 * transaction sees what was committed before it, at once, while a long write transaction is open on another thread.
 */
class ReadsBesideWritesTest {
    @Test
    fun `a read while a write transaction is open answers at once, with what was committed`() {
        val dir = Files.createTempDirectory("reads-beside-writes")
        MailStore(dir.resolve("mail.db")).use { store ->
            store.saveAccount(AccountNode(id = "gmail:a@example.com", provider = "gmail", email = "a@example.com"))
            val inTransaction = CountDownLatch(1)
            val done = CountDownLatch(1)
            val writer = Thread {
                store.transaction {
                    store.saveAccount(AccountNode(id = "gmail:b@example.com", provider = "gmail", email = "b@example.com"))
                    inTransaction.countDown()
                    done.await(5, TimeUnit.SECONDS)
                }
            }.also { it.start() }
            inTransaction.await()
            val started = System.nanoTime()
            val seen = store.accounts().map { it.email }
            val ms = (System.nanoTime() - started) / 1_000_000
            done.countDown()
            writer.join()
            assertEquals(listOf("a@example.com"), seen, "the open transaction's write is not seen yet")
            assertTrue(ms < 1_000, "the read waited ${ms} ms for the writer")
            assertEquals(2, store.accounts().size)
        }
    }
}
