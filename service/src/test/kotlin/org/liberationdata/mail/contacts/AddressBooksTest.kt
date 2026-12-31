package org.liberationdata.mail.contacts

import org.liberationdata.mail.imap.Presets
import org.liberationdata.mail.store.OwnerOnly
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The address books' people as Compose is given them: read in the background, kept, and gone on signing out. */
class AddressBooksTest {
    private val dir = Files.createTempDirectory("address-books-test")
    private val folder = dir.resolve("contacts")
    private val server = FakeCardDav(icloud = true)
    private val logged = CopyOnWriteArrayList<String>()
    private val id = "imap:ada@example.org"
    private val made = ArrayList<AddressBooks>()

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        made.forEach { it.stop(id) }
        server.close()
        dir.deleteRecursively()
    }

    private fun books(every: Long = 600_000, firstWait: Long = 600_000, startAfter: (() -> Boolean) -> Unit = {}) =
        AddressBooks(folder, { logged += it }, server.http(), startAfter, every, firstWait).also { made += it }

    private fun AddressBooks.begin(password: String = server.password, wait: () -> Boolean = { false }, changed: () -> Unit = {}) =
        start(id, server.user, CardDavTest.settings(Presets.ICLOUD), { password }, wait, changed)

    private fun AddressBooks.names() = people(setOf(id)).map { it.names.first() }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) {
            assertTrue(System.nanoTime() < end, "still waiting: $what; $logged")
            Thread.sleep(10)
        }
    }

    /**
     * The account's file, and not one being written: that has another name until it is whole. Looked for until it is seen,
     * as on some file systems (btrfs) a folder listed just as a file is replaced has neither the old nor the new.
     */
    private fun file(): Path {
        var found = emptyList<Path>()
        until("the account's file") { folder.listDirectoryEntries("*.json").also { found = it }.size == 1 }
        return found.single()
    }

    @Test
    fun `read after the window's first pages, and then again as they change`() {
        server.put("1.vcf", "Ada", "ada@home.example", "ada@work.example")
        server.put("2.vcf", "No address")
        val pages = CountDownLatch(1)
        val b = books(every = 30, startAfter = { pages.await() })
        b.begin()
        Thread.sleep(100)
        assertEquals(0, server.asked.size)
        assertEquals(emptyList(), b.people(setOf(id)))
        pages.countDown()
        until("the first reading") { b.names() == listOf("Ada") }
        assertEquals(listOf(Contact(listOf("Ada"), listOf("ada@home.example", "ada@work.example"), saved = true)), b.people(setOf(id)))
        assertEquals(emptyList(), b.people(setOf("imap:other@example.org")))
        // The same list while nothing has changed, however often it is looked.
        val held = b.people(setOf(id))
        val asked = server.asked.size
        until("two more rounds") { server.asked.size > asked + 6 }
        assertSame(held, b.people(setOf(id)))
        server.put("3.vcf", "Bo", "bo@example.org")
        until("the change") { b.names().toSet() == setOf("Ada", "Bo") }
        assertNull(b.problem(id))
    }

    @Test
    fun `a reading's end that brings only the server's marks leaves the list as it was, and a change doesn't`() {
        val cards = mapOf("1" to KeptCard("e1", Card("Ada", emails = listOf("ada@home.example"))))
        val part = CountDownLatch(1)
        val go = CountDownLatch(1)
        val more = CountDownLatch(1)
        val round = AtomicInteger()
        val contacts = object : AccountContacts {
            override val name = "a made-up one"
            override fun read(kept: Map<String, KeptBook>, stop: () -> Boolean, save: (Map<String, KeptBook>) -> Unit, photos: PhotoKeeper): Map<String, KeptBook> {
                if (round.incrementAndGet() > 1) {
                    more.await()
                    return mapOf("book" to KeptBook(token = "t2", cards = cards + ("2" to KeptCard("e2", Card("Bo", emails = listOf("bo@example.org"))))))
                }
                save(mapOf("book" to KeptBook(cards = cards)))
                part.countDown()
                go.await()
                return mapOf("book" to KeptBook(token = "t1", cards = cards))
            }
        }
        val b = books(every = 30)
        b.start(id, contacts)
        part.await()
        val held = b.people(setOf(id))
        assertEquals(listOf("Ada"), b.names())
        go.countDown()
        until("the end of the reading") { "t1" in file().readText() }
        assertSame(held, b.people(setOf(id)))
        more.countDown()
        until("the change") { b.names() == listOf("Ada", "Bo") }
    }

    @Test
    fun `kept for the user alone, and there offline and after a restart`() {
        server.put("1.vcf", "Ada", "ada@home.example")
        val b = books()
        b.begin()
        until("the first reading") { b.names() == listOf("Ada") }
        val file = file()
        if (OwnerOnly.posix(file)) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(folder)))
        }
        assertFalse("ada" in file.fileName.toString() || server.password in file.readText())
        b.stop(id)
        server.close()
        val again = books()
        assertEquals(listOf("Ada"), again.names())
        again.begin()
        until("no answer") { logged.any { "UnreachableException" in it || "no answer" in it } }
        assertEquals(listOf("Ada"), again.names())
        assertNull(again.problem(id))
        again.stop(id)
        // A damaged file is as none.
        file.writeText("{\"books\": 3")
        assertEquals(emptyList(), books().names())
    }

    @Test
    fun `signing out takes everything at once, a reading under way too`() {
        server.put("1.vcf", "Ada", "ada@home.example")
        val b = books()
        b.begin()
        until("the first reading") { b.names() == listOf("Ada") }
        b.stop(id)
        // What a write cut off by the computer stopping leaves.
        val file = file()
        folder.resolve(".${file.fileName.toString().substringBefore('.')}-123.tmp").writeText("Ada")
        server.put("2.vcf", "Bo", "bo@example.org")
        val asked = CountDownLatch(1)
        val go = CountDownLatch(1)
        server.answer = { a -> if ("multiget" in a.body) { asked.countDown(); go.await() }; null }
        b.begin()
        asked.await()
        b.forget(id)
        assertEquals(emptyList(), b.people(setOf(id)))
        assertEquals(emptyList(), folder.listDirectoryEntries())
        go.countDown()
        Thread.sleep(200)
        assertEquals(emptyList(), b.people(setOf(id)))
        assertEquals(emptyList(), folder.listDirectoryEntries())
    }

    @Test
    fun `a password turned down is offered once, through a restart, until the account is signed in to again`() {
        server.put("1.vcf", "Ada", "ada@home.example")
        val told = AtomicInteger()
        val b = books(every = 20, firstWait = 1)
        b.begin("old", changed = { told.incrementAndGet() })
        until("the refusal") { b.problem(id) == "refused" && told.get() == 1 }
        Thread.sleep(200)
        assertEquals(1, server.asked.size)
        b.stop(id)
        val again = books(every = 20, firstWait = 1)
        assertEquals("refused", again.problem(id))
        again.begin("old")
        Thread.sleep(200)
        assertEquals(1, server.asked.size)
        again.signedIn(id)
        assertNull(again.problem(id))
        again.begin()
        until("the new password") { again.names() == listOf("Ada") }
        assertEquals(1, told.get())
    }

    @Test
    fun `signing in again goes on where the folder can't be written to`() {
        val b = books()
        b.begin("old")
        until("the refusal") { b.problem(id) == "refused" }
        folder.toFile().deleteRecursively()
        folder.writeText("in the way")
        b.signedIn(id)
        assertNull(b.problem(id))
    }

    @Test
    fun `a refusal is told, and goes by what is in memory, where the folder can't be written to`() {
        folder.writeText("in the way")
        val told = AtomicInteger()
        val b = books(every = 20, firstWait = 1)
        b.begin("old", changed = { told.incrementAndGet() })
        until("the refusal") { told.get() == 1 }
        assertEquals("refused", b.problem(id))
        Thread.sleep(100)
        assertEquals(1, server.asked.size)
    }

    @Test
    fun `people whose file can't be removed are suggested no more`() {
        server.put("1.vcf", "Ada", "ada@home.example")
        val b = books()
        b.begin()
        until("the first reading") { b.names() == listOf("Ada") }
        // The end of the reading would make the folder Mail's to write in again.
        b.stop(id)
        if (!OwnerOnly.posix(folder)) return
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-x------"))
        try {
            assertTrue(runCatching { b.forget(id) }.isFailure)
            assertEquals(emptyList(), b.names())
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `what was read before a failure is kept, however soon after the last time`() {
        (1..150).forEach { server.put("$it.vcf", "Person $it", "p$it@example.org") }
        var gets = 0
        server.answer = { a -> if ("multiget" in a.body && ++gets >= 3) FakeCardDav.Reply(500) else null }
        val b = books()
        b.begin()
        until("the failure") { logged.any { "HTTP 500" in it } }
        until("two batches") { b.names().size == 2 * CardDav.BATCH }
    }

    @Test
    fun `people kept stay while it fails, said after a few times, and it goes on trying`() {
        server.put("1.vcf", "Ada", "ada@home.example")
        val told = AtomicInteger()
        val b = books(every = 20, firstWait = 20)
        b.begin(changed = { told.incrementAndGet() })
        until("the first reading") { b.names() == listOf("Ada") }
        server.answer = { FakeCardDav.Reply(500, "Ada ada@home.example") }
        until("it to be said") { b.problem(id) == "failing" && told.get() == 1 }
        assertEquals(listOf("Ada"), b.names())
        server.answer = null
        until("it to work again") { b.problem(id) == null && told.get() == 2 }
        val said = logged.joinToString()
        assertTrue("iCloud" in said && "HTTP 500" in said)
        for (secret in listOf("ada", "Ada", "1234567", server.password, "http:", "https:")) assertFalse(secret in said, "$secret in $said")
    }

    @Test
    fun `each wait after a failure is longer`() {
        server.answer = { FakeCardDav.Reply(500) }
        books(every = 1, firstWait = 100).begin()
        Thread.sleep(1_000)
        // At 0, 100, 300 and 700 ms: two ways in each time.
        assertTrue(server.asked.size in 2..8, "${server.asked.size}")
    }

    @Test
    fun `not asked while the mail's own sign-in is turned down`() {
        server.put("1.vcf", "Ada", "ada@home.example")
        var refused = true
        val b = books(every = 20)
        b.begin(wait = { refused })
        Thread.sleep(150)
        assertEquals(0, server.asked.size)
        refused = false
        until("it to go on") { b.names() == listOf("Ada") }
    }

    @Test
    fun `whose photo came, changed or went is told, and nothing where only names did (#828)`() {
        val round = AtomicInteger()
        val at = "ada@home.example"
        fun card(name: String, photo: String?) = mapOf("book" to KeptBook(cards = mapOf("1" to KeptCard("e", Card(name, emails = listOf(at), photo = photo)))))
        val rounds = listOf(card("Ada", null), card("Ada", "a"), card("Ada L", "a"), card("Ada L", "b"), card("Ada L", null))
        val told = CopyOnWriteArrayList<Pair<Set<String>, String?>>()
        val b = books(every = 10)
        b.photosChanged { told += it to b.photos(setOf(id))[at] }
        b.start(id, object : AccountContacts {
            override val name = "a made-up one"
            override fun read(kept: Map<String, KeptBook>, stop: () -> Boolean, save: (Map<String, KeptBook>) -> Unit, photos: PhotoKeeper) =
                rounds[minOf(round.getAndIncrement(), rounds.lastIndex)]
        })
        until("every round") { round.get() > rounds.size + 1 }
        assertEquals(listOf<Pair<Set<String>, String?>>(setOf(at) to "a", setOf(at) to "b", setOf(at) to null), told.toList())
    }

    @Test
    fun `whose photo came is told where the folder can't be written to, and again once contacts are turned off and on (#828)`() {
        folder.writeText("in the way")
        val told = CopyOnWriteArrayList<Set<String>>()
        val b = books()
        b.photosChanged { told += it }
        val contacts = object : AccountContacts {
            override val name = "a made-up one"
            override fun read(kept: Map<String, KeptBook>, stop: () -> Boolean, save: (Map<String, KeptBook>) -> Unit, photos: PhotoKeeper) =
                mapOf("book" to KeptBook(cards = mapOf("1" to KeptCard("e", Card("Ada", emails = listOf("ada@home.example"), photo = "a")))))
        }
        b.start(id, contacts)
        until("it to be told") { told.size == 1 }
        runCatching { b.forget(id) }
        b.start(id, contacts)
        until("it to be told again") { told.size == 2 }
        assertEquals(List(2) { setOf("ada@home.example") }, told.toList())
    }

    @Test
    fun `photos are kept for the user alone, made safe, and go with the cards that name them and with the account`() {
        val face = org.liberationdata.mail.store.Samples.picture(300, 200)
        val b64 = java.util.Base64.getEncoder().encodeToString(face)
        server.put("1.vcf", "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Ada\r\nEMAIL:ada@home.example\r\nPHOTO;ENCODING=b;TYPE=JPEG:$b64\r\nEND:VCARD\r\n")
        val b = books(every = 30)
        b.begin()
        until("the photo") { b.photos(setOf(id)).isNotEmpty() }
        val hash = b.photos(setOf(id)).getValue("ada@home.example")
        assertEquals(hash, b.people(setOf(id)).single().photo)
        // What is kept is Mail's own JPEG, not what the card held, and only one of the account's people's is served.
        val kept = assertNotNull(b.photo(hash, setOf(id)))
        assertFalse(kept.contentEquals(face))
        assertEquals(hash, photoHash(kept))
        assertNull(b.photo(hash, setOf("imap:other@example.org")))
        val photos = folder.resolve("photos")
        val file = Files.walk(photos).use { all -> all.filter { it.fileName.toString() == "$hash.jpg" }.toList() }.single()
        if (OwnerOnly.posix(file)) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.parent)))
        }
        assertFalse("ada" in file.toString().substringAfter(dir.toString()))
        // Another photo in the card: the old one goes once the reading is over.
        server.put("1.vcf", "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Ada\r\nEMAIL:ada@home.example\r\nPHOTO;ENCODING=b;TYPE=PNG:${java.util.Base64.getEncoder().encodeToString(org.liberationdata.mail.store.Samples.picture(90, 90, "png"))}\r\nEND:VCARD\r\n")
        until("the new photo") { b.photos(setOf(id))["ada@home.example"].let { it != null && it != hash } }
        until("the old one gone") { !Files.exists(file) }
        assertNull(b.photo(hash, setOf(id)))
        // Signed out, or the contacts turned off: none of them.
        b.forget(id)
        assertEquals(emptyMap(), b.photos(setOf(id)))
        Thread.sleep(100)
        assertEquals(emptyList(), Files.walk(photos).use { all -> all.filter(Files::isRegularFile).toList() })
    }

    @Test
    fun `photos that can't be removed don't keep the people read on disk`() {
        val b64 = java.util.Base64.getEncoder().encodeToString(org.liberationdata.mail.store.Samples.picture(60, 60))
        server.put("1.vcf", "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Ada\r\nEMAIL:ada@home.example\r\nPHOTO;ENCODING=b;TYPE=JPEG:$b64\r\nEND:VCARD\r\n")
        val b = books(every = 600_000)
        b.begin()
        until("the photo") { b.photos(setOf(id)).isNotEmpty() }
        val people = folder.resolve(AddressBooks.hashOf(id) + ".json")
        until("the people kept") { Files.exists(people) }
        val photos = folder.resolve("photos").resolve(AddressBooks.hashOf(id))
        if (!OwnerOnly.posix(photos)) return
        Files.setPosixFilePermissions(photos, PosixFilePermissions.fromString("r-x------"))
        try {
            runCatching { b.forget(id) }
            assertFalse(Files.exists(people))
        } finally {
            Files.setPosixFilePermissions(photos, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `a permission taken back takes the photos with the people`() {
        val face = org.liberationdata.mail.store.Samples.picture(60, 60)
        val contacts = object : AccountContacts {
            override val name = "a made-up one"
            override val ownPermission = true
            override fun read(kept: Map<String, KeptBook>, stop: () -> Boolean, save: (Map<String, KeptBook>) -> Unit, photos: PhotoKeeper): Map<String, KeptBook> {
                val hash = (photos.keep(face) as PhotoKept.As).hash
                return mapOf("book" to KeptBook(cards = mapOf("1" to KeptCard(card = Card("Ada", emails = listOf("ada@home.example"), photo = hash)))))
            }
        }
        val b = books(every = 600_000)
        b.start(id, contacts)
        until("the photo") { b.photos(setOf(id)).isNotEmpty() }
        val told = CopyOnWriteArrayList<Set<String>>()
        b.photosChanged { told += it }
        b.notAllowed(id)
        assertEquals(listOf(setOf("ada@home.example")), told.toList())
        assertEquals(emptyMap(), b.photos(setOf(id)))
        assertEquals(emptyList(), Files.walk(folder).use { all -> all.filter { it.toString().endsWith(".jpg") }.toList() })
    }

    @Test
    fun `a permission found taken back as they are read takes the photos too`() {
        val face = org.liberationdata.mail.store.Samples.picture(60, 60)
        val refusing = java.util.concurrent.atomic.AtomicBoolean()
        val contacts = object : AccountContacts {
            override val name = "a made-up one"
            override val ownPermission = true
            override fun read(kept: Map<String, KeptBook>, stop: () -> Boolean, save: (Map<String, KeptBook>) -> Unit, photos: PhotoKeeper): Map<String, KeptBook> {
                if (refusing.get()) throw ContactsException(ContactsException.Kind.REFUSED, "no permission")
                val hash = (photos.keep(face) as PhotoKept.As).hash
                return mapOf("book" to KeptBook(cards = mapOf("1" to KeptCard(card = Card("Ada", emails = listOf("ada@home.example"), photo = hash)))))
            }
        }
        val b = books(every = 20, firstWait = 20)
        b.start(id, contacts)
        until("the photo") { b.photos(setOf(id)).isNotEmpty() }
        val jpgs = { Files.walk(folder).use { all -> all.filter { it.toString().endsWith(".jpg") }.toList() } }
        assertEquals(1, jpgs().size)
        refusing.set(true)
        until("refused") { b.problem(id) == "refused" }
        assertEquals(emptyMap(), b.photos(setOf(id)))
        until("the photo gone") { jpgs().isEmpty() }
    }
}

