package org.liberationdata.mail.accounts

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException
import org.liberationdata.mail.gmail.TokenStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** Secrets kept by name: each account's sign-in. Values are never logged. */
interface Secrets {
    fun get(name: String): String?
    /** [get], without asking the person to unlock the keyring where that can be helped: it throws then. */
    fun getUnasked(name: String): String? = get(name)
    /** Throws if it isn't kept: [SecretNotKeptException] where a keyring didn't take it. */
    fun put(name: String, value: String)
    fun delete(name: String)

    /** Throws [SecretTooLargeException] if [value] is more than this can keep; [put] does too, before keeping anything. */
    fun check(value: String) {}
}

/** A secret more than its keyring can hold: the message says how much it can, never the value. */
class SecretTooLargeException(message: String) : IllegalArgumentException(message)

/** A secret its keyring didn't take (it is locked, most likely); what was kept before is as it was. The message says what to do. */
class SecretNotKeptException(cause: Throwable) : IllegalStateException("the system keyring didn't take it. If it is locked, unlock it and try again.", cause)

/**
 * The system keyring: Secret Service on Linux (GNOME Keyring, KWallet, KeePassXC), the Keychain on a Mac, Credential
 * Manager on Windows. Each secret is an entry of [service], named for its account.
 *
 * Credential Manager keeps at most [WINDOWS_MAX_BYTES] (CRED_MAX_CREDENTIAL_BLOB_SIZE) in an entry, and java-keyring
 * writes the value as UTF-16, two bytes a character: 1280 characters. [maxBytes] is that on Windows, else no limit;
 * a value over it is refused with the reason, rather than Credential Manager's bare error code.
 *
 * Secret Service is asked by [SecretService], for the same entries java-keyring makes there. With two for one name
 * java-keyring gives neither, replaces nor deletes either; here a write leaves one, the one just written, and a delete none.
 *
 * On Linux a write is read back, as neither Secret Service through its library nor KWallet says that it was refused. The
 * Keychain and Credential Manager do, and aren't read again: the Keychain may ask the person for each reading by an app
 * it doesn't know (an unsigned build, or a newer one).
 */
class KeyringSecrets internal constructor(
    private val service: String,
    private val maxBytes: Int?,
    secretService: () -> SecretService?,
) : Secrets {
    constructor(
        service: String = SERVICE,
        maxBytes: Int? = if (System.getProperty("os.name").startsWith("Windows")) WINDOWS_MAX_BYTES else null,
    ) : this(service, maxBytes, ::secretServiceHere)

    private val keyring: Keyring by lazy { Keyring.create() }
    /** Null where there is none: [keyring] then. */
    private val entries: SecretService? by lazy(secretService)

    /** Throws if there is no keyring. [SecretService] was asked all it needs to be as it was opened: a look more would be one more question. */
    internal fun open() {
        if (entries == null) get("probe")
    }

    private fun attributes(name: String) = mapOf("service" to service, "account" to name)

    override fun get(name: String): String? {
        entries?.let { return it.get(attributes(name)) }
        return try {
            keyring.getPassword(service, name)
        } catch (_: PasswordAccessException) {
            null
        }
    }

    override fun getUnasked(name: String): String? {
        entries?.let { return it.get(attributes(name), ask = false) }
        return get(name)
    }

    override fun put(name: String, value: String) {
        check(value)
        try {
            entries?.let { return it.put("$service|$name", attributes(name), value) }
            keyring.setPassword(service, name, value)
            if (LINUX && keyring.getPassword(service, name) != value) throw PasswordAccessException("The keyring didn't keep the entry")
        } catch (e: PasswordAccessException) {
            throw SecretNotKeptException(e)
        }
    }

    override fun check(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_16LE).size
        if (maxBytes != null && bytes > maxBytes) {
            throw SecretTooLargeException("Windows Credential Manager keeps at most $maxBytes bytes in an entry, and this one needs $bytes.")
        }
    }

    override fun delete(name: String) {
        entries?.let { return it.delete(attributes(name)) }
        try {
            keyring.deletePassword(service, name)
        } catch (_: PasswordAccessException) {
            // Already gone.
        }
    }

    companion object {
        /** The keyring entries' service: how they are listed in a keyring app (Passwords and Keys, Keychain Access). */
        const val SERVICE = "Liberation Data Mail"

        /** Windows' CRED_MAX_CREDENTIAL_BLOB_SIZE: 5 × 512 bytes. */
        const val WINDOWS_MAX_BYTES = 2560

        private val LINUX = System.getProperty("os.name") == "Linux"

        private fun secretServiceHere(): SecretService? = if (LINUX) runCatching { SecretService() }.getOrNull() else null
    }
}

