package org.liberationdata.mail.accounts

import org.liberationdata.mail.aside
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.gmail.Ids
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One state of the keyring for every account, and one question a press: [Keyring]'s table, and where the sign-ins are kept. */
class KeyringTest {
    private val dir = Files.createTempDirectory("keyring")
    private val fake = assumeTrue(FakeSecretService.canRun, "needs dbus-daemon").let { FakeSecretService(dir) }
    private val file = dir.resolve("sign-ins.json")
    private val ada = "ada@example.org"
    private val states = CopyOnWriteArrayList<KeyringState>()

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        fake.close()
        dir.deleteRecursively()
    }

    /** How long a question nobody answers waits. */
    @Volatile private var promptTime = Duration.ofMillis(300)

    private fun secrets() = KeyringSecrets("Mail (test)", null, other = { throw IllegalStateException("no KWallet") }) {
        runCatching { SecretService(fake.connect(), promptTime) }.getOrNull()
    }

    private fun keyring(elsewhere: (Secrets) -> Boolean = { true }, patience: Duration = Duration.ofMillis(100)) =
        Keyring({ openSecrets(file, {}, inFile = false, keyring = ::secrets, elsewhere = elsewhere) }, Duration.ofMillis(20), patience).apply { changed = { states += it } }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!done()) {
            check(System.nanoTime() < end) { what }
            Thread.sleep(5)
        }
    }

    private fun keep() = fake.add(mapOf("service" to "Mail (test)", "account" to ada), "hers")

    @Test
    fun `locked at the start, it is asked for once, and goes on by itself however it is unlocked`() {
        keep()
        fake.locked = true
        fake.answer = false
        val keyring = keyring()
        assertEquals(KeyringState.OPENING, assertFailsWith<KeyringNotOpenException> { keyring.get(ada) }.state)
        keyring.openSoon { true }
        until("never asked") { fake.asked.get() == 1 && keyring.state == KeyringState.LOCKED }
        val waits = CompletableFuture<String?>()
        thread(isDaemon = true) { keyring.await { false }; waits.complete(keyring.get(ada)) }
        // Put away: whatever wants a sign-in meanwhile asks for nothing.
        repeat(20) { assertFailsWith<KeyringNotOpenException> { keyring.get(ada) }; Thread.sleep(5) }
        assertFalse(waits.isDone)
        fake.locked = false
        assertEquals("hers", waits.get(5, TimeUnit.SECONDS))
        assertEquals(1, fake.asked.get())
        until("$states") { states == listOf(KeyringState.LOCKED, KeyringState.OPEN) }
    }

    @Test
    fun `nobody is asked at the start when nothing in it is wanted`() {
        fake.locked = true
        val keyring = keyring()
        keyring.openSoon { false }
        until("not looked at") { keyring.state == KeyringState.LOCKED }
        Thread.sleep(100)
        assertEquals(0, fake.asked.get())
    }

    @Test
    fun `several presses at once, also during the start's own question, are one question`() {
        fake.locked = true
        fake.answer = null
        // Long enough for every press to come while it is up.
        promptTime = Duration.ofSeconds(3)
        val keyring = keyring()
        keyring.openSoon { true }
        until("never asked") { fake.asked.get() == 1 }
        val presses = (1..5).map { aside { keyring.ask() } }
        // While the question is up: the presses wait for it.
        Thread.sleep(1000)
        assertEquals(1, fake.asked.get())
        assertTrue(presses.none { it.isDone })
        presses.forEach { assertEquals(KeyringState.LOCKED, it.get(10, TimeUnit.SECONDS)) }
        fake.answer = true
        val before = fake.asked.get()
        // A look a loaded machine doesn't answer in time asks nothing, and is looked at again.
        until("never unlocked") { keyring.ask() == KeyringState.OPEN }
        assertEquals(before + 1, fake.asked.get())
        assertEquals(KeyringState.OPEN, keyring.ask())
        assertEquals(before + 1, fake.asked.get())
    }

    @Test
    fun `locked again it stays open until a sign-in is wanted, and a look that can do without says nothing`() {
        keep()
        val keyring = keyring().apply { openSoon { true } }
        until("not open") { keyring.state == KeyringState.OPEN }
        fake.locked = true
        Thread.sleep(100)
        assertEquals(KeyringState.OPEN, keyring.state)
        assertFailsWith<KeyringNotOpenException> { keyring.peek(ada) }
        assertEquals(KeyringState.OPEN, keyring.state)
        assertFailsWith<KeyringNotOpenException> { keyring.get(ada) }
        assertEquals(KeyringState.LOCKED, keyring.state)
        fake.locked = false
        until("not open again") { keyring.state == KeyringState.OPEN }
        assertEquals(0, fake.asked.get())
    }

    @Test
    fun `gone as it starts, it is waited for, the file never used, and it goes on once it is back`() {
        keep()
        fake.leave()
        val keyring = keyring().apply { openSoon { true } }
        until("not missing") { keyring.state == KeyringState.MISSING }
        assertEquals(KeyringState.MISSING, assertFailsWith<KeyringNotOpenException> { keyring.get(ada) }.state)
        keyring.settle()
        assertFailsWith<SecretNotKeptException> { keyring.put("bo@example.org", "his") }
        assertFalse(Files.exists(file))
        fake.comeBack()
        until("not back") { keyring.state == KeyringState.OPEN }
        assertEquals("hers", keyring.get(ada))
        // It dies, and starts again locked.
        fake.leave()
        until("not gone") { runCatching { keyring.get(ada) }.isFailure && keyring.state == KeyringState.MISSING }
        fake.startAgain(locked = true)
        fake.comeBack()
        until("not locked") { keyring.state == KeyringState.LOCKED }
        assertEquals(0, fake.asked.get())
    }

    @Test
    fun `with the sign-ins in a keyring that doesn't answer, a sign-in is refused and the file never used`() {
        fake.leave()
        val keyring = keyring().apply { openSoon { true } }
        until("not missing") { keyring.state == KeyringState.MISSING }
        keyring.settle()
        assertFailsWith<SecretNotKeptException> { keyring.put(ada, "hers") }
        assertFalse(keyring.isFile)
        assertFalse(Files.exists(file))
    }

    @Test
    fun `with no keyring answering, a sign-in says how to bring it back, and once those it has are signed out of the file is used`() {
        keep()
        fake.leave()
        val list = AccountList(dir.resolve("accounts.json")).apply { save(listOf(AccountEntry(ada))) }
        val store = org.liberationdata.mail.store.MailStore(dir.resolve("mail.db"))
        val accounts = Accounts(
            store, keyring(list::elsewhere), list, org.liberationdata.mail.store.ContentFiles(dir), null,
            gmailFor = { org.liberationdata.mail.gmail.GmailClient(org.liberationdata.mail.gmail.OAuthToken(it)) }, signIn = null, sync = false, log = {},
        )
        try {
            accounts.startAll()
            until("not missing") { accounts.keyringState == KeyringState.MISSING }
            val json = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
            fun signIn(email: String) = accounts.add(SignedIn(email, json.createObjectNode().put("token", "at").put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("account", email)))
            for (email in listOf("bo@example.org", ada)) {
                assertEquals(
                    "Mail keeps your sign-ins in your keyring, which isn't answering. If you use KeePassXC, open it and unlock its database, then try again.",
                    assertFailsWith<SignInFailed> { signIn(email) }.message,
                )
            }
            assertFalse(Files.exists(file))
            assertEquals(listOf(ada), list.all().map { it.email })
            // A keyring truly gone: signed out of what it had, from Settings, the next sign-in is kept in the file.
            assertEquals("${KeyringSecrets.SERVICE}|$ada", accounts.signOut(Ids.account(ada))?.left)
            assertEquals(emptyList(), list.all())
            assertEquals("signed-in", signIn("bo@example.org").state)
            assertNotNull(FileSecrets(file).get("bo@example.org"))
        } finally {
            accounts.runs().forEach { it.stop() }
            store.close()
        }
    }

    @Test
    fun `a sign-in left in the locked keyring is written down by name only, owner-only, and removed for the account it was`() {
        fun keep(name: String) = fake.add(mapOf("service" to "Mail (test)", "account" to name), "the secret of $name")
        fun inKeyring() = fake.entries.values.mapNotNull { it.its["account"] }.sorted()
        val imap = AccountEntry(ada, provider = "imap", imap = org.liberationdata.mail.imap.ImapSettings(service = "other", imapHost = "127.0.0.1", imapPort = 9, username = ada))
        keep(ada)
        val list = AccountList(dir.resolve("accounts.json")).apply { save(listOf(AccountEntry(ada))) }
        val store = org.liberationdata.mail.store.MailStore(dir.resolve("mail.db"))
        val accounts = Accounts(
            store, keyring(list::elsewhere), list, org.liberationdata.mail.store.ContentFiles(dir), null,
            gmailFor = { org.liberationdata.mail.gmail.GmailClient(org.liberationdata.mail.gmail.OAuthToken(it)) }, signIn = null, sync = false, log = {},
        )
        val left = dir.resolve(Accounts.LEFT_IN_KEYRING)
        fun signOutLocked(entry: AccountEntry) {
            fake.locked = true
            fake.answer = false
            assertEquals("${KeyringSecrets.SERVICE}|${entry.secretName}", accounts.signOut(entry.id)?.left)
            assertEquals(listOf(entry.secretName), Files.readAllLines(left))
            assertEquals(setOf(java.nio.file.attribute.PosixFilePermission.OWNER_READ, java.nio.file.attribute.PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(left))
        }
        try {
            accounts.startAll()
            until("not open") { accounts.keyringState == KeyringState.OPEN }
            // Signed out of the Gmail account, then signed in to the same address over IMAP.
            signOutLocked(AccountEntry(ada))
            keep(imap.secretName)
            list.save(listOf(imap))
            fake.locked = false
            until("never removed") { !Files.exists(left) }
            assertEquals(listOf(imap.secretName), inKeyring())
            // And the other way round.
            signOutLocked(imap)
            keep(ada)
            list.save(listOf(AccountEntry(ada)))
            fake.locked = false
            until("never removed") { !Files.exists(left) }
            assertEquals(listOf(ada), inKeyring())
        } finally {
            accounts.runs().forEach { it.stop() }
            store.close()
        }
    }

    /** What the window was told of, by [withAccounts]' store. */
    private val told = CopyOnWriteArrayList<Set<String>>()

    /** Accounts listed as [people], each with a sign-in in the keyring; [log]: what they say. */
    private fun withAccounts(vararg people: String, log: MutableList<String> = CopyOnWriteArrayList(), given: () -> Unit = {}, test: (Accounts) -> Unit) {
        for (p in people) fake.add(mapOf("service" to "Mail (test)", "account" to p), """{"token":"at","refresh_token":"r","expiry":"2999-01-01T00:00:00Z","account":"$p"}""")
        val list = AccountList(dir.resolve("accounts.json")).apply { save(people.map { AccountEntry(it) }) }
        val store = org.liberationdata.mail.store.MailStore(dir.resolve("mail.db")).also { it.changes.listen { _, ids -> told += ids } }
        val accounts = Accounts(
            store, keyring(list::elsewhere), list, org.liberationdata.mail.store.ContentFiles(dir), null,
            gmailFor = { given(); org.liberationdata.mail.gmail.GmailClient(org.liberationdata.mail.gmail.OAuthToken(it)) }, signIn = null, sync = false, log = { log += it },
        )
        try {
            test(accounts)
        } finally {
            accounts.runs().forEach { it.stop() }
            store.close()
        }
    }

    @Test
    fun `unlocked, and not answering as the accounts start, they start by themselves once it does (#391)`() {
        // Its search isn't answered, or the entry is found and not given: it is starting again, or slow.
        for (call in listOf("SearchItems", "GetSecret")) {
            fake.entries.clear()
            fake.locked = true
            fake.answer = false
            fake.silent = setOf(call)
            val log = CopyOnWriteArrayList<String>()
            withAccounts(ada, "bo@example.org", log = log) { accounts ->
                accounts.startAll()
                until("$call: not locked") { accounts.keyringState == KeyringState.LOCKED }
                fake.locked = false
                until("$call: not tried: $log") { log.count { "Couldn't start" in it } == 2 }
                assertTrue(accounts.runs().isEmpty())
                fake.silent = emptySet()
                until("$call: still stopped: $log") { accounts.runs().size == 2 }
                assertEquals(2, log.count { "Couldn't start" in it }, "said once each: $log")
            }
            Files.delete(dir.resolve("mail.db"))
        }
    }

    @Test
    fun `one entry damaged for good, the others start by themselves, and the window is told (#391)`() {
        fake.silent = setOf("GetSecret")
        val log = CopyOnWriteArrayList<String>()
        withAccounts(ada, "bo@example.org", log = log) { accounts ->
            fake.entries.values.first { it.its["account"] == ada }.value = "not a sign-in"
            accounts.startAll()
            until("not tried: $log") { log.count { "Couldn't start" in it } == 2 }
            Thread.sleep(50)
            told.clear()
            fake.silent = emptySet()
            until("bo's not started: $log") { accounts.runs().map { it.email } == listOf("bo@example.org") }
            until("the window isn't told") { told.isNotEmpty() }
            assertEquals(2, log.count { "Couldn't start" in it }, "said once each: $log")
        }
    }

    @Test
    fun `signed in to, and its sign-in not given back at once, the account starts by itself once it is (#391)`() {
        val fails = java.util.concurrent.atomic.AtomicBoolean(false)
        withAccounts(ada, given = { if (fails.get()) throw IllegalStateException("not given") }) { accounts ->
            accounts.startAll()
            until("not open") { accounts.runs().size == 1 }
            fails.set(true)
            val bo = "bo@example.org"
            val token = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().createObjectNode().put("token", "at").put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("account", bo)
            assertFailsWith<IllegalStateException> { accounts.add(SignedIn(bo, token)) }
            assertEquals(1, accounts.runs().size)
            fails.set(false)
            until("still stopped") { accounts.runs().size == 2 }
        }
    }

    @Test
    fun `what couldn't be read of what was left to remove doesn't end the watch for the keyring (#391)`() {
        fake.locked = true
        fake.answer = false
        val fails = java.util.concurrent.atomic.AtomicBoolean(true)
        val keyring = keyring()
        keyring.openSoon(watched = { if (fails.get()) throw java.nio.file.NoSuchFileException("left-in-keyring") else true }) { true }
        until("not locked") { keyring.state == KeyringState.LOCKED }
        Thread.sleep(100)
        fails.set(false)
        fake.locked = false
        until("never looked at again") { keyring.state == KeyringState.OPEN }
    }

    @Test
    fun `with nothing to watch for, a locked keyring isn't looked at, and is again once there is`() {
        val looks = java.util.concurrent.atomic.AtomicInteger()
        val locked = java.util.concurrent.atomic.AtomicBoolean(true)
        val counted = object : Secrets {
            override fun get(name: String): String? = null
            override fun put(name: String, value: String) {}
            override fun delete(name: String, ask: Boolean) {}
            override fun state() = looks.incrementAndGet().let { if (locked.get()) KeyringState.LOCKED else KeyringState.OPEN }
        }
        val watched = java.util.concurrent.atomic.AtomicBoolean(false)
        val keyring = Keyring({ counted }, Duration.ofMillis(20), Duration.ofMillis(100))
        keyring.openSoon(wanted = { false }, watched = watched::get)
        until("not locked") { keyring.state == KeyringState.LOCKED }
        val before = looks.get()
        Thread.sleep(300)
        assertEquals(before, looks.get())
        watched.set(true)
        locked.set(false)
        until("not open") { keyring.state == KeyringState.OPEN }
    }

    @Test
    fun `the file is used where there is no keyring and Mail has no sign-ins, or has them in it`() {
        fake.leave()
        val list = AccountList(dir.resolve("accounts.json"))
        fun chosen() = openSecrets(file, {}, inFile = false, keyring = ::secrets, elsewhere = list::elsewhere)
        assertIs<FileSecrets>(chosen())
        list.save(listOf(AccountEntry(ada)))
        assertNull(chosen())
        FileSecrets(file).put(ada, "hers")
        assertIs<FileSecrets>(chosen())
        // And the keyring where there is one, whatever is in the file.
        fake.comeBack()
        until("not back") { chosen() is KeyringSecrets }
    }
}
