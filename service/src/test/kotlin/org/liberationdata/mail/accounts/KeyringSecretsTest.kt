package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException
import com.github.javakeyring.internal.KeyringBackend
import com.github.javakeyring.internal.freedesktop.SimpleCollection
import org.liberationdata.mail.imap.ImapRequest
import org.liberationdata.mail.imap.ImapSettingsException
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The real system keyring, only when asked (MAIL_KEYRING_TEST=1): a dummy entry under a test service name, written,
 * read and deleted. Off by default, as a developer's keyring isn't the tests' to touch; the release build asks on Windows. On a Mac, from a terminal on its
 * own screen: over ssh the login Keychain can't be reached, and the first write fails.
 */
class KeyringSecretsTest {
    @Test
    fun `the system keyring keeps, gives back and forgets an entry`() {
        if (System.getenv("MAIL_KEYRING_TEST") != "1") return
        val secrets = KeyringSecrets("Liberation Data Mail (test)")
        val name = "keyring-test@example.org"
        try {
            assertNull(secrets.get(name))
            secrets.put(name, "dummy-value")
            assertEquals("dummy-value", secrets.get(name))
            // Over one entry's 2560 bytes in Credential Manager, renewed, and short again.
            for (length in listOf(3000, 10_000, 3000, 20)) {
                val value = (1..length).joinToString("") { "${it % 10}" }
                secrets.put(name, value)
                assertEquals(value, secrets.get(name))
            }
        } finally {
            secrets.delete(name)
        }
        assertNull(secrets.get(name))
        // None there is no refusal: on a Mac that goes by the library's words ([LibraryEntries]).
        secrets.delete(name)
        // Looked for by release.yml on Windows: this test passes without trying anything where it isn't asked to.
        println("The system keyring was tried")
    }

    /** As above, and on Linux alone. With two entries for one name java-keyring gives neither, and replaces and deletes neither. */
    @Test
    fun `two entries for one sign-in are one again at the next write, and none after a sign-out`() {
        if (System.getenv("MAIL_KEYRING_TEST") != "1" || System.getProperty("os.name") != "Linux") return
        val service = "Liberation Data Mail (test)"
        val name = "keyring-test-two@example.org"
        val secrets = KeyringSecrets(service)
        val entries = SimpleCollection()
        val its = mapOf("service" to service, "account" to name)
        val another = "$name.au"
        fun two() = repeat(2) { entries.createItem("test", "dummy-$it", its) }
        try {
            secrets.put(another, "another's")
            two()
            assertNull(secrets.get(name))
            secrets.put(name, "dummy-value")
            assertEquals("dummy-value", secrets.get(name))
            assertEquals(1, entries.getItems(its).size)
            two()
            secrets.delete(name)
            assertNull(entries.getItems(its))
            assertEquals("another's", secrets.get(another))
        } finally {
            secrets.delete(another)
            entries.getItems(its)?.forEach(entries::deleteItem)
            entries.close()
        }
    }

    @Test
    fun `whoever is stopped meanwhile, the keyring's work isn't cut off, and they are still stopped after`() {
        val inside = LinkedBlockingQueue<String>()
        val cut = CopyOnWriteArrayList<String>()
        val kept = MemorySecrets()
        val slow = object : Secrets {
            // As java-keyring over D-Bus: several calls, each waited for; interrupted, it goes on without the answers.
            private fun <T> slowly(what: String, then: () -> T): T {
                inside.put(what)
                try { Thread.sleep(200) } catch (_: InterruptedException) { cut += what }
                return then()
            }
            override fun get(name: String) = slowly("get") { kept.get(name) }
            override fun put(name: String, value: String) = slowly("put") { kept.put(name, value) }
            override fun delete(name: String, ask: Boolean) = slowly("delete") { kept.delete(name) }
        }
        val signIns = SignIns(slow)
        val token = gmailToken(253)
        fun stoppedAt(what: String, work: () -> Unit) {
            inside.clear()
            val still = CompletableFuture<Boolean>()
            val thread = Thread { runCatching(work); still.complete(Thread.currentThread().isInterrupted) }.apply { isDaemon = true; start() }
            while (inside.poll(10, TimeUnit.SECONDS)!! != what) { /* Not there yet. */ }
            thread.interrupt()
            assertTrue(still.get(10, TimeUnit.SECONDS), what)
            assertEquals(emptyList<String>(), cut)
        }
        stoppedAt("put") { signIns.putToken("ada@example.org", token) }
        val holder = signIns.holder("ada@example.org")
        stoppedAt("get") { holder.read() }
        stoppedAt("put") { holder.write(token.deepCopy().put("token", "new")) }
        assertEquals("new", holder.read()!!["token"].asText())
        stoppedAt("delete") { signIns.delete("ada@example.org") }
        assertNull(signIns.get("ada@example.org"))
    }

