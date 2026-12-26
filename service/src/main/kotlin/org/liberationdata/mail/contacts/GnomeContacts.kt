package org.liberationdata.mail.contacts

import org.freedesktop.dbus.Tuple
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.ObjectManager
import org.liberationdata.mail.models.ServerDiscovery
import org.liberationdata.mail.store.Thumbnailer
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/*
 * GNOME's address books, kept by Evolution Data Server and shown by GNOME Contacts: asked for over the session bus. Its
 * interfaces with only what Mail calls, so nothing here could change a contact.
 */

/** Opens an address book by its id: where on the bus it then is. */
@DBusInterfaceName("org.gnome.evolution.dataserver.AddressBookFactory")
internal interface AddressBookFactory : DBusInterface {
    @Suppress("ktlint:standard:function-naming", "FunctionName")
    fun OpenAddressBook(uid: String): OpenedBook<String, String>
}

/** The two answers of OpenAddressBook. */
internal class OpenedBook<A, B>(@field:Position(0) val path: A, @field:Position(1) val bus: B) : Tuple()

@DBusInterfaceName("org.gnome.evolution.dataserver.AddressBook")
internal interface AddressBook : DBusInterface {
    @Suppress("ktlint:standard:function-naming", "FunctionName")
    fun Open(): List<String>

    /** The vCards that match [query], an S-expression of Evolution Data Server's own. */
    @Suppress("ktlint:standard:function-naming", "FunctionName")
    fun GetContactList(query: String): List<String>

    @Suppress("ktlint:standard:function-naming", "FunctionName")
    fun Close()
}

/**
 * GNOME's address books: those switched on there and not left out of its own suggestions ("Autocomplete" in each one's
 * settings), an online account's among them, as GNOME keeps a copy of it. An organisation's directory is left out
 * (LDAP, Exchange's Global Address List, Microsoft 365's): it is for asking as one types, not for reading whole.
 *
 * A card's photo is in it, or in a file of Evolution Data Server's own that it names (a `file:` URI): read only from
 * [photoFolders], where Evolution Data Server keeps them, never anywhere else a card names, and never from the network.
 */
