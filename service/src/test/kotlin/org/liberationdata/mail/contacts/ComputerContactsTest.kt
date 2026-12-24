package org.liberationdata.mail.contacts

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** This computer's contacts as they are kept and forgotten (#152); the books made up. */
class ComputerContactsTest {
    @Volatile private var give: (Map<String, List<Card>>) -> ComputerBooks.Reading = { ComputerBooks.Reading(ADA, 0) }
    @Volatile private var there = true
    @Volatile private var asked: () -> Unit = {}
    private val rounds = CopyOnWriteArrayList<Long>()
    private val said = CopyOnWriteArrayList<String>()
    private val books = object : ComputerBooks {
        override fun available() = asked().let { there }
        override fun read(before: Map<String, List<Card>>, stop: () -> Boolean, photos: PhotoKeeper): ComputerBooks.Reading {
            rounds += System.nanoTime()
            return give(before)
        }
    }
    private val contacts = ComputerContacts(books, log = { said += it }, every = 5, firstWait = 5)

    @AfterEach fun stop() = contacts.stop()

    private fun people() = contacts.people(setOf("gmail:me@example.com"))
    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) {
            check(System.nanoTime() < end) { "never: $what" }
            Thread.sleep(2)
        }
    }

    @Test
    fun `reads them once started, whatever the accounts, the same list while they are the same people`() {
        assertEquals(emptyList(), people())
        contacts.start()
        contacts.start()
        until("read") { people().isNotEmpty() }
        assertEquals(listOf(Contact(listOf("Ada"), listOf("ada@example.org"), aliases = listOf("Countess"), saved = true)), people())
        val first = people()
        val n = rounds.size
        until("read again") { rounds.size > n + 2 }
        assertSame(first, people())
        assertEquals(first, contacts.people(emptySet()))
        give = { ComputerBooks.Reading(ADA + ("b" to listOf(Card("Bo", emails = listOf("bo@example.org")), Card("No address"))), 0) }
        until("the new one") { people().size == 2 }
        assertFalse(contacts.failing)
    }

    @Test
    fun `turned off, they are forgotten, and what was being read then isn't kept`() {
        val reading = CountDownLatch(1)
        val go = CountDownLatch(1)
        contacts.start()
        until("read") { people().isNotEmpty() }
        give = { b ->
            reading.countDown()
            // Not stopped by the interrupt: a call on the bus may not be.
            while (true) try { go.await(); break } catch (_: InterruptedException) { }
            ComputerBooks.Reading(ADA, 0)
        }
        assertTrue(reading.await(20, TimeUnit.SECONDS))
        contacts.stop()
        assertEquals(emptyList(), people())
        go.countDown()
        Thread.sleep(50)
        assertEquals(emptyList(), people())
        // And on again, they are read again.
        give = { before -> assertEquals(emptyMap(), before); ComputerBooks.Reading(ADA, 0) }
        contacts.start()
        until("read again") { people().isNotEmpty() }
    }

    @Test
    fun `failing, it keeps who it has and says so after a few times, once in the log, and is well once read again`() {
        contacts.start()
        until("read") { people().isNotEmpty() }
        give = { throw java.io.IOException("ada@example.org is private") }
        until("failing") { contacts.failing }
        assertEquals(1, people().size)
        assertEquals(listOf("This computer's contacts couldn't all be read (IOException)"), said.toList())
        give = { ComputerBooks.Reading(it, 1) }
        val n = rounds.size
        until("tried again") { rounds.size > n + 1 }
        assertTrue(contacts.failing)
        assertEquals(1, people().size)
        give = { ComputerBooks.Reading(ADA, 0) }
        until("well") { !contacts.failing }
    }

    @Test
    fun `none on this computer, nothing is read and nothing fails, until there are some`() {
        there = false
        contacts.start()
        Thread.sleep(50)
        assertEquals(0, rounds.size)
        assertFalse(contacts.failing)
        assertFalse(contacts.available())
        there = true
        until("read") { people().isNotEmpty() }
        assertEquals(emptyList(), said.toList())
    }

    @Test
    fun `waits twice as long after each time it fails`() {
        give = { throw java.io.IOException() }
        contacts.start()
        until("failed a few times") { rounds.size >= 6 }
        // 5, 10, 20, 40 and 80 ms.
        assertTrue(rounds[5] - rounds[0] >= 155_000_000, "${rounds.map { (it - rounds[0]) / 1_000_000 }}")
    }

    @Test
    fun `turned off while it is asked whether there are any, its thread ends, though the bus took the interrupt`() {
        val asking = CountDownLatch(1)
        there = false
        asked = {
            asking.countDown()
            try { Thread.sleep(20_000) } catch (_: InterruptedException) { }
        }
        val hourly = ComputerContacts(books)
        val before = threads()
        hourly.start()
        assertTrue(asking.await(20, TimeUnit.SECONDS))
        val reader = (threads() - before).single()
        hourly.stop()
        reader.join(5_000)
        assertFalse(reader.isAlive)
    }

    @Test
    fun `holds no more people than an account's address books may`() {
        give = { ComputerBooks.Reading(mapOf("a" to List(CardDav.MOST_CARDS + 1) { Card("P$it", emails = listOf("p$it@example.org")) }), 0) }
        contacts.start()
        until("read") { people().isNotEmpty() }
        assertEquals(CardDav.MOST_CARDS, people().size)
    }

    private fun threads() = Thread.getAllStackTraces().keys.filterTo(HashSet()) { it.name == "computer contacts" }

    private companion object {
        val ADA = mapOf("a" to listOf(Card("Ada", listOf("Countess"), listOf("ada@example.org"))))
    }

    @Test
    fun `their photos are held in memory only, made safe once, and forgotten with them`() {
        val face = org.liberationdata.mail.store.Samples.picture(200, 200)
        val made = java.util.concurrent.atomic.AtomicInteger()
        val withPhotos = object : ComputerBooks {
            override fun available() = true
            override fun read(before: Map<String, List<Card>>, stop: () -> Boolean, photos: PhotoKeeper): ComputerBooks.Reading {
                rounds += System.nanoTime()
                val kept = photos.keep(face)
                if (kept is PhotoKept.As) made.incrementAndGet()
                return ComputerBooks.Reading(mapOf("a" to listOf(Card("Ada", emails = listOf("ada@example.org"), photo = (kept as? PhotoKept.As)?.hash))), 0)
            }
        }
        val c = ComputerContacts(withPhotos, every = 5, firstWait = 5)
        try {
            c.start()
            until("the photo") { c.photos(emptySet()).isNotEmpty() }
            val hash = c.photos(setOf("gmail:me@example.com")).getValue("ada@example.org")
            val jpeg = assertNotNull(c.photo(hash, emptySet()))
            assertEquals(hash, photoHash(jpeg))
            assertEquals(0xD8, jpeg[1].toInt() and 0xff)
            val n = rounds.size
            until("read again") { rounds.size > n + 3 }
            assertSame(jpeg, c.photo(hash, emptySet()))
            c.stop()
            assertEquals(emptyMap(), c.photos(emptySet()))
            assertNull(c.photo(hash, emptySet()))
        } finally {
            c.stop()
        }
    }
}