    /** A Gmail sign-in as GoogleSignIn keeps it, with an access token [access] characters long. */
    private fun gmailToken(access: Int) = jacksonObjectMapper().createObjectNode()
        .put("token", "ya29." + "a".repeat(access - 5))
        .put("refresh_token", "1//0" + "r".repeat(99))
        .put("token_uri", "https://oauth2.googleapis.com/token")
        .put("client_id", "123456789012-" + "x".repeat(32) + ".apps.googleusercontent.com")
        .put("client_secret", "GOCSPX-" + "s".repeat(28))
        .put("expiry", "2026-12-19T10:00:00Z")
        .put("account", "someone.with.a.long.name@example.com")
        .apply { putArray("scopes").add("https://www.googleapis.com/auth/gmail.modify").add("https://www.googleapis.com/auth/userinfo.email").add("openid") }

    /** Credential Manager in memory: an entry over its limit is refused. [stop] is asked before each change, and may throw, as Mail stopping there or a refusal. */
    private class Limited(var stop: (String) -> Unit = {}) : Entries {
        val kept = sortedMapOf<String, String>()
        /** Asked at each reading: one that fails is given as no entry, as java-keyring doesn't say which it was. */
        var unread: (String) -> Boolean = { false }
        override fun get(name: String) = if (unread(name)) null else kept[name]
        override fun set(name: String, value: String) {
            stop("set $name")
            if (value.toByteArray(Charsets.UTF_16LE).size > KeyringSecrets.WINDOWS_MAX_BYTES) throw PasswordAccessException("1783")
            kept[name] = value
        }
        override fun delete(name: String): Boolean {
            // Refused is given as none there, as [LibraryEntries] has it from java-keyring.
            try { stop("delete $name") } catch (_: PasswordAccessException) { return false }
            return kept.remove(name) != null
        }
    }

    /** As on Windows, over [entries]. */
    private fun windows(entries: Limited) = KeyringSecrets("Liberation Data Mail (test)", KeyringSecrets.WINDOWS_MAX_BYTES, other = { entries }) { null }

    private val ada = "ada@example.org"

    @Test
    fun `on Windows a value over Credential Manager's 2560 bytes, UTF-16, is kept in several entries, and given back as one`() {
        val entries = Limited()
        val secrets = windows(entries)
        for (length in listOf(1, 1280, 1281, 2560, 2561, 8 * 1280)) {
            val value = (1..length).joinToString("") { "${it % 10}" }
            secrets.put(ada, value)
            assertEquals(value, secrets.get(ada), "$length")
            // One that fits is an entry by its name alone, as before; none is left of the value before.
            val parts = if (length <= 1280) 0 else (length + 1279) / 1280
            assertEquals(parts + 1, entries.kept.size, "$length: ${entries.kept.keys}")
            if (parts == 0) assertEquals(value, entries.kept[ada])
        }
        secrets.delete(ada)
        assertTrue(entries.kept.isEmpty())
        assertNull(secrets.get(ada))
    }

    @Test
    fun `a character of two halves isn't cut in two, and a password that reads as Mail's own note of the parts is given back as it is`() {
        val entries = Limited()
        val secrets = windows(entries)
        val faces = "x" + "\uD83D\uDE00".repeat(2000)
        secrets.put(ada, faces)
        assertEquals(faces, secrets.get(ada))
        assertTrue(entries.kept.values.none { it.first().isLowSurrogate() || it.last().isHighSurrogate() })
        val note = entries.kept.getValue(ada)
        secrets.put(ada, note)
        assertEquals(note, secrets.get(ada))
    }

