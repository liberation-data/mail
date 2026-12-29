package org.liberationdata.mail.contacts

import org.freedesktop.dbus.connections.impl.DBusConnection
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import org.liberationdata.mail.accounts.FakeSecretService
import org.liberationdata.mail.contacts.FakeAddressBooks.Companion.card
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** GNOME's address books as Mail reads them (#152), against made-up ones on a bus of the test's own. */
@EnabledIf("canRun")
class GnomeContactsTest {
    @TempDir lateinit var dir: Path
    private lateinit var bus: FakeSecretService
    private lateinit var books: FakeAddressBooks
    private val gnome by lazy { GnomeContacts(bus::connect) }

    @BeforeEach fun start() {
        bus = FakeSecretService(dir)
        books = FakeAddressBooks(bus.connect())
    }

    @AfterEach fun stop() {
        books.close()
        bus.close()
    }

    private fun read(before: Map<String, List<Card>> = emptyMap()) = gnome.read(before, { false })

    @Test
    fun `reads the names and addresses in each address book, and closes it`() {
        books.add("personal", card("Ada Lovelace", "Ada@example.org", "ada@work.example"), card("Bo", "bo@example.net"))
        books.add("other", card("Cy", "cy@example.net"))
        val read = read()
        assertEquals(0, read.failed)
        assertEquals(mapOf("other" to listOf("Cy"), "personal" to listOf("Ada Lovelace", "Bo")), read.books.mapValues { (_, cards) -> cards.map { it.name } })
        assertEquals(listOf("ada@example.org", "ada@work.example"), read.books.getValue("personal").first().emails)
        assertEquals(listOf("open other", "other (exists \"email\")", "close other", "open personal", "personal (exists \"email\")", "close personal"), books.asked)
    }

    @Test
    fun `leaves out what is no address book, is switched off, isn't for suggestions, or is an organisation's directory`() {
        books.add("calendar", book = null, more = "\n[Calendar]\nBackendName=local\n")
        books.add("off", card("Off", "off@example.org"), enabled = false)
        books.add("account", book = null, enabled = false)
        books.add("of-an-account-off", card("Off", "off2@example.org"), book = "webdav", parent = "account")
        books.add("not-suggested", card("No", "no@example.org"), more = "\n[Autocomplete]\nIncludeMe=false\n")
        books.add("directory", card("All", "all@example.org"), book = "ldap")
        books.add("mine", card("Ada", "ada@example.org"), more = "\n[Autocomplete]\nIncludeMe=true\n")
        books.add("account-on", book = null)
        books.add("theirs", card("Bo", "bo@example.org"), book = "webdav", parent = "account-on")
        assertEquals(setOf("mine", "theirs"), read().books.keys)
        assertEquals(listOf("open mine", "open theirs"), books.asked.filter { it.startsWith("open") })
    }

    @Test
    fun `leaves out an Exchange or Microsoft 365 organisation's directory, not the person's own there`() {
        books.add("exchange", book = null, more = "\n[Ews Backend]\nGalUid=everyone\n")
        books.add("everyone", card("All", "all@example.org"), book = "ews", parent = "exchange", more = "\n[Autocomplete]\nIncludeMe=true\n\n[Exchange Web Services Folder]\nId=global-address-list\n")
        books.add("own-exchange", card("Ada", "ada@example.org"), book = "ews", parent = "exchange", more = "\n[Exchange Web Services Folder]\nId=made-up\n")
        books.add("users", card("All", "all@example.net"), book = "microsoft365", more = "\n[Microsoft365 Folder]\nId=folder-id::users\n")
        books.add("org", card("All", "all@example.net"), book = "microsoft365", more = "\n[Microsoft365 Folder]\nId=folder-id::orgContacts\n")
        books.add("own-365", card("Bo", "bo@example.net"), book = "microsoft365", more = "\n[Microsoft365 Folder]\nId=made-up\n")
        assertEquals(setOf("own-365", "own-exchange"), read().books.keys)
    }

    @Test
    fun `one that can't be read keeps who was in it, and the others are read`() {
        books.add("a", card("Ada", "ada@example.org"))
        books.add("b", card("Bo", "bo@example.org"))
        val before = read().books
        books.broken += "a"
        books.add("b", card("Bo", "bo@example.org"), card("Cy", "cy@example.org"))
        val now = read(before)
        assertEquals(1, now.failed)
        assertEquals(listOf("Ada"), now.books.getValue("a").map { it.name })
        assertEquals(listOf("Bo", "Cy"), now.books.getValue("b").map { it.name })
        // Never read, there is nothing of it.
        assertEquals(setOf("b"), read().books.keys)
    }

    @Test
    fun `one that opens and then doesn't give its people is closed too`() {
        books.add("a", card("Ada", "ada@example.org"))
        books.answering = { error("made up") }
        assertEquals(1, read().failed)
        assertEquals("close a", books.asked.last())
    }

    @Test
    fun `there are none on a bus without GNOME's, and asking whether there are opens nothing`() {
        assertTrue(gnome.available())
        assertEquals(emptyList<String>(), books.asked)
        books.close()
        assertFalse(gnome.available())
        assertThrows(Exception::class.java) { read() }
        assertFalse(GnomeContacts({ throw java.io.IOException("no bus") }).available())
    }

    @Test
    fun `there are none where its sources go by another name, as nothing could be read`() {
        books.add("a", card("Ada", "ada@example.org"))
        assertTrue(gnome.available())
        books.withoutSources()
        assertFalse(gnome.available())
    }

