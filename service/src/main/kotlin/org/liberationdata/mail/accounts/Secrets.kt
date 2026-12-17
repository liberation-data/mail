package org.liberationdata.mail.accounts

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException
import org.liberationdata.mail.gmail.TokenStore
import java.util.concurrent.ConcurrentHashMap

/** Secrets kept by name: each account's sign-in. Values are never logged. */
interface Secrets {
    fun get(name: String): String?
    fun put(name: String, value: String)
    fun delete(name: String)
}

/**
 * The system keyring: Secret Service on Linux (GNOME Keyring, KWallet, KeePassXC), the Keychain on a Mac, Credential
 * Manager on Windows. Each secret is an entry of [service], named for its account.
 */
class KeyringSecrets(private val service: String = SERVICE) : Secrets {
    private val keyring: Keyring by lazy { Keyring.create() }

    override fun get(name: String): String? = try {
        keyring.getPassword(service, name)
    } catch (_: PasswordAccessException) {
        null
    }

    override fun put(name: String, value: String) = keyring.setPassword(service, name, value)

    override fun delete(name: String) {
        try {
            keyring.deletePassword(service, name)
        } catch (_: PasswordAccessException) {
            // Already gone.
        }
    }

    companion object {
        /** The keyring entries' service: how they are listed in a keyring app (Passwords and Keys, Keychain Access). */
        const val SERVICE = "Liberation Data Mail"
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
    private fun save(map: Map<String, String>) {
        val owner = java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        val tmp = java.nio.file.Files.createTempFile(file.toAbsolutePath().parent, ".secrets-", ".tmp", owner)
        try {
            java.nio.file.Files.write(tmp, json.writeValueAsBytes(map))
            java.nio.file.Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            java.nio.file.Files.deleteIfExists(tmp)
        }
    }

    override fun get(name: String): String? = all()[name]
    @Synchronized override fun put(name: String, value: String) = save(all().also { it[name] = value })
    @Synchronized override fun delete(name: String) = save(all().also { it.remove(name) })
}

/** The system keyring where there is one; else [fallback], an owner-only file, said in the log. */
fun openSecrets(fallback: java.nio.file.Path, log: (String) -> Unit): Secrets = if (System.getenv("MAIL_SECRETS") == "file") {
    // Tests and machines that shouldn't touch the system keyring.
    FileSecrets(fallback)
} else try {
    KeyringSecrets().also { it.get("probe") }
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
 * Every account's sign-in (its OAuth token, google-auth's JSON, in [secrets] under its address), with one owner.
 *
 * Three things change a sign-in: a new sign-in, a sign-out, and a run's token refresh. Each account's sign-in has a
 * version, and a sign-in or sign-out starts a new one. A run's [holder] is tied to the version current when the run
 * began, so its refreshes are written only while no sign-in or sign-out has come since. One lock covers every
 * change, so there is no gap between checking and writing: a refresh in flight can't bring back a signed-out
 * sign-in, or overwrite a fresh one.
 */
class SignIns(private val secrets: Secrets) {
    private val json = jacksonObjectMapper()
    private val versions = HashMap<String, Long>()

    @Synchronized fun get(email: String): String? = secrets.get(email)

    /** A new sign-in: replaces any, and ends every earlier holder's right to write. */
    @Synchronized fun put(email: String, token: String) {
        versions.merge(email, 1L, Long::plus)
        secrets.put(email, token)
    }

    /** Puts [token] only if [email] has no sign-in (moving an old token file in); true if it did. */
    @Synchronized fun putIfAbsent(email: String, token: String): Boolean {
        if (secrets.get(email) != null) return false
        put(email, token)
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
        override fun write(node: ObjectNode) = synchronized(this@SignIns) {
            if ((versions[email] ?: 0L) == version && secrets.get(email) != null) secrets.put(email, json.writeValueAsString(node))
        }
        override fun describe() = "the keyring's sign-in for $email"
    }
}