/**
 * Secrets in an owner-only (0600) JSON file: where the machine has no keyring service (a server without a desktop).
 * Weaker than a keyring, which encrypts at rest; [openSecrets] says when it falls back to this.
 */
class FileSecrets(private val file: java.nio.file.Path) : Secrets {
    private val json = jacksonObjectMapper()

    @Synchronized
    private fun all(): MutableMap<String, String> =
        if (java.nio.file.Files.isRegularFile(file)) json.readValue(file.toFile(), json.typeFactory.constructMapType(LinkedHashMap::class.java, String::class.java, String::class.java))
        else LinkedHashMap()

    @Synchronized
    private fun save(map: Map<String, String>) = writeOwnerOnly(file, json.writeValueAsBytes(map))

    override fun get(name: String): String? = all()[name]
    @Synchronized override fun put(name: String, value: String) = save(all().also { it[name] = value })
    @Synchronized override fun delete(name: String) = save(all().also { it.remove(name) })
}

/** The system keyring where there is one; else [fallback], an owner-only file, said in the log. */
fun openSecrets(fallback: java.nio.file.Path, log: (String) -> Unit): Secrets = if (System.getenv("MAIL_SECRETS") == "file") {
    // Tests and machines that shouldn't touch the system keyring.
    FileSecrets(fallback)
} else try {
    KeyringSecrets().also { it.open() }
} catch (e: Exception) {
    log("No system keyring (${e.javaClass.simpleName}): keeping sign-ins in $fallback, readable only by you")
    FileSecrets(fallback)
}

/** Secrets in memory: tests, and a service run with no keyring (they last the run). */
class MemorySecrets : Secrets {
    private val kept = ConcurrentHashMap<String, String>()
    override fun get(name: String): String? = kept[name]
    override fun put(name: String, value: String) {
        kept[name] = value
    }
    override fun delete(name: String) {
        kept.remove(name)
    }
}

/**
 * [of], each call on a thread of its own and waited for to its end, so that no interrupt reaches it: a run stopped, a
 * pool shut down or contacts turned off interrupts whoever is renewing a token. java-keyring interrupted as it writes
 * goes on as if it had its answer, and wipes the value before it is sent: the sign-in kept is then blank, or nonsense.
 * The caller is interrupted again once the call has ended.
 */