    @Test
    fun `stopped or refused anywhere in a write, the sign-in is the one before or the new one, whole, and the next write and a sign-out leave nothing over`() {
        val short = "s".repeat(500)
        val long = "a".repeat(3000)
        val longer = "b".repeat(5000)
        for ((before, after) in listOf(short to long, long to longer, longer to long, long to short)) for (refused in listOf(false, true)) {
            var step = 0
            while (true) {
                val entries = Limited()
                val secrets = windows(entries)
                secrets.put(ada, before)
                var left = step
                // Stopped, nothing comes after; refused, only that one change isn't made.
                entries.stop = { if (left-- == 0 || (left < 0 && !refused)) if (refused) throw PasswordAccessException("refused") else throw IllegalStateException("stopped") }
                val put = runCatching { secrets.put(ada, after) }
                val reached = left < 0
                entries.stop = {}
                val now = secrets.get(ada)
                assertTrue(now == before || now == after, "${before.length} to ${after.length}, step $step: ${now?.length}")
                if (refused) {
                    assertEquals(if (put.isSuccess) after else before, now, "step $step")
                    put.exceptionOrNull()?.let { assertTrue(it is SecretNotKeptException, "$it") }
                }
                secrets.put(ada, longer)
                assertEquals(longer, secrets.get(ada))
                secrets.delete(ada)
                assertEquals(emptySet<String>(), entries.kept.keys)
                if (!reached) break
                step++
            }
            assertTrue(step > 1)
        }
    }

    @Test
    fun `a sign-out that leaves a part behind says so, and done again removes it, and a part gone by hand is no sign-in`() {
        val entries = Limited()
        val secrets = windows(entries)
        secrets.put(ada, "a".repeat(3000))
        for (left in listOf("$ada#a2", ada)) {
            entries.stop = { if (it == "delete $left") throw PasswordAccessException("refused") }
            assertFailsWith<SecretNotRemovedException>(left) { secrets.delete(ada) }
        }
        entries.stop = {}
        secrets.delete(ada)
        assertTrue(entries.kept.isEmpty())
        secrets.put(ada, "a".repeat(3000))
        entries.kept.remove("$ada#a2")
        assertNull(secrets.get(ada))
    }

    /** java-keyring over [backend], in place of this computer's. */
    private fun library(backend: KeyringBackend) =
        Keyring::class.java.getDeclaredConstructor(KeyringBackend::class.java).apply { isAccessible = true }.newInstance(backend)

    @Test
    fun `a delete the Keychain refuses is told from none there, by the library's words (#843)`() {
        // What java-keyring 1.0.4 says on a Mac, of an entry not there and of one it couldn't read or delete.
        val none = "No password to delete. No stored credentials match Mail account: $ada"
        for (why in listOf(none, "No password to delete. Failed to get credential. User canceled the operation.", "Failed to get credential. The user name or passphrase you entered is not correct.", null)) {
            val backend = object : KeyringBackend {
                override fun getPassword(service: String, account: String): String = throw PasswordAccessException("not asked for: it may ask the person")
                override fun setPassword(service: String, account: String, password: String) = error("not asked for")
                override fun deletePassword(service: String, account: String) = throw PasswordAccessException(why)
                override fun close() {}
            }
            fun secrets(mac: Boolean) = KeyringSecrets("Mail (test)", null, other = { LibraryEntries(library(backend), "Mail (test)", mac) }) { null }
            if (why == none) secrets(mac = true).delete(ada) else assertFailsWith<SecretNotRemovedException>("$why") { secrets(mac = true).delete(ada) }
            // KWallet and Credential Manager don't say which.
            secrets(mac = false).delete(ada)
        }
    }

