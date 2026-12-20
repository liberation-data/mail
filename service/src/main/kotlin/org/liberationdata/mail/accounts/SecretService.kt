package org.liberationdata.mail.accounts

import com.github.javakeyring.PasswordAccessException
import org.freedesktop.dbus.ObjectPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusSigHandler
import org.freedesktop.secret.Collection
import org.freedesktop.secret.Item
import org.freedesktop.secret.Service
import org.freedesktop.secret.Static
import org.freedesktop.secret.TransportEncryption
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.freedesktop.secret.interfaces.Prompt as PromptSignals

/**
 * Linux's Secret Service (GNOME's, KWallet's, KeePassXC's): the entries of its default collection, found by their
 * attributes. Through the library java-keyring uses, which answers null for whatever the service refuses or doesn't
 * answer in 2 s. java-keyring's own SimpleCollection asks to unlock the keyring before each call, and doesn't say when it
 * stayed locked, or that a write was refused.
 *
 * [unlock] alone asks the person to unlock the keyring, and may wait [promptTime] for them: [get], [put] and [delete]
 * throw while it is locked ([KeyringNotOpenException]). A service that doesn't answer isn't opened, so that another try or
 * another keyring can follow.
 *
 * A value travels encrypted for a session, which the service forgets when it starts again (an update, a crash); nothing
 * says so but values no longer given or kept. An unlocked keyring that does that gets a new session, and is asked once more.
 */
internal class SecretService(private val connection: DBusConnection = sessionBus(), private val promptTime: Duration = Duration.ofSeconds(120)) : AutoCloseable {
    private val service = Service(connection)
    private val collection = Collection(Static.Convert.toObjectPath(Static.ObjectPaths.DEFAULT_COLLECTION), service)
    private var session = try {
        newSession().also { if (state() == KeyringState.MISSING) throw PasswordAccessException("No keyring service answers") }
    } catch (e: Exception) {
        close()
        throw e
    }

    /**
     * Whether it is locked, looked at without asking anyone. Looked at now and then, not waited for: what each service
     * says as it is unlocked differs, and none says it every time. GNOME's and oo7's send PropertiesChanged and
     * CollectionChanged, but not GNOME's when the login itself unlocks it; KWallet's and KeePassXC's only CollectionChanged,
     * which KeePassXC sends for much else. The spec names no signal for it.
     */
    fun state(): KeyringState = when (collection.locked()) {
        false -> KeyringState.OPEN
        true -> KeyringState.LOCKED
        // No default collection: never unlocked, and no entry in it. Else the service doesn't answer.
        null -> if (service.readAlias("default")?.path == NONE) KeyringState.OPEN else KeyringState.MISSING
    }

    /** Null: not answered. The library's own isLocked takes that for locked. */
    private fun Collection.locked(): Boolean? =
        service.messageHandler.getProperty(Static.Service.SECRETS, path.path, Static.Interfaces.COLLECTION, "Locked")?.value as? Boolean

    /** Throws unless the keyring can be read and written now. False: there is no default collection. */
    private fun open(): Boolean = collection.locked()?.let { if (it) throw KeyringNotOpenException(KeyringState.LOCKED) else true }
        ?: state().let { if (it == KeyringState.OPEN) false else throw KeyringNotOpenException(it) }

    /** The value of the one entry with [its] attributes; null: there is none, or more. Throws if it isn't given, or the search isn't answered. */
    fun get(its: Map<String, String>): String? {
        if (!open()) return null
        val entry = search(its).singleOrNull()
        val value = entry?.let { read(it) ?: inNewSession { read(it) } }
        // Locked or gone since: KeePassXC finds nothing then.
        if (value == null) open()
        return if (entry == null || value != null) value else throw PasswordAccessException("The keyring didn't give the entry")
    }

    /** Keeps [value] in the one entry with [its] attributes, made if there is none, and reads it back. Throws if it isn't there then. */
    fun put(label: String, its: Map<String, String>, value: String) {
        if (!open()) throw PasswordAccessException("There is no default keyring")
        val entry = written(label, its, value) ?: inNewSession { written(label, its, value) } ?: throw PasswordAccessException("The keyring didn't keep the entry")
        // Others: from before, or one that was there after all when the search wasn't answered in time. With two, neither is given.
        (paths(its) - entry).forEach(::delete)
    }

