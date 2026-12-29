package org.liberationdata.mail.store

import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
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

    /** More than the store has connections: each waits for another read at most (#665). */
    @Test
    fun `many reads at once are answered with a write open`() {
        val dir = Files.createTempDirectory("reads-beside-writes")
        try {
            MailStore(dir.resolve("mail.db")).use { store ->
                store.saveAccount(AccountNode(id = "gmail:a@example.com", provider = "gmail", email = "a@example.com"))
                val written = CountDownLatch(1)
                val over = CountDownLatch(1)
                val writer = thread {
                    store.transaction {
                        store.saveAccount(AccountNode(id = "gmail:b@example.com", provider = "gmail", email = "b@example.com"))
                        written.countDown()
                        over.await()
                    }
                }
                written.await()
                try {
                    val reads = List(60) { CompletableFuture.supplyAsync({ store.accounts().map { it.email } }, { Thread.ofVirtual().start(it) }) }
                    assertEquals(setOf(listOf("a@example.com")), reads.map { it.get(30, TimeUnit.SECONDS) }.toSet())
                } finally {
                    over.countDown()
                    writer.join()
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** As a sync's short writes come, one after another: a change made in the window goes after the one going on, not after them all (#665). */
    @Test
    fun `a write waiting has its turn before the next of a thread that writes again and again`() {
        val dir = Files.createTempDirectory("reads-beside-writes")
        try {
            MailStore(dir.resolve("mail.db")).use { store ->
                val order = (1..20).map {
                    val turns = Collections.synchronizedList(mutableListOf<String>())
                    lateinit var change: Thread
                    store.alone {
                        change = thread { store.alone { turns += "change" } }
                        while (change.state != Thread.State.WAITING) Thread.sleep(1)
                    }
                    store.alone { turns += "sync" }
                    change.join()
                    turns.toList()
                }
                assertEquals(setOf(listOf("change", "sync")), order.toSet())
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
