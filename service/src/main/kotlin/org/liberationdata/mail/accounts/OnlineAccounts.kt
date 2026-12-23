package org.liberationdata.mail.accounts

import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.ObjectManager
import org.freedesktop.dbus.types.Variant
import org.liberationdata.mail.imap.ImapRequest
import org.liberationdata.mail.imap.Presets
import org.liberationdata.mail.imap.Security

/** GNOME's PasswordBased interface: an account's passwords, by what each is for. */
@DBusInterfaceName("org.gnome.OnlineAccounts.PasswordBased")
internal interface PasswordBased : DBusInterface {
    @Suppress("ktlint:standard:function-naming", "FunctionName")
    fun GetPassword(id: String): String
}

/**
 * An account signed in to in GNOME's Settings, with its mail switched on there. [id] is GNOME's own for it, the same for
 * as long as it is there. [imap]: how an IMAP account's servers are reached, not yet checked; null for another provider's.
 */
data class OnlineAccount(val id: String, val provider: String, val email: String, val imap: ImapRequest? = null)

/**
 * GNOME Online Accounts (#308): the accounts signed in to in GNOME's Settings, asked over the session bus. Only read:
 * nothing here changes an account there. Everything is asked for afresh, as one can be switched off or removed at any time.
 */
class OnlineAccounts(private val connect: () -> DBusConnection = { DBusConnectionBuilder.forSessionBus().withShared(false).build() }) {
    /** Those with mail switched on; none where there is no GNOME Online Accounts, or it doesn't answer. */
    fun list(): List<OnlineAccount> = runCatching(::ask).getOrDefault(emptyList())

    /** Those of [list], but that it throws when GNOME doesn't answer: that is no word on any account. */
    fun ask(): List<OnlineAccount> = connect().use { bus -> objects(bus).values.mapNotNull(::account) }

    /**
     * The password of account [id]'s IMAP server, or [smtp] its SMTP one, which GNOME keeps apart; null: it isn't there any
     * more, or its mail is switched off. Throws when GNOME doesn't answer or give it (its keyring is locked, say), which is
     * no word on the account.
     */
    fun password(id: String, smtp: Boolean = false): String? = connect().use { bus ->
        val path = objects(bus).entries.firstOrNull { account(it.value)?.id == id }?.key ?: return null
        bus.getRemoteObject(NAME, path, PasswordBased::class.java).GetPassword(if (smtp) "smtp-password" else "imap-password")
    }

    /** Each object's interfaces with their properties, by its path. */
    private fun objects(bus: DBusConnection): Map<String, Map<String, Map<String, Variant<*>>>> =
        bus.getRemoteObject(NAME, ROOT, ObjectManager::class.java).GetManagedObjects().mapKeys { it.key.path }

    /** Null for what is no account, or one whose mail is switched off: its Mail interface is gone then. */
    private fun account(its: Map<String, Map<String, Variant<*>>>): OnlineAccount? {
        val account = its["$NAME.Account"] ?: return null
        val mail = its["$NAME.Mail"] ?: return null
        val id = account.text("Id") ?: return null
        val email = mail.text("EmailAddress")?.lowercase() ?: return null
        val provider = account.text("ProviderType") ?: return null
        return OnlineAccount(id, provider, email, if ("$NAME.PasswordBased" in its) servers(email, mail) else null)
    }

    private fun servers(email: String, mail: Map<String, Variant<*>>): ImapRequest? {
        val (host, port) = hostAndPort(mail.text("ImapHost") ?: return null)
        // One that takes mail with no sign-in is left out: Mail always signs in, and its password isn't for that server.
        val smtp = mail.text("SmtpHost")?.takeIf { mail["SmtpUseAuth"]?.value != false }?.let(::hostAndPort)
        return ImapRequest(
            email = email, service = Presets.OTHER, imapHost = host, imapPort = port, imapSecurity = security(mail, "Imap"),
            smtpHost = smtp?.first, smtpPort = smtp?.second, smtpSecurity = smtp?.let { security(mail, "Smtp") }, username = mail.text("ImapUserName"), smtpUsername = mail.text("SmtpUserName"),
        )
    }

    private fun security(mail: Map<String, Variant<*>>, of: String): String = when {
        mail["${of}UseSsl"]?.value == true -> Security.SSL
        mail["${of}UseTls"]?.value == true -> Security.STARTTLS
        else -> Security.NONE
    }

    /** GNOME keeps a server as `host` or `host:port`. */
    private fun hostAndPort(of: String): Pair<String, Int?> =
        of.substringAfterLast(':', "").toIntOrNull()?.let { of.substringBeforeLast(':') to it } ?: (of to null)

    private fun Map<String, Variant<*>>.text(name: String): String? = (this[name]?.value as? String)?.trim()?.ifEmpty { null }

    companion object {
        const val NAME = "org.gnome.OnlineAccounts"
        const val ROOT = "/org/gnome/OnlineAccounts"
    }
}
