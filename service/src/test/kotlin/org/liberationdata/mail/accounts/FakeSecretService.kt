package org.liberationdata.mail.accounts

import at.favre.lib.crypto.HKDF
import org.freedesktop.dbus.ObjectPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.connections.transports.TransportBuilder
import org.freedesktop.dbus.errors.Error
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.messages.Message
import org.freedesktop.dbus.messages.MethodCall
import org.freedesktop.dbus.messages.MethodReturn
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.freedesktop.secret.Static
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.interfaces.DHPublicKey
import javax.crypto.spec.DHParameterSpec
import javax.crypto.spec.DHPublicKeySpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A Secret Service on a session bus of its own, its configuration in [dir] and its socket in the run's temp folder
 * (dbus-daemon refuses a socket path of 100 characters or more, and [dir] may be deep in it, #305): never the user's
 * bus or keyring, whatever the environment says, and a bus that starts no service itself ([canRun]: where there is a
 * dbus-daemon). It refuses as GNOME's does: with an error on the bus, which the library answers null for. Its calls
 * are read and answered as messages: dbus-java keeps one class for an interface's name, and the library has its own.
 */
class FakeSecretService(dir: Path) : AutoCloseable {
    class Entry(val its: Map<String, String>, @Volatile var value: String)

    /** By path. */
    val entries = ConcurrentHashMap<String, Entry>()
    /** Its sessions' keys, by path. */
    private val sessions = ConcurrentHashMap<String, SecretKeySpec>()
    private val made = AtomicInteger()
    private val questions = ConcurrentHashMap<String, () -> Unit>()

    @Volatile var locked = false
    /** What the person says to its questions; null: nothing. */
    @Volatile var answer: Boolean? = true
    /** Asks before it makes an entry, and names its questions, as KeePassXC does. */
    @Volatile var asksToKeep = false
    /** Takes a write and keeps nothing, with no word of it. */
    @Volatile var drops = false
    /** It has no default collection: nothing in it is found, nor unlocked. */
    @Volatile var noDefault = false
    /** Asks before it deletes an entry, as KeePassXC can. */
    @Volatile var asksToDelete = false
    /** The next search isn't answered in time: here, with nothing found. */
    @Volatile var slowSearch = false
    /** The calls it doesn't answer, by name: here, with an error, which the library takes the same. */
    @Volatile var silent = emptySet<String>()
    /** How many questions the person was asked, and sessions opened. */
    val asked = AtomicInteger()
    val opened = AtomicInteger()

    /** A short name, directly in the run's temp folder: removed at [close], and with the folder if the run is killed. */
    private val socket: Path =
        Path.of(System.getProperty("java.io.tmpdir")).resolve("bus-${UUID.randomUUID().toString().take(8)}")
    private val bus: Process = ProcessBuilder(
        "dbus-daemon", "--nofork", "--nopidfile", "--print-address",
        "--config-file=" + Files.writeString(dir.resolve("bus.conf"), """
            <!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN" "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
            <busconfig>
              <listen>unix:path=$socket</listen>
              <policy context="default"><allow send_destination="*"/><allow eavesdrop="true"/><allow own="*"/></policy>
            </busconfig>
        """.trimIndent()),
    ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    /** Said once it listens. */
    private val address: String = bus.inputReader().readLine()
    private val transport = TransportBuilder.create(address).build()

    /** The bus's answers waited for ([askBus]), by the serial of the call they answer: set before the reader starts. */
    private val replies = ConcurrentHashMap<Long, CompletableFuture<Message>>()

    init {
        write(busCall("Hello", ""))
        write(busCall("RequestName", "su", Static.Service.SECRETS, UInt32(0)))
        // The two are answered, and so the name is taken, once the last of them is.
        repeat(2) { while (transport.readMessage() !is MethodReturn) { /* NameAcquired, which the bus sends too. */ } }
        Thread.ofPlatform().daemon().name("fake-secrets").start {
            runCatching {
                while (true) when (val m = transport.readMessage()) {
                    is MethodCall -> serve(m)
                    is MethodReturn, is Error -> replies.remove(m.replySerial)?.complete(m)
                    else -> {}
                }
            }
        }
    }

    /**
     * Asks the bus, and waits for its answer: until then a client's call, on a connection of its own, may still reach the
     * bus first, and find the name as it was (#321).
     */
    private fun askBus(name: String, types: String, vararg args: Any) {
        val call = busCall(name, types, *args)
        val answer = CompletableFuture<Message>().also { replies[call.serial] = it }
        write(call)
        val got = answer.get(20, TimeUnit.SECONDS)
        check(got !is Error) { "the bus refused $name: ${got.name}" }
    }

    /** A client's connection to this bus. */
    fun connect(): DBusConnection = DBusConnectionBuilder.forAddress(address).withShared(false).build()

    /** It starts again: no session is known, its questions are counted from 1, and it is locked if [locked]. */
    fun startAgain(locked: Boolean = false) {
        sessions.clear()
        questions.clear()
        this.locked = locked
    }

    /** Gone from the bus, as where none is installed: once this returns, a client's call finds no one there. */
    fun leave() = askBus("ReleaseName", "s", Static.Service.SECRETS)

    /** Back on it: once this returns, a client's call reaches it. */
    fun comeBack() = askBus("RequestName", "su", Static.Service.SECRETS, UInt32(0))

    fun add(its: Map<String, String>, value: String): ObjectPath =
        path("${Static.ObjectPaths.DEFAULT_COLLECTION}/i${made.incrementAndGet()}").also { entries[it.path] = Entry(its, value) }

    override fun close() {
        transport.close()
        bus.destroy()
        bus.waitFor()
        Files.deleteIfExists(socket)
    }

    /** One at a time: the test's and the service's own. */
    @Synchronized private fun write(message: Message) = transport.writeMessage(message)

    private fun busCall(name: String, types: String, vararg args: Any) =
        MethodCall("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", name, 0, types, *args)

    private fun path(path: String) = ObjectPath("", path)
    private val none = path("/")

    private class Refused(val why: String) : Exception()

    private fun serve(call: MethodCall) {
        val answer = try {
            if (call.name in silent) throw Refused("NoSuchObject")
            val (types, args) = answerTo(call.name, call.path, call.parameters.orEmpty())
            MethodReturn(call, types, *args.toTypedArray())
        } catch (e: Refused) {
            Error(call.source, "org.freedesktop.Secret.Error.${e.why}", call.serial, "s", "made up")
        }
        write(answer)
        if (call.name == "Prompt") answerPrompt(call.path)
    }

    /** The answer's D-Bus types, and its values. */
    private fun answerTo(call: String, path: String, args: Array<*>): Pair<String, List<Any>> = when (call) {
        "OpenSession" -> openSession(bytes((args[1] as Variant<*>).value))
        "Get" -> "v" to listOf(Variant(if (noDefault) throw Refused("NoSuchObject") else locked))
        "Unlock" -> "aoo" to if (locked && !noDefault) listOf(emptyList<ObjectPath>(), question { locked = false }) else listOf(args[0]!!, none)
        "ReadAlias" -> "o" to listOf(if (noDefault) none else path("${Static.ObjectPaths.DEFAULT_COLLECTION}/login"))
        "SearchItems" -> if (noDefault) throw Refused("NoSuchObject") else "ao" to listOf(if (slowSearch) emptyList() else entries.filterValues { it.its == args[0] }.keys.sorted().map(::path)).also { slowSearch = false }
        "CreateItem" -> "oo" to createItem(args[0] as Map<*, *>, open(args[1]))
        "GetSecret" -> "(oayays)" to listOf(sealed((args[0] as ObjectPath).path, entry(path).value))
        "SetSecret" -> "" to emptyList<Any>().also { open(args[0]).let { if (!drops) entry(path).value = it } }
        "Delete" -> "o" to listOf(if (asksToDelete) question { entries.remove(path) } else none.also { entry(path); entries.remove(path) })
        "Prompt", "Dismiss" -> "" to emptyList()
        else -> throw Refused("NoSuchObject")
    }

    private fun entry(path: String) = if (locked) throw Refused("IsLocked") else entries[path] ?: throw Refused("NoSuchObject")

    private fun createItem(properties: Map<*, *>, value: String): List<Any> {
        val its = ((properties["org.freedesktop.Secret.Item.Attributes"] as Variant<*>).value as Map<*, *>).entries.associate { "${it.key}" to "${it.value}" }
        if (locked || asksToKeep) return listOf(none, question { locked = false; add(its, value) })
        return listOf(add(its, if (drops) "" else value), none)
    }

    private fun question(yes: () -> Unit) = path("${Static.ObjectPaths.PROMPT}/${if (asksToKeep) "0c5e" else "p"}${questions.size + 1}").also { questions[it.path] = yes }

    private fun answerPrompt(path: String) {
        asked.incrementAndGet()
        val said = answer ?: return
        if (said) questions[path]!!()
        write(DBusSignal(null, path, Static.Interfaces.PROMPT, "Completed", "bv", !said, Variant("")))
    }

    private fun openSession(theirs: ByteArray): Pair<String, List<Any>> {
        val group = DHParameterSpec(BigInteger(1, Static.RFC_2409.SecondOakleyGroup.PRIME), BigInteger(1, Static.RFC_2409.SecondOakleyGroup.GENERATOR), 1024)
        val ours = KeyPairGenerator.getInstance("DH").apply { initialize(group) }.generateKeyPair()
        val public = KeyFactory.getInstance("DH").generatePublic(DHPublicKeySpec(BigInteger(1, theirs), group.p, group.g))
        val shared = KeyAgreement.getInstance("DH").apply { init(ours.private); doPhase(public, true) }.generateSecret()
        val key = HKDF.fromHmacSha256().run { expand(extract(null as ByteArray?, shared), null, 16) }
        val session = path("/org/freedesktop/secrets/session/s${opened.incrementAndGet()}")
        sessions[session.path] = SecretKeySpec(key, "AES")
        return "vo" to listOf(Variant((ours.public as DHPublicKey).y.toByteArray()), session)
    }

    private fun cipher(mode: Int, session: String, iv: ByteArray) =
        Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(mode, sessions[session] ?: throw Refused("NoSession"), IvParameterSpec(iv)) }

    private fun open(secret: Any?): String = (secret as Array<*>).let { (session, iv, value) ->
        String(cipher(Cipher.DECRYPT_MODE, (session as ObjectPath).path, bytes(iv)).doFinal(bytes(value)))
    }

    private fun sealed(session: String, value: String): Array<Any> {
        val iv = ByteArray(16) { it.toByte() }
        return arrayOf(path(session), iv, cipher(Cipher.ENCRYPT_MODE, session, iv).doFinal(value.toByteArray()), "text/plain; charset=utf-8")
    }

    private fun bytes(of: Any?): ByteArray = of as? ByteArray ?: (of as List<*>).map { it as Byte }.toByteArray()

    companion object {
        /** CI has one, and fails if it ever doesn't. */
        val canRun: Boolean get() = System.getenv("CI") != null || System.getenv("PATH").orEmpty().split(':').any { Files.isExecutable(Path.of(it, "dbus-daemon")) }
    }
}