class GnomeContacts(
    private val connect: () -> DBusConnection = { DBusConnectionBuilder.forSessionBus().withShared(false).build() },
    private val photoFolders: List<Path> = evolutionFolders(),
) : ComputerBooks {
    /** Its address books and its list of them are on the bus, or start when asked: a version with other names for either can't be read. */
    override fun available(): Boolean = runCatching {
        connect().use { bus ->
            val daemon = bus.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
            (daemon.ListActivatableNames() + daemon.ListNames()).toList().containsAll(listOf(BOOKS, SOURCES))
        }
    }.getOrDefault(false)

    override fun read(before: Map<String, List<Card>>, stop: () -> Boolean, photos: PhotoKeeper): ComputerBooks.Reading = connect().use { bus ->
        val factory = bus.getRemoteObject(BOOKS, FACTORY, AddressBookFactory::class.java)
        val read = LinkedHashMap<String, List<Card>>()
        var failed = 0
        for (uid in wanted(sources(bus))) {
            if (stop()) throw InterruptedException()
            try {
                read[uid] = cards(bus, factory, uid).map { (card, photo) -> withPhoto(card, photo, photos) }
            } catch (_: Exception) {
                if (stop()) throw InterruptedException()
                failed++
                before[uid]?.let { read[uid] = it }
            }
        }
        ComputerBooks.Reading(read, failed)
    }

    private fun cards(bus: DBusConnection, factory: AddressBookFactory, uid: String): List<Pair<Card, CardPhoto?>> {
        val at = factory.OpenAddressBook(uid)
        val book = bus.getRemoteObject(at.bus, at.path, AddressBook::class.java)
        book.Open()
        return try {
            book.GetContactList(WITH_EMAIL).mapNotNull(VCards::withPhoto)
        } finally {
            runCatching { book.Close() }
        }
    }

    /** [card] with its [photo] kept, where it is in the card or in a file of Evolution Data Server's; else as it is. */
    private fun withPhoto(card: Card, photo: CardPhoto?, photos: PhotoKeeper): Card {
        if (photo == null || card.emails.isEmpty()) return card
        val bytes = when (photo) {
            is CardPhoto.Inline -> photo.bytes
            is CardPhoto.At -> photoFile(photo.uri) ?: return card
        }
        return (photos.keep(bytes) as? PhotoKept.As)?.let { card.copy(photo = it.hash) } ?: card
    }

    /** The file [uri] names, when it is one of Evolution Data Server's in [photoFolders], as they really are (no link leads out), and small enough. */
    internal fun photoFile(uri: String): ByteArray? = runCatching {
        val u = URI(uri.trim())
        if (!u.scheme.equals("file", ignoreCase = true) || u.rawQuery != null || u.host?.let { it.isNotEmpty() && it != "localhost" } == true) return null
        val file = Path.of(URI("file", null, u.path, null)).toRealPath()
        val inside = photoFolders.any { f -> runCatching { file.startsWith(f.toRealPath()) }.getOrDefault(false) }
        if (!inside || !Files.isRegularFile(file) || Files.size(file) > Thumbnailer.PHOTO_BYTES) return null
        Files.newInputStream(file).use { it.readNBytes(Thumbnailer.PHOTO_BYTES + 1) }.takeIf { it.size <= Thumbnailer.PHOTO_BYTES }
    }.getOrNull()

    /** Each source's settings by its id: address books, calendars and accounts alike, as key files. */
    private fun sources(bus: DBusConnection): Map<String, Map<String, Map<String, String>>> =
        bus.getRemoteObject(SOURCES, MANAGER, ObjectManager::class.java).GetManagedObjects().values.mapNotNull { it[SOURCE] }.mapNotNull { its ->
            val uid = its["UID"]?.value as? String ?: return@mapNotNull null
            uid to keyFile(its["Data"]?.value as? String ?: return@mapNotNull null)
        }.toMap()

    companion object {
        const val BOOKS = "org.gnome.evolution.dataserver.AddressBook10"
        const val FACTORY = "/org/gnome/evolution/dataserver/AddressBookFactory"
        const val SOURCES = "org.gnome.evolution.dataserver.Sources5"
        const val MANAGER = "/org/gnome/evolution/dataserver/SourceManager"
        const val SOURCE = "org.gnome.evolution.dataserver.Source"
        private val DIRECTORIES_365 = setOf("folder-id::orgContacts", "folder-id::users")
        private const val WITH_EMAIL = "(exists \"email\")"

        /** Where Evolution Data Server keeps photos: its data (a local address book's) and its cache (an online account's), as GLib finds them. It runs in the person's session, so in the account's own home, also when the app gives Mail another (#642). */
        fun evolutionFolders(env: Map<String, String> = System.getenv(), home: String = ServerDiscovery.accountHome()): List<Path> = listOf(
            env["XDG_DATA_HOME"]?.takeIf { it.startsWith("/") } ?: "$home/.local/share",
            env["XDG_CACHE_HOME"]?.takeIf { it.startsWith("/") } ?: "$home/.cache",
        ).map { Path.of(it, "evolution") }

        internal fun wanted(sources: Map<String, Map<String, Map<String, String>>>): List<String> = sources.filter { (uid, its) ->
            val book = its["Address Book"] ?: return@filter false
            !directory(uid, its, sources) && its["Autocomplete"]?.get("IncludeMe") != "false" && on(uid, sources)
        }.keys.sorted()

        /** An organisation's: an Exchange account names its own in its settings, and Microsoft 365's have ids of their own (evolution-ews). */
        private fun directory(uid: String, its: Map<String, Map<String, String>>, sources: Map<String, Map<String, Map<String, String>>>): Boolean =
            its["Address Book"]?.get("BackendName").equals("ldap", ignoreCase = true) ||
                its["Microsoft365 Folder"]?.get("Id") in DIRECTORIES_365 ||
                sources.values.any { source -> source.values.any { it["GalUid"] == uid } }

        /** It and what it belongs to (an online account) are switched on: an account switched off keeps its address books. */
        private fun on(uid: String, sources: Map<String, Map<String, Map<String, String>>>): Boolean {
            var at: String? = uid
            val seen = HashSet<String>()
            while (at != null && seen.add(at)) {
                val its = sources[at]?.get("Data Source") ?: return true
                if (its["Enabled"] == "false") return false
                at = its["Parent"]?.ifEmpty { null }
            }
            return true
        }

        /** A key file's groups with their keys (GLib's GKeyFile); a language's own ("DisplayName[de]") as keys of their own. */
        internal fun keyFile(text: String): Map<String, Map<String, String>> {
            val groups = LinkedHashMap<String, LinkedHashMap<String, String>>()
            var group: MutableMap<String, String>? = null
            for (line in text.lineSequence().map { it.trim() }) when {
                line.startsWith("[") && line.endsWith("]") -> group = groups.getOrPut(line.substring(1, line.length - 1)) { LinkedHashMap() }
                line.startsWith("#") || '=' !in line -> Unit
                else -> group?.put(line.substringBefore('=').trim(), line.substringAfter('=').trim())
            }
            return groups
        }
    }
}