    @Test
    fun `KWallet is read back after a write and a delete it says it made, and not after a delete it refuses, as it may ask the person each time`() {
        if (!KeyringSecrets.LINUX) return
        val entries = Limited()
        val secrets = KeyringSecrets("Liberation Data Mail (test)", null, other = { entries }) { null }
        var reads = 0
        entries.unread = { reads++; false }
        secrets.put(ada, "a password")
        assertEquals(1, reads)
        entries.stop = { throw PasswordAccessException("refused") }
        secrets.delete(ada)
        assertEquals(1, reads)
        entries.stop = {}
        secrets.delete(ada)
        assertEquals(2, reads)
        entries.unread = { true }
        assertFailsWith<SecretNotKeptException> { secrets.put(ada, "a password") }
    }

    @Test
    fun `stopped anywhere in a sign-out, it is the sign-in still whole or none, never a part of it, and its entry goes last, so it can be done again`() {
        val long = "a".repeat(3000)
        var step = 0
        while (true) {
            val entries = Limited()
            val secrets = windows(entries)
            secrets.put(ada, long)
            var left = step
            entries.stop = { if (left-- <= 0) throw IllegalStateException("stopped") }
            val stopped = runCatching { secrets.delete(ada) }.isFailure
            entries.stop = {}
            if (!stopped) break
            assertTrue(secrets.get(ada).let { it == null || it == long }, "step $step")
            assertTrue(ada in entries.kept, "step $step")
            // Signed in to again, or out of.
            secrets.put(ada, "b".repeat(5000))
            assertEquals("b".repeat(5000), secrets.get(ada))
            secrets.delete(ada)
            assertEquals(emptySet<String>(), entries.kept.keys, "step $step")
            step++
        }
        assertTrue(step > 2)
    }

    @Test
    fun `a write that can't read the entry there, and is then refused, leaves the sign-in before as it was`() {
        val entries = Limited()
        val secrets = windows(entries)
        val long = "a".repeat(3000)
        secrets.put(ada, long)
        entries.unread = { it == ada }
        entries.stop = { if (it.startsWith("set") && it.endsWith("2")) throw PasswordAccessException("refused") }
        assertFailsWith<SecretNotKeptException> { secrets.put(ada, "b".repeat(5000)) }
        entries.unread = { false }
        entries.stop = {}
        assertEquals(long, secrets.get(ada))
    }

    @Test
    fun `what half a sign-out left isn't mixed with a write that can't read the entry and then stops or is refused`() {
        for (refused in listOf(false, true)) for (step in 0..4) {
            val entries = Limited()
            val secrets = windows(entries)
            secrets.put(ada, "a".repeat(3000))
            entries.stop = { if (it.endsWith("a2")) throw PasswordAccessException("refused") }
            assertFailsWith<SecretNotRemovedException> { secrets.delete(ada) }
            entries.unread = { it == ada }
            var left = step
            entries.stop = { if (left-- == 0 || (left < 0 && !refused)) if (refused) throw PasswordAccessException("refused") else throw IllegalStateException("stopped") }
            // Four parts and the entry by its name: five changes, each of them stopped or refused in turn.
            assertTrue(runCatching { secrets.put(ada, "c".repeat(5000)) }.isFailure)
            entries.stop = {}
            entries.unread = { false }
            assertNull(secrets.get(ada), "refused $refused, step $step")
            secrets.delete(ada)
            assertEquals(emptySet<String>(), entries.kept.keys)
        }
    }

    @Test
    fun `a first write refused at its first entry removes nothing, as nothing may have been readable`() {
        val entries = Limited()
        val secrets = windows(entries)
        val long = "a".repeat(3000)
        secrets.put(ada, long)
        entries.unread = { true }
        entries.stop = { if (it.startsWith("set")) throw PasswordAccessException("refused") }
        assertFailsWith<SecretNotKeptException> { secrets.put(ada, "b".repeat(5000)) }
        entries.unread = { false }
        assertEquals(long, secrets.get(ada))
    }

    @Test
    fun `on Windows a value too long for the parts there can be is refused with the reason, before the keyring is touched`() {
        val windows = KeyringSecrets("Liberation Data Mail (test)", KeyringSecrets.WINDOWS_MAX_BYTES, other = { error("opened") }) { null }
        windows.check("p".repeat(8 * 1280))
        val e = assertFailsWith<SecretTooLargeException> { windows.put("imap:ada@example.org", "p".repeat(8 * 1280 + 1)) }
        assertEquals("Mail keeps at most 20480 bytes in Windows Credential Manager, and this one needs 20482.", e.message)
        KeyringSecrets("Liberation Data Mail (test)", maxBytes = null).check("p".repeat(100_000))
    }

