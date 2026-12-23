package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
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
 * read and deleted. Off by default, as CI has no keyring and a developer's keyring isn't the tests' to touch.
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
        } finally {
            secrets.delete(name)
        }
        assertNull(secrets.get(name))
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

    /** Secrets in memory with Credential Manager's limit, as KeyringSecrets has it on Windows. */
    private class Limited : Secrets {
        val kept = HashMap<String, String>()
        private val limit = KeyringSecrets(maxBytes = KeyringSecrets.WINDOWS_MAX_BYTES)
        override fun get(name: String) = kept[name]
        override fun put(name: String, value: String) {
            check(value)
            kept[name] = value
        }
        override fun delete(name: String, ask: Boolean) {
            kept.remove(name)
        }
        override fun check(value: String) = limit.check(value)
    }

    @Test
    fun `on Windows an entry over Credential Manager's 2560 bytes, UTF-16, is refused with the reason, before the keyring is touched`() {
        // The keyring is made at first use: a refusal never gets that far, so no keyring is read or written here.
        val windows = KeyringSecrets("Liberation Data Mail (test)", maxBytes = KeyringSecrets.WINDOWS_MAX_BYTES)
        windows.check("p".repeat(1280))
        val e = assertFailsWith<SecretTooLargeException> { windows.put("imap:ada@example.org", "p".repeat(1281)) }
        assertEquals("Windows Credential Manager keeps at most 2560 bytes in an entry, and this one needs 2562.", e.message)
        KeyringSecrets("Liberation Data Mail (test)", maxBytes = null).check("p".repeat(100_000))
    }

    @Test
    fun `a Gmail sign-in is kept whole where it fits, and without its access token where it doesn't, as a run refreshes one it lacks`() {
        val secrets = Limited()
        val signIns = SignIns(secrets)
        // As most are: an access token of about 250 characters, the whole sign-in about 1560 bytes as UTF-16.
        val usual = gmailToken(253)
        assertTrue(usual.toString().toByteArray(Charsets.UTF_16LE).size in 1500..2000, "${usual.toString().length}")
        signIns.putToken("ada@example.org", usual)
        assertEquals(usual, jacksonObjectMapper().readTree(secrets.kept["ada@example.org"]))

        // Google allows access tokens up to 2048 characters: kept whole, that's about 6000 bytes.
        val long = gmailToken(2048)
        assertFalse(runCatching { secrets.check(long.toString()) }.isSuccess)
        signIns.putToken("ada@example.org", long)
        val kept = jacksonObjectMapper().readTree(secrets.kept["ada@example.org"])
        assertFalse(kept.has("token") || kept.has("expiry"), kept.fieldNames().asSequence().toList().toString())
        assertEquals(long.path("refresh_token"), kept.path("refresh_token"))
        assertEquals(long.path("scopes"), kept.path("scopes"))

        // A run's refresh with a long one is kept the same way.
        signIns.holder("ada@example.org").write(long.deepCopy().put("refresh_token", "1//0new"))
        assertEquals("1//0new", jacksonObjectMapper().readTree(secrets.kept["ada@example.org"]).path("refresh_token").asText())
        assertFalse(jacksonObjectMapper().readTree(secrets.kept["ada@example.org"]).has("token"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun `a sign-in or password too large for the keyring fails with the reason, and nothing is kept`() {
        val dir = Files.createTempDirectory("keyring-limit-test")
        val store = MailStore(dir.resolve("mail.db"))
        try {
            val secrets = Limited()
            val accounts = Accounts(store, secrets, AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null, gmailFor = { error("no sync here") }, signIn = null, sync = false, log = {})
            accounts.migrate(dir.resolve("no-token.json"))
            val e = assertFailsWith<ImapSettingsException> { accounts.addImap(ImapRequest(email = "ada@example.org", service = org.liberationdata.mail.imap.Presets.OTHER, imapHost = "127.0.0.1", imapPort = 1, imapSecurity = org.liberationdata.mail.imap.Security.NONE), "p".repeat(1281)) }
            assertEquals("Mail can't keep this password: Windows Credential Manager keeps at most 2560 bytes in an entry, and this one needs 2562.", e.message)
            assertTrue(secrets.kept.isEmpty())

            val huge = gmailToken(253).put("refresh_token", "r".repeat(2000))
            val f = assertFailsWith<SignInFailed> { accounts.add(SignedIn("ada@example.org", huge)) }
            assertTrue(f.message!!.startsWith("Mail can't keep this sign-in: Windows Credential Manager"), f.message)
            assertTrue(secrets.kept.isEmpty() && accounts.all().isEmpty())
        } finally {
            store.close()
            dir.deleteRecursively()
        }
    }
}
