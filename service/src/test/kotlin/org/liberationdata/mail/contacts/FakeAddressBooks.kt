package org.liberationdata.mail.contacts

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.ObjectManager
import org.freedesktop.dbus.types.Variant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Evolution Data Server on a test's own bus, never the user's: its address books and everyone in them made up. */
internal class FakeAddressBooks(private val bus: DBusConnection) : AutoCloseable {
    private val sources = ConcurrentHashMap<String, String>()
    private val cards = ConcurrentHashMap<String, List<String>>()
    /** Those opened and not closed since: only these answer. */
    private val opened: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Those that can't be opened. */
    val broken: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Called as one's people are asked for, by its id, before it answers. */
    @Volatile var answering: (uid: String) -> Unit = {}
    /** What was asked of them, in order. */
    val asked = CopyOnWriteArrayList<String>()

    init {
        bus.requestBusName(GnomeContacts.SOURCES)
        bus.requestBusName(GnomeContacts.BOOKS)
        bus.requestBusName(BACKEND)
        bus.exportObject(GnomeContacts.MANAGER, object : ObjectManager {
            override fun GetManagedObjects() = sources.entries.associate { (uid, data) ->
                DBusPath("${GnomeContacts.MANAGER}/${uid.replace('-', '_')}") to mapOf<String, Map<String, Variant<*>>>(GnomeContacts.SOURCE to mapOf("UID" to Variant(uid), "Data" to Variant(data)))
            }
            override fun getObjectPath() = GnomeContacts.MANAGER
            override fun isRemote() = false
        })
        bus.exportObject(GnomeContacts.FACTORY, object : AddressBookFactory {
            override fun OpenAddressBook(uid: String): OpenedBook<String, String> {
                asked += "open $uid"
                check(uid !in broken) { "made up" }
                return OpenedBook(at(uid), BACKEND)
            }
            override fun getObjectPath() = GnomeContacts.FACTORY
            override fun isRemote() = false
        })
    }

    /** A source as GNOME keeps one: an address book when [book], with [more] settings after its own. */
    fun add(uid: String, vararg vcards: String, book: String? = "local", parent: String = "", enabled: Boolean = true, more: String = "") {
        val address = if (book == null) "" else "\n[Address Book]\nBackendName=$book\nOrder=0\n"
        sources[uid] = "\n[Data Source]\nDisplayName=$uid\nDisplayName[de]=$uid\nEnabled=$enabled\nParent=$parent\n$address$more"
        if (cards.put(uid, vcards.toList()) == null) bus.exportObject(at(uid), object : AddressBook {
            override fun Open(): List<String> = listOf("").also { opened += uid }
            override fun GetContactList(query: String): List<String> {
                check(uid in opened) { "not opened" }
                asked += "$uid $query"
                answering(uid)
                return cards.getValue(uid)
            }
            override fun Close() {
                opened -= uid
                asked += "close $uid"
            }
            override fun getObjectPath() = at(uid)
            override fun isRemote() = false
        })
    }

    /** Another version of it, whose sources go by another name. */
    fun withoutSources() = bus.releaseBusName(GnomeContacts.SOURCES)

    /** Where on the bus it is: a path there has no hyphens. */
    private fun at(uid: String) = "/books/${uid.replace('-', '_')}"

    override fun close() = bus.close()

    companion object {
        private const val BACKEND = "org.gnome.evolution.dataserver.Subprocess.Backend.AddressBookx1"

        fun card(name: String, vararg emails: String) = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:$name\r\n${emails.joinToString("") { "EMAIL;TYPE=INTERNET:$it\r\n" }}END:VCARD"
    }
}
