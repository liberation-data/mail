package org.liberationdata.mail.accounts

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.ObjectManager
import org.freedesktop.dbus.types.Variant
import java.util.concurrent.ConcurrentHashMap

/** GNOME Online Accounts on a test's own bus ([FakeSecretService]), never the user's: its accounts and their passwords made up. */
internal class FakeOnlineAccounts(private val bus: DBusConnection) : AutoCloseable {
    private val accounts = ConcurrentHashMap<String, Map<String, Map<String, Variant<*>>>>()
    /** The IMAP accounts', by id; and those of their SMTP servers. */
    private val smtpPasswords = ConcurrentHashMap<String, String>()
    private val passwords = ConcurrentHashMap<String, String>()

    /** It gives no password, as while its keyring is locked. */
    @Volatile var locked = false

    init {
        bus.requestBusName(OnlineAccounts.NAME)
        bus.exportObject(OnlineAccounts.ROOT, object : ObjectManager {
            override fun GetManagedObjects() = accounts.entries.associate { DBusPath(path(it.key)) to it.value }
            override fun getObjectPath() = OnlineAccounts.ROOT
            override fun isRemote() = false
        })
    }

    private fun path(id: String) = "${OnlineAccounts.ROOT}/Accounts/$id"

    /** An IMAP account as GNOME has one, its mail switched on, with [mail]'s properties over the usual ones. Its SMTP password is the same unless [setSmtpPassword] says. */
    fun addImap(id: String, email: String, password: String, vararg mail: Pair<String, Any>) {
        smtpPasswords[id] = password
        val its = mapOf<String, Any>(
            "EmailAddress" to email, "ImapHost" to "imap.example.org", "ImapUserName" to email, "ImapUseSsl" to true, "ImapUseTls" to false,
            "SmtpHost" to "smtp.example.org:2587", "SmtpUseSsl" to false, "SmtpUseTls" to true,
        ) + mail
        accounts[id] = mapOf(account(id, "imap_smtp"), "${OnlineAccounts.NAME}.PasswordBased" to emptyMap(), "${OnlineAccounts.NAME}.Mail" to its.mapValues { Variant(it.value) })
        // Given again, it is the same object still.
        if (passwords.put(id, password) == null) bus.exportObject(path(id), object : PasswordBased {
            override fun GetPassword(of: String) = when {
                locked -> throw IllegalStateException("made up")
                of == "imap-password" -> passwords.getValue(id)
                of == "smtp-password" -> smtpPasswords.getValue(id)
                else -> throw IllegalStateException("made up")
            }
            override fun getObjectPath() = path(id)
            override fun isRemote() = false
        })
    }

    fun setSmtpPassword(id: String, password: String) {
        smtpPasswords[id] = password
    }

    fun addGoogle(id: String, email: String) {
        accounts[id] = mapOf(account(id, "google"), "${OnlineAccounts.NAME}.OAuth2Based" to emptyMap(), "${OnlineAccounts.NAME}.Mail" to mapOf("EmailAddress" to Variant(email)))
    }

    /** Its mail switched off in GNOME's Settings: the account stays, its Mail interface goes. */
    fun switchOff(id: String) {
        accounts.computeIfPresent(id) { _, its -> its - "${OnlineAccounts.NAME}.Mail" }
    }

    private fun account(id: String, provider: String) = "${OnlineAccounts.NAME}.Account" to mapOf<String, Variant<*>>("Id" to Variant(id), "ProviderType" to Variant(provider))

    override fun close() = bus.close()
}