private class Uninterrupted(private val of: Secrets) : Secrets {
    private fun <T> whole(call: () -> T): T {
        val done = FutureTask(call)
        // Named as its caller, whose work it is.
        Thread.ofPlatform().daemon().name(Thread.currentThread().name).start(done)
        var interrupted = false
        try {
            while (true) try {
                return done.get()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    override fun get(name: String): String? = whole { of.get(name) }
    override fun getUnasked(name: String): String? = whole { of.getUnasked(name) }
    override fun put(name: String, value: String) = whole { of.put(name, value) }
    override fun delete(name: String) = whole { of.delete(name) }
    override fun check(value: String) = of.check(value)
}

/**
 * Every account's sign-in (its OAuth token, google-auth's JSON, in [secrets] under its address), with one owner.
 *
 * Three things change a sign-in: a new sign-in, a sign-out, and a run's token refresh. Each account's sign-in has a
 * version, and a sign-in or sign-out starts a new one. A run's [holder] is tied to the version current when the run
 * began, so its refreshes are written only while no sign-in or sign-out has come since. One lock covers every
 * change, so there is no gap between checking and writing: a refresh in flight can't bring back a signed-out
 * sign-in, or overwrite a fresh one.
 */
class SignIns(secrets: Secrets, private val log: (String) -> Unit = {}) {
    private val secrets: Secrets = Uninterrupted(secrets)
    private val json = jacksonObjectMapper()
    private val versions = HashMap<String, Long>()

    @Synchronized fun get(email: String): String? = secrets.get(email)

    /** [get], the person not asked to unlock the keyring ([Secrets.getUnasked]). */
    @Synchronized fun getUnasked(email: String): String? = secrets.getUnasked(email)

    /**
     * What of a Gmail [token] is kept: all of it, or, where the keyring can't hold that (Credential Manager's 2560
     * bytes), all but the access token and its expiry, the one part that can be as long as 2048 characters by Google's
     * word (most are about 250). A run then gets a new one first ([org.liberationdata.mail.gmail.OAuthToken] refreshes a
     * token it lacks), and keeps it in memory. Too large even so, [put] says why.
     */
    fun kept(token: ObjectNode): String {
        val all = token.toString()
        if (runCatching { secrets.check(all) }.isSuccess) return all
        return token.deepCopy().apply { remove("token"); remove("expiry") }.toString()
    }

    /** Throws [SecretTooLargeException] if [token] can't be kept even without its access token. */
    fun check(token: ObjectNode) = secrets.check(kept(token))

    /** Whether a password (an IMAP account's) can be kept; throws [SecretTooLargeException] if not. */
    fun checkPassword(password: String) = secrets.check(password)

    /** A new Gmail sign-in: [put], as much of [token] as the keyring can hold ([kept]). */
    fun putToken(email: String, token: ObjectNode) = put(email, kept(token))

    /** A new sign-in: replaces any, and ends every earlier holder's right to write. */
    @Synchronized fun put(email: String, token: String) {
        // Kept first: one the keyring doesn't keep leaves the sign-in before, and its holders, as they were.
        secrets.put(email, token)
        versions.merge(email, 1L, Long::plus)
    }

    /** Puts [token] only if [email] has no sign-in (moving an old token file in); true if it did. */
    @Synchronized fun putIfAbsent(email: String, token: ObjectNode): Boolean {
        if (secrets.get(email) != null) return false
        putToken(email, token)
        return true
    }

    /** A sign-out: the sign-in gone, and every holder's later writes refused. */
    @Synchronized fun delete(email: String) {
        versions.merge(email, 1L, Long::plus)
        secrets.delete(email)
    }

    /** The token store for a run started now: reads the sign-in, and writes refreshes while it is still current. */
    @Synchronized fun holder(email: String): TokenStore = Holder(email, versions[email] ?: 0L)

    private inner class Holder(private val email: String, private val version: Long) : TokenStore {
        /** The sign-in, while it is still this holder's version: a newer one is never read by an older run. */
        override fun read(): ObjectNode? = synchronized(this@SignIns) {
            if ((versions[email] ?: 0L) == version) secrets.get(email)?.let { json.readTree(it) as? ObjectNode } else null
        }

        /** One that isn't kept is only logged: the run has it, and after a restart the one kept before gets another. */
        override fun write(node: ObjectNode) = synchronized(this@SignIns) {
            try {
                if ((versions[email] ?: 0L) == version && secrets.get(email) != null) secrets.put(email, kept(node))
            } catch (e: Exception) {
                log("The renewed sign-in for $email wasn't kept in the keyring (${e.javaClass.simpleName}); its mail goes on")
            }
        }
        override fun describe() = "the keyring's sign-in for $email"
    }
}