    /** Deletes every entry with [its] attributes, and looks again: throws if one is still there, or that isn't answered. [ask]: the person, where the service wants its own yes (KeePassXC). */
    fun delete(its: Map<String, String>, ask: Boolean = true) {
        if (!open()) throw PasswordAccessException("There is no default keyring")
        for (entry in search(its)) Item(entry, service).delete()?.let { if (ask) ask(it) else dismiss(it) }
        // Locked or gone since, nothing found says nothing.
        if (search(its).isNotEmpty() || !open()) throw PasswordAccessException("The keyring didn't delete the entry")
    }

    /** The entry that now holds [value], seen to; null: none does. */
    private fun written(label: String, its: Map<String, String>, value: String): ObjectPath? {
        val entry = paths(its).firstOrNull()
        if (entry != null) {
            session.encrypt(value).use { Item(entry, service).setSecret(it) }
            return entry.takeIf { read(it) == value }
        }
        val made = session.encrypt(value).use { collection.createItem(Item.createProperties(label, its), it, false) } ?: return null
        if (made.a.path != NONE) return made.a.takeIf { read(it) == value }
        // It asks the person first (KeePassXC). Their no is the answer: not asked again in a new session.
        ask(made.b)
        return paths(its).firstOrNull { read(it) == value } ?: throw PasswordAccessException("The keyring was told not to keep the entry")
    }

    /** [again] in a new session, if the keyring is unlocked and so has no other reason to refuse; else null. */
    private fun <T> inNewSession(again: () -> T?): T? {
        if (collection.isLocked) return null
        session = newSession()
        return again()
    }

    private fun newSession() = TransportEncryption(service).apply {
        initialize()
        if (!openSession()) throw PasswordAccessException("No keyring service answers")
        generateSessionKey()
    }

    /** Null also for one encrypted for another session than [session]: a service may give its path to another after it starts again. */
    private fun read(entry: ObjectPath): String? = runCatching {
        Item(entry, service).getSecret(service.session.path)?.use { String(session.decrypt(it)) }
    }.getOrNull()

    private fun paths(its: Map<String, String>): List<ObjectPath> = collection.searchItems(its).orEmpty()

    private fun search(its: Map<String, String>): List<ObjectPath> = collection.searchItems(its) ?: throw PasswordAccessException("The keyring didn't answer")

    private fun delete(entry: ObjectPath) {
        ask(Item(entry, service).delete() ?: throw PasswordAccessException("The keyring didn't delete the entry"))
    }

    /** Asks the person to unlock the keyring, if it is locked, and waits for them. The one thing here that does. */
    fun unlock() {
        if (collection.locked() == true) service.unlock(listOf(collection.path))?.let { ask(it.b) }
    }

    /**
     * The service's question put to the person, and waited for. Not by the library's own wait: that takes the answer to an
     * earlier question of the same name for this one's, and a service that starts again counts its questions from 1 again.
     * Nor its own Prompt: that puts only questions named p… or u…, and KeePassXC's are named otherwise.
     */
    private fun ask(question: ObjectPath) {
        if (question.path == NONE) return
        val answered = CountDownLatch(1)
        val listen = DBusSigHandler<PromptSignals.Completed> { if (it.path == question.path) answered.countDown() }
        connection.addSigHandler(PromptSignals.Completed::class.java, listen)
        try {
            service.messageHandler.send(Static.Service.SECRETS, question.path, Static.Interfaces.PROMPT, "Prompt", "s", "")
            if (!answered.await(promptTime.toMillis(), TimeUnit.MILLISECONDS)) dismiss(question)
        } finally {
            connection.removeSigHandler(PromptSignals.Completed::class.java, listen)
        }
    }

    private fun dismiss(question: ObjectPath) {
        if (question.path != NONE) service.messageHandler.send(Static.Service.SECRETS, question.path, Static.Interfaces.PROMPT, "Dismiss", "")
    }

    override fun close() = connection.close()

    companion object {
        /** The path that stands for no entry, or no question. */
        private const val NONE = "/"

        /** Whether there is one on the session bus, or the bus can start one: it may not answer yet. */
        fun installed(): Boolean = runCatching {
            sessionBus().use {
                val bus = it.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
                bus.NameHasOwner(Static.Service.SECRETS) || Static.Service.SECRETS in bus.ListActivatableNames()
            }
        }.getOrDefault(false)

        private fun sessionBus(): DBusConnection = DBusConnectionBuilder.forSessionBus().withShared(false).build()
    }
}