    @Test
    fun `a long Microsoft sign-in is kept, renewed and removed on Windows`() {
        val entries = Limited()
        val signIns = SignIns(windows(entries))
        val token = jacksonObjectMapper().createObjectNode().put("refresh_token", "0.A" + "r".repeat(2500)).put("client_id", "an-id")
        signIns.putToken(ada, token)
        val holder = signIns.holder(ada)
        assertEquals(token, holder.read())
        // Microsoft gives a new one at every use.
        repeat(3) {
            val next = token.deepCopy().put("refresh_token", "$it.A" + "n".repeat(1200 * (it + 1)))
            holder.write(next)
            assertEquals(next, holder.read())
        }
        signIns.delete(ada)
        assertTrue(entries.kept.isEmpty())
    }

    @Test
    fun `a Gmail sign-in is kept whole where it fits, and without its access token where it doesn't, as a run refreshes one it lacks`() {
        val secrets = windows(Limited())
        val signIns = SignIns(secrets)
        fun kept() = jacksonObjectMapper().readTree(secrets.get(ada))
        // As most are: an access token of about 250 characters, the whole sign-in about 1560 bytes as UTF-16.
        val usual = gmailToken(253)
        assertTrue(usual.toString().toByteArray(Charsets.UTF_16LE).size in 1500..2000, "${usual.toString().length}")
        signIns.putToken("ada@example.org", usual)
        assertEquals(usual, kept())
        // Google allows access tokens up to 2048 characters: about 6000 bytes, three entries.
        signIns.putToken("ada@example.org", gmailToken(2048))
        assertEquals(gmailToken(2048), kept())

        val long = gmailToken(12_000)
        assertFalse(runCatching { secrets.check(long.toString()) }.isSuccess)
        signIns.putToken("ada@example.org", long)
        val kept = kept()
        assertFalse(kept.has("token") || kept.has("expiry"), kept.fieldNames().asSequence().toList().toString())
        assertEquals(long.path("refresh_token"), kept.path("refresh_token"))
        assertEquals(long.path("scopes"), kept.path("scopes"))

        // A run's refresh with a long one is kept the same way.
        signIns.holder("ada@example.org").write(long.deepCopy().put("refresh_token", "1//0new"))
        assertEquals("1//0new", kept().path("refresh_token").asText())
        assertFalse(kept().has("token"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun `a sign-in or password too large for the keyring fails with the reason, and nothing is kept`() {
        val dir = Files.createTempDirectory("keyring-limit-test")
        val store = MailStore(dir.resolve("mail.db"))
        try {
            val secrets = Limited()
            val accounts = Accounts(store, windows(secrets), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null, gmailFor = { error("no sync here") }, signIn = null, sync = false, log = {})
            accounts.migrate(dir.resolve("no-token.json"))
            val e = assertFailsWith<ImapSettingsException> { accounts.addImap(ImapRequest(email = "ada@example.org", service = org.liberationdata.mail.imap.Presets.OTHER, imapHost = "127.0.0.1", imapPort = 1, imapSecurity = org.liberationdata.mail.imap.Security.NONE), "p".repeat(8 * 1280 + 1)) }
            assertEquals("Mail can't keep this password: Mail keeps at most 20480 bytes in Windows Credential Manager, and this one needs 20482.", e.message)
            assertTrue(secrets.kept.isEmpty())

            val huge = gmailToken(253).put("refresh_token", "r".repeat(12_000))
            val f = assertFailsWith<SignInFailed> { accounts.add(SignedIn("ada@example.org", huge)) }
            assertTrue(f.message!!.startsWith("Mail can't keep this sign-in: Mail keeps at most"), f.message)
            assertTrue(secrets.kept.isEmpty() && accounts.all().isEmpty())
        } finally {
            store.close()
            dir.deleteRecursively()
        }
    }
}
