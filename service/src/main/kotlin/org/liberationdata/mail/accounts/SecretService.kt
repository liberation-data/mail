package org.liberationdata.mail.accounts

import com.github.javakeyring.PasswordAccessException
import org.freedesktop.dbus.ObjectPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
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
 * Opening it asks for the keyring to be unlocked, so a service that can't answer that yet is found out here, where another
 * try or another keyring can follow. Then each of [get] (but for its `ask`), [put] and [delete] asks once at most, as that may wait [promptTime].
 *
 * A value travels encrypted for a session, which the service forgets when it starts again (an update, a crash); nothing
 * says so but values no longer given or kept. An unlocked keyring that does that gets a new session, and is asked once more.
 */
internal class SecretService(private val connection: DBusConnection = sessionBus(), private val promptTime: Duration = Duration.ofSeconds(120)) : AutoCloseable {
    private val service = Service(connection)
    private val collection = Collection(Static.Convert.toObjectPath(Static.ObjectPaths.DEFAULT_COLLECTION), service)
    private var session = try { newSession().also { unlock() } } catch (e: Exception) { close(); throw e }

    /** The value of the one entry with [its] attributes; null: there is none, or more. Throws if it isn't given, or the search isn't answered. [ask]: to unlock, if need be. */
    fun get(its: Map<String, String>, ask: Boolean = true): String? {
        val unlocked = if (ask) unlock() else !collection.isLocked
        // Where there is no default collection, it is never unlocked and no search is answered: no entry either.
        val found = collection.searchItems(its) ?: if (unlocked) throw PasswordAccessException("The keyring didn't answer") else return null
        val entry = found.singleOrNull() ?: return null
        return read(entry) ?: inNewSession { read(entry) } ?: throw PasswordAccessException("The keyring didn't give the entry")
    }

    /** Keeps [value] in the one entry with [its] attributes, made if there is none, and reads it back. Throws if it isn't there then. */
    fun put(label: String, its: Map<String, String>, value: String) {
        if (!unlock()) throw PasswordAccessException("The keyring is locked")
        val entry = written(label, its, value) ?: inNewSession { written(label, its, value) } ?: throw PasswordAccessException("The keyring didn't keep the entry")
        // Others: from before, or one that was there after all when the search wasn't answered in time. With two, neither is given.
        (paths(its) - entry).forEach(::delete)
    }

    fun delete(its: Map<String, String>) {
        unlock()
        paths(its).forEach(::delete)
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

    private fun delete(entry: ObjectPath) {
        ask(Item(entry, service).delete() ?: throw PasswordAccessException("The keyring didn't delete the entry"))
    }

    /** Whether the keyring is unlocked, asked for if it isn't. */
    private fun unlock(): Boolean {
        if (!collection.isLocked) return true
        ask((service.unlock(listOf(collection.path)) ?: throw PasswordAccessException("No keyring service answers")).b)
        return !collection.isLocked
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
            val to = service.messageHandler
            to.send(Static.Service.SECRETS, question.path, Static.Interfaces.PROMPT, "Prompt", "s", "")
            if (!answered.await(promptTime.toMillis(), TimeUnit.MILLISECONDS)) to.send(Static.Service.SECRETS, question.path, Static.Interfaces.PROMPT, "Dismiss", "")
        } finally {
            connection.removeSigHandler(PromptSignals.Completed::class.java, listen)
        }
    }

    override fun close() = connection.close()

    private companion object {
        /** The path that stands for no entry, or no question. */
        const val NONE = "/"

        fun sessionBus(): DBusConnection = DBusConnectionBuilder.forSessionBus().withShared(false).build()
    }
}