    @Test
    fun `turned off while one doesn't answer, it ends at once, asks no other and leaves no connection`() {
        books.add("a", card("Ada", "ada@example.org"))
        books.add("b", card("Bo", "bo@example.org"))
        val asked = CountDownLatch(1)
        val go = CountDownLatch(1)
        books.answering = { asked.countDown(); go.await(20, TimeUnit.SECONDS) }
        val made = CopyOnWriteArrayList<DBusConnection>()
        val contacts = ComputerContacts(GnomeContacts({ bus.connect().also { made += it } }))
        val before = Thread.getAllStackTraces().keys
        try {
            contacts.start()
            assertTrue(asked.await(20, TimeUnit.SECONDS))
            contacts.stop()
            val end = System.nanoTime() + 10_000_000_000
            fun left() = Thread.getAllStackTraces().keys.filter { it !in before && it.name == "computer contacts" }
            while (left().isNotEmpty() && System.nanoTime() < end) Thread.sleep(5)
            assertEquals(emptyList<Thread>(), left())
            assertEquals(listOf(false, false), made.map { it.isConnected })
            assertEquals(listOf("open a"), books.asked.filter { it.startsWith("open") })
        } finally {
            go.countDown()
        }
    }

    @Test
    fun `address books that belong to each other, or to what isn't there, are read`() {
        fun book(parent: String) = GnomeContacts.keyFile("[Data Source]\nEnabled=true\nParent=$parent\n[Address Book]\nBackendName=local")
        assertEquals(listOf("a", "b", "c"), GnomeContacts.wanted(mapOf("b" to book("a"), "a" to book("b"), "c" to book("gone"))))
    }

    companion object {
        @JvmStatic fun canRun() = FakeSecretService.canRun
    }

    @Test
    fun `photos in the cards, and in Evolution Data Server's own files, but never a file anywhere else or anything on the network`() {
        val evolution = Files.createDirectories(dir.resolve("share/evolution/addressbook/system/photos"))
        val face = org.liberationdata.mail.store.Samples.picture(64, 64)
        val other = org.liberationdata.mail.store.Samples.picture(32, 32, "png")
        Files.write(evolution.resolve("pas-id-1"), face)
        Files.write(dir.resolve("secret.jpg"), other)
        Files.createSymbolicLink(evolution.resolve("pas-id-out"), dir.resolve("secret.jpg"))
        fun with(name: String, photo: String) = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:$name\r\nEMAIL:${name.lowercase()}@example.org\r\n$photo\r\nEND:VCARD"
        books.add(
            "personal",
            with("Ada", "PHOTO;ENCODING=b;TYPE=PNG:" + java.util.Base64.getEncoder().encodeToString(other)),
            with("Bo", "PHOTO;VALUE=uri:${evolution.resolve("pas-id-1").toUri()}"),
            with("Cy", "PHOTO;VALUE=uri:${dir.resolve("secret.jpg").toUri()}"),
            with("Di", "PHOTO;VALUE=uri:${evolution.resolve("pas-id-out").toUri()}"),
            with("Ed", "PHOTO;VALUE=uri:file://${evolution}/../../../../secret.jpg"),
            with("Fy", "PHOTO;VALUE=uri:https://example.org/fy.jpg"),
        )
        val given = CopyOnWriteArrayList<ByteArray>()
        val keeper = object : PhotoKeeper {
            override fun keep(bytes: ByteArray): PhotoKept = PhotoKept.As(photoHash(bytes)).also { given += bytes }
        }
        val read = GnomeContacts(bus::connect, listOf(dir.resolve("share/evolution"))).read(emptyMap(), { false }, keeper)
        assertEquals(
            mapOf("Ada" to photoHash(other), "Bo" to photoHash(face), "Cy" to null, "Di" to null, "Ed" to null, "Fy" to null),
            read.books.getValue("personal").associate { it.name to it.photo },
        )
        assertEquals(2, given.size)
        // Where GLib finds Evolution Data Server's folders.
        assertEquals(listOf(Path.of("/d/evolution"), Path.of("/c/evolution")), GnomeContacts.evolutionFolders(mapOf("XDG_DATA_HOME" to "/d", "XDG_CACHE_HOME" to "/c"), "/home/ada"))
        assertEquals(listOf(Path.of("/home/ada/.local/share/evolution"), Path.of("/home/ada/.cache/evolution")), GnomeContacts.evolutionFolders(mapOf("XDG_DATA_HOME" to "relative"), "/home/ada"))
    }

    @Test
    fun `the account's own home is the one the app names, else user_home (#642)`() {
        assertEquals("/home/ada", org.liberationdata.mail.accountHome(mapOf("user.home" to "/home/ada")::get))
        assertEquals("/home/ada", org.liberationdata.mail.accountHome(mapOf("user.home" to "/tmp/other", "mail.account.home" to "/home/ada")::get))
    }

    @Test
    fun `the photos are looked for in the account's own home, also when the app gives Mail another (#642)`() {
        val before = System.getProperty("mail.account.home")
        System.setProperty("mail.account.home", "/home/ada")
        try {
            assertEquals(listOf(Path.of("/home/ada/.local/share/evolution"), Path.of("/home/ada/.cache/evolution")), GnomeContacts.evolutionFolders(emptyMap()))
        } finally {
            if (before == null) System.clearProperty("mail.account.home") else System.setProperty("mail.account.home", before)
        }
    }
}
