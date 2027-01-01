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
    /** Every keyring a test makes: stopped after it, before its Secret Service goes, so none goes on looking (#731). */
    private val made = CopyOnWriteArrayList<Keyring>()

    private fun Keyring.made() = also { made += it }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        made.forEach { it.close() }
        fake.close()
        dir.deleteRecursively()
    }

    /** How long a question nobody answers waits. */
    @Volatile private var promptTime = Duration.ofMillis(300)

    private fun secrets() = KeyringSecrets("Mail (test)", null, other = { throw IllegalStateException("no KWallet") }) {
        runCatching { SecretService(fake.connect(), promptTime) }.getOrNull()
    }

    private fun keyring(elsewhere: (Secrets) -> Boolean = { true }, patience: Duration = Duration.ofMillis(100)) =
        Keyring({ openSecrets(file, {}, inFile = false, keyring = ::secrets, elsewhere = elsewhere) }, Duration.ofMillis(20), patience).made().apply { changed = { states += it } }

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
            // What is left is in the keyring that isn't here: not offered to be removed, and not forgotten either (#843).
            assertEquals(emptyList(), accounts.leftSignIns())
            assertEquals(emptyList(), accounts.removeLeftNow())
            assertEquals(listOf(ada), Files.readAllLines(dir.resolve(Accounts.LEFT_IN_KEYRING)))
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
            // Added from GNOME since: that has no entry of its own here, so the one left goes.
            keep(imap.secretName)
            list.save(listOf(imap))
            signOutLocked(imap)
            list.save(listOf(imap.copy(gnome = "i1")))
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

    /** Accounts listed as [people], each with a sign-in in the keyring; [log]: what they say; [stored]: the ids of those in the store. */
    private fun withAccounts(vararg people: String, log: MutableList<String> = CopyOnWriteArrayList(), stored: List<String> = emptyList(), given: () -> Unit = {}, test: (Accounts) -> Unit) {
        for (p in people) fake.add(mapOf("service" to "Mail (test)", "account" to p), """{"token":"at","refresh_token":"r","expiry":"2999-01-01T00:00:00Z","account":"$p"}""")
        val list = AccountList(dir.resolve("accounts.json")).apply { save(people.map { AccountEntry(it) }) }
        val store = org.liberationdata.mail.store.MailStore(dir.resolve("mail.db")).also { it.changes.listen { _, ids -> told += ids } }
        for (id in stored) store.saveAccount(org.liberationdata.mail.store.AccountNode(id, Ids.providerOf(id), Ids.emailOf(id)))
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
    fun `signed in to again, and not given back at once, its work goes on, and is started again with the new sign-in once that is (#391)`() {
        val fails = java.util.concurrent.atomic.AtomicBoolean(false)
        withAccounts(ada, given = { if (fails.get()) throw IllegalStateException("not given") }) { accounts ->
            accounts.startAll()
            until("not started") { accounts.runs().size == 1 }
            val before = accounts.runs().single()
            fails.set(true)
            val token = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().createObjectNode().put("token", "new").put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("account", ada)
            assertFailsWith<IllegalStateException> { accounts.add(SignedIn(ada, token)) }
            assertTrue(accounts.runs().single() === before && !before.stopped)
            told.clear()
            fails.set(false)
            until("still at work with the sign-in before") { accounts.runs().singleOrNull().let { it != null && it !== before } }
            assertTrue(before.stopped)
            assertEquals("new", accounts.runs().single().google!!.accessToken())
            until("the window isn't told") { told.isNotEmpty() }
            // Once: it has the new one now.
            val now = accounts.runs().single()
            accounts.startAll(idle = true)
            assertTrue(accounts.runs().single() === now && !now.stopped)
        }
    }

    @Test
    fun `what signing out left in the keyring can't be read, and the accounts start all the same (#391)`() {
        Files.createDirectory(dir.resolve(Accounts.LEFT_IN_KEYRING))
        val log = CopyOnWriteArrayList<String>()
        withAccounts(ada, log = log) { accounts ->
            accounts.startAll()
            until("not started: $log") { accounts.runs().size == 1 }
            assertTrue(log.any { "Removing what signing out left in the keyring stopped" in it }, "$log")
            assertEquals(emptyList(), accounts.leftSignIns(), "the list of accounts is given all the same")
        }
    }

    @Test
    fun `what signing out left is asked to be unlocked for as the person removes it, and isn't said to be gone while it is locked (#843)`() {
        withAccounts(ada) { accounts ->
            accounts.startAll()
            until("not started") { accounts.runs().size == 1 }
            fake.silent = setOf("Delete")
            val left = listOf("${KeyringSecrets.SERVICE}|$ada")
            assertEquals(left.single(), accounts.signOut(Ids.account(ada))?.left)
            assertEquals(left, accounts.leftSignIns())
            fake.silent = emptySet()
            fake.locked = true
            fake.answer = false
            val before = fake.asked.get()
            assertEquals(left, accounts.removeLeftNow())
            assertEquals(before + 1, fake.asked.get())
            assertEquals(emptyList(), accounts.leftSignIns(), "not offered while it is locked: tried again as it opens")
            fake.answer = true
            told.clear()
            assertEquals(emptyList(), accounts.removeLeftNow())
            assertTrue(told.isNotEmpty(), "another window still shows it: told with no account left too")
            assertEquals(before + 2, fake.asked.get())
            assertTrue(fake.entries.isEmpty())
        }
    }

    @Test
    fun `what signing out left goes as the open keyring is tried again for another account, and the window is told (#843)`() {
        // Given by neither: both are tried again and again.
        fake.silent = setOf("GetSecret", "Delete")
        withAccounts(ada, "bo@example.org") { accounts ->
            accounts.startAll()
            until("not open") { accounts.keyringState == KeyringState.OPEN }
            accounts.signOut(Ids.account(ada))
            assertEquals(listOf("${KeyringSecrets.SERVICE}|$ada"), accounts.leftSignIns())
            told.clear()
            fake.silent = setOf("GetSecret")
            until("not removed") { accounts.leftSignIns().isEmpty() }
            until("the window isn't told") { told.isNotEmpty() }
            assertEquals(emptyList(), accounts.runs().map { it.email })
        }
    }

    @Test
    fun `a sign-in from before, the open keyring not saying whether it has one, is moved and its account started once it does (#391)`() {
        fake.locked = true
        fake.answer = false
        val log = CopyOnWriteArrayList<String>()
        withAccounts(log = log) { accounts ->
            Files.delete(dir.resolve("accounts.json"))
            val old = dir.resolve("token.json")
            Files.writeString(old, """{"token":"at","refresh_token":"r","expiry":"2999-01-01T00:00:00Z","account":"$ada"}""")
            accounts.migrate(old)
            accounts.startAll()
            until("not locked") { accounts.keyringState == KeyringState.LOCKED }
            fake.silent = setOf("SearchItems")
            fake.locked = false
            until("not tried: $log") { log.any { "Couldn't start" in it } }
            assertTrue(fake.entries.isEmpty())
            fake.silent = emptySet()
            until("not started: $log") { accounts.runs().map { it.email } == listOf(ada) }
            assertEquals(listOf(ada), fake.entries.values.map { it.its["account"] })
            assertTrue(Files.exists(dir.resolve("accounts.json")))
        }
    }

    @Test
    fun `signed out of while a sign-in from before waits to be moved, that isn't put in the keyring again (#391)`() {
        val gives = java.util.concurrent.atomic.AtomicBoolean(false)
        val kept = MemorySecrets()
        val secrets = object : Secrets by kept {
            override fun get(name: String): String? = if (gives.get()) kept.get(name) else throw com.github.javakeyring.PasswordAccessException("not given")
        }
        val bo = "bo@example.org"
        fun signIn(email: String) = """{"token":"at","refresh_token":"r","expiry":"2999-01-01T00:00:00Z","account":"$email"}"""
        kept.put(bo, signIn(bo))
        val store = org.liberationdata.mail.store.MailStore(dir.resolve("mail.db"))
        store.saveAccount(org.liberationdata.mail.store.AccountNode(id = Ids.account(bo), provider = "gmail", email = bo))
        val list = AccountList(dir.resolve("accounts.json"))
        val accounts = Accounts(
            store, Keyring({ secrets }, Duration.ofMillis(20)).made().apply { open() }, list, org.liberationdata.mail.store.ContentFiles(dir), null,
            gmailFor = { org.liberationdata.mail.gmail.GmailClient(org.liberationdata.mail.gmail.OAuthToken(it)) }, signIn = null, sync = false, log = {},
        )
        try {
            accounts.migrate(Files.writeString(dir.resolve("token.json"), signIn(ada)))
            assertEquals(setOf(ada, bo), list.all().map { it.email }.toSet())
            accounts.startAll()
            assertNotNull(accounts.signOut(Ids.account(ada)))
            gives.set(true)
            // Started after the move, in the same turn.
            until("bo's not started") { accounts.runs().map { it.email } == listOf(bo) }
            assertNull(kept.get(ada))
            assertEquals(listOf(bo), list.all().map { it.email })
        } finally {
            accounts.runs().forEach { it.stop() }
            store.close()
        }
    }

    @Test
    fun `a Microsoft account signed out of with its sign-in left here is listed again signed out once the keyring opens, and never syncs (#839)`() {
        val cy = Ids.account("cy@example.com", "microsoft")
        fake.add(mapOf("service" to "Mail (test)", "account" to cy), """{"token":"at","refresh_token":"r","expiry":"2999-01-01T00:00:00Z","account":"cy@example.com"}""")
        // With another account listed, and with none.
        for (people in listOf(arrayOf(ada), emptyArray())) {
            fake.locked = true
            fake.answer = false
            withAccounts(*people, stored = listOf(cy)) { accounts ->
                accounts.migrate(dir.resolve("token.json"))
                accounts.startAll()
                until("not locked") { accounts.keyringState == KeyringState.LOCKED }
                assertEquals(people.toList(), accounts.all().map { it.email }, "listed, its sign-in would start it")
                told.clear()
                fake.locked = false
                until("not listed") { cy in accounts.ids() }
                until("the window isn't told") { told.any { cy in it } }
                until("the keyring isn't open") { accounts.keyringState == KeyringState.OPEN }
                assertEquals("signed-out", accounts.all().single { it.id == cy }.state)
                accounts.startAll(idle = true)
                assertEquals(people.toList(), accounts.runs().map { it.email })
                assertTrue(fake.entries.values.none { it.its["account"] == cy })
            }
            Files.delete(dir.resolve("mail.db"))
            fake.entries.clear()
            fake.add(mapOf("service" to "Mail (test)", "account" to cy), """{"token":"at","refresh_token":"r","expiry":"2999-01-01T00:00:00Z","account":"cy@example.com"}""")
        }
    }

    /** With none listed, a file is taken at once where no keyring answers: one that comes up after Mail, as at login, still has its sign-in (#839). */
    @Test
    fun `with sign-ins kept in a file, an account only in the store is listed again only if its sign-in was there, and another's is`() {
        val cy = Ids.account("cy@example.com", "microsoft")
        val token = """{"token":"at","refresh_token":"r","expiry":"2999-01-01T00:00:00Z","account":"cy@example.com"}"""
        fake.leave()
        fun start(vararg people: String, test: (Accounts) -> Unit) {
            withAccounts(*people, stored = listOf(cy)) { accounts ->
                accounts.migrate(dir.resolve("token.json"))
                accounts.startAll()
                until("no file taken") { accounts.keyringState == KeyringState.OPEN }
                test(accounts)
            }
            Files.delete(dir.resolve("mail.db"))
        }
        start { assertEquals(emptyList(), it.ids(), "the keyring that isn't here may have its sign-in, and would start it") }
        // Listed alone with no sign-in in the file, the next start would wait for a keyring, and refuse every sign-in.
        FileSecrets(file).put(cy, token)
        start { assertEquals(emptyList(), it.ids()) }
        assertEquals(token, FileSecrets(file).get(cy))
        FileSecrets(file).put(ada, token)
        start(ada) { assertEquals(listOf("signed-in", "signed-out"), it.all().map { a -> a.state }) }
        assertNull(FileSecrets(file).get(cy))
        start(ada) { assertEquals(listOf(Ids.account(ada)), it.ids(), "its sign-in was never in the file") }
    }

    @Test
    fun `an account only in the store is listed again once its sign-in goes, though the open keyring doesn't answer at first (#839)`() {
        val cy = Ids.account("cy@example.com", "microsoft")
        fake.add(mapOf("service" to "Mail (test)", "account" to cy), "his")
        fake.silent = setOf("SearchItems")
        withAccounts(stored = listOf(cy)) { accounts ->
            accounts.migrate(dir.resolve("token.json"))
            accounts.startAll()
            until("not open") { accounts.keyringState == KeyringState.OPEN }
            assertEquals(emptyList(), accounts.ids())
            fake.silent = emptySet()
            until("not listed") { accounts.ids() == listOf(cy) }
            assertTrue(fake.entries.isEmpty())
        }
    }

    @Test
    fun `signed out of while it waits to be tried again, an account isn't started, and signed in to again it has one work (#391)`() {
        val fails = java.util.concurrent.atomic.AtomicBoolean(true)
        val bo = "bo@example.org"
        fun signedIn() = SignedIn(bo, com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().createObjectNode().put("token", "new").put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("account", bo))
        val log = CopyOnWriteArrayList<String>()
        withAccounts(ada, bo, log = log, given = { if (fails.get()) throw IllegalStateException("not given") }) { accounts ->
            accounts.startAll()
            until("not tried: $log") { log.count { "Couldn't start" in it } == 2 }
            assertNotNull(accounts.signOut(Ids.account(ada)))
            fails.set(false)
            until("bo's not started: $log") { accounts.runs().map { it.email } == listOf(bo) }
            // At work with the sign-in before, a newer one waiting to be given back.
            fails.set(true)
            assertFailsWith<IllegalStateException> { accounts.add(signedIn()) }
            assertNotNull(accounts.signOut(Ids.account(bo)))
            fails.set(false)
            accounts.startAll(idle = true)
            assertTrue(accounts.runs().isEmpty())
            accounts.add(signedIn())
            val now = accounts.runs().single()
            accounts.startAll(idle = true)
            assertTrue(accounts.runs().single() === now && !now.stopped)
        }
    }

    @Test
    fun `what is wanted again and again comes later each time, soon again once it isn't, and one that fails ends nothing (#391)`() {
        val every = Duration.ofMillis(50)
        val keyring = Keyring({ MemorySecrets() }, every).made().apply { open() }
        val failed = CompletableFuture<Unit>()
        keyring.later { failed.complete(Unit); throw IllegalStateException("made up") }
        failed.get(5, TimeUnit.SECONDS)
        val at = CopyOnWriteArrayList<Long>()
        fun work() {
            at += System.nanoTime()
            if (at.size < 6) keyring.later(::work)
        }
        keyring.later(::work)
        until("not done: ${at.size}") { at.size == 6 }
        // At least: a busy machine only makes them longer.
        at.zipWithNext { a, b -> b - a }.forEachIndexed { i, gap -> assertTrue(gap >= every.toNanos() shl (i + 1).coerceAtMost(4), "gap $i: $gap") }
        // One asked for just as the last ends may count as wanted again, so not the first alone.
        assertTrue((1..3).any {
            val done = CompletableFuture<Long>()
            val since = System.nanoTime()
            keyring.later { done.complete(System.nanoTime() - since) }
            done.get(5, TimeUnit.SECONDS) < every.toNanos() * 20
        })
    }

    @Test
    fun `where reading may ask the person, what couldn't be started isn't read again by itself (#391)`() {
        assertTrue(KeyringSecrets("Mail (test)", null, other = { throw IllegalStateException("not opened") }) { null }.asksToRead)
        assertFalse(secrets().asksToRead)
        val tried = java.util.concurrent.atomic.AtomicInteger()
        val asks = object : Secrets by MemorySecrets() {
            override val asksToRead = true
        }
        val keyring = Keyring({ asks }, Duration.ofMillis(5)).made().apply { open() }
        keyring.later { tried.incrementAndGet() }
        Thread.sleep(200)
        assertEquals(0, tried.get())
        assertFalse(keyring.rereads)
    }

    @Test
    fun `signed in to again, and locked just after that was kept, its work stops, and starts with the new sign-in once unlocked (#391)`() {
        val locks = java.util.concurrent.atomic.AtomicBoolean(false)
        withAccounts(ada, given = { if (locks.get()) fake.locked = true }) { accounts ->
            accounts.startAll()
            until("not started") { accounts.runs().size == 1 }
            val before = accounts.runs().single()
            locks.set(true)
            val token = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().createObjectNode().put("token", "new").put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("account", ada)
            assertEquals("signed-in", accounts.add(SignedIn(ada, token)).state)
            assertTrue(before.stopped && accounts.runs().isEmpty())
            locks.set(false)
            fake.locked = false
            until("not started again") { accounts.runs().size == 1 }
            assertEquals("new", accounts.runs().single().google!!.accessToken())
            assertEquals(0, fake.asked.get())
        }
    }

    @Test
    fun `where reading may ask, an account that couldn't be started is read once, and the log says to sign in, not that Mail tries again (#391)`() {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val asks = object : Secrets by MemorySecrets() {
            override val asksToRead = true
            override fun get(name: String): String? {
                reads.incrementAndGet()
                throw IllegalStateException("not given")
            }
        }
        val store = org.liberationdata.mail.store.MailStore(dir.resolve("mail.db"))
        val list = AccountList(dir.resolve("accounts.json")).apply { save(listOf(AccountEntry(ada))) }
        val log = CopyOnWriteArrayList<String>()
        val accounts = Accounts(
            store, Keyring({ asks }, Duration.ofMillis(5)).made().apply { open() }, list, org.liberationdata.mail.store.ContentFiles(dir), null,
            gmailFor = { throw IllegalStateException("not read") }, signIn = null, sync = false, log = { log += it },
        )
        store.use {
            accounts.startAll()
            Thread.sleep(200)
            assertEquals(1, reads.get())
            assertEquals(1, log.count { "Couldn't start" in it && it.endsWith("(IllegalStateException). Sign in to it again.") }, "$log")
        }
    }

    @Test
    fun `whether it is wanted at the start can't be read, and an unlock is seen all the same (#391)`() {
        fake.locked = true
        fake.answer = false
        val keyring = keyring()
        keyring.openSoon(watched = { true }) { throw java.nio.file.NoSuchFileException("accounts.json") }
        until("not locked") { keyring.state == KeyringState.LOCKED }
        fake.locked = false
        until("never looked at again") { keyring.state == KeyringState.OPEN }
        assertEquals(0, fake.asked.get())
    }

    @Test
    fun `locked while something waits to be tried again, that isn't tried until it is open (#391)`() {
        val locked = java.util.concurrent.atomic.AtomicBoolean(false)
        val store = object : Secrets by MemorySecrets() {
            override fun get(name: String): String? = if (locked.get()) throw KeyringNotOpenException(KeyringState.LOCKED) else null
            override fun state() = if (locked.get()) KeyringState.LOCKED else KeyringState.OPEN
        }
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val tried = CopyOnWriteArrayList<KeyringState>()
        val keyring = Keyring({ store }, Duration.ofMillis(300)).made().apply { open() }
        keyring.changed = { if (it == KeyringState.OPEN) opened.incrementAndGet() }
        keyring.later { tried += keyring.state }
        locked.set(true)
        assertFailsWith<KeyringNotOpenException> { keyring.get(ada) }
        Thread.sleep(700)
        assertFalse(KeyringState.LOCKED in tried, "$tried")
        locked.set(false)
        until("not open") { opened.get() == 1 }
        // And what is asked for then is done.
        val again = CompletableFuture<Unit>()
        keyring.later { again.complete(Unit) }
        again.get(5, TimeUnit.SECONDS)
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
        val keyring = Keyring({ counted }, Duration.ofMillis(20), Duration.ofMillis(100)).made()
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
    fun `closed while its start waits for one to come up, it stops looking (#731)`() {
        // A keyring slow to answer: the close's interrupt ends the start's call to it, not a pause between calls.
        val looker = CompletableFuture<Thread>()
        val keyring = Keyring({ looker.complete(Thread.currentThread()); Thread.sleep(10_000); null }, Duration.ofMillis(20), Duration.ofSeconds(60)).made()
        keyring.openSoon(wanted = { false })
        val thread = looker.get(5, TimeUnit.SECONDS)
        keyring.close()
        assertFalse(thread.isAlive, "still looking")
    }

    @Test
    fun `closed as its start finds one, it doesn't look at it nor ask (#731)`() {
        val looks = java.util.concurrent.atomic.AtomicInteger()
        val counted = object : Secrets {
            override fun get(name: String): String? = null
            override fun put(name: String, value: String) {}
            override fun delete(name: String, ask: Boolean) {}
            override fun state() = looks.incrementAndGet().let { KeyringState.LOCKED }
        }
        // A keyring that comes up as it is closed: the close's interrupt doesn't end this call to it.
        val looker = CompletableFuture<Thread>()
        val found = java.util.concurrent.atomic.AtomicBoolean(false)
        val keyring = Keyring({ looker.complete(Thread.currentThread()); while (!found.get()) Thread.onSpinWait(); counted }, Duration.ofMillis(20)).made()
        keyring.openSoon(wanted = { true })
        val thread = looker.get(5, TimeUnit.SECONDS)
        val closing = thread { keyring.close() }
        until("not closed") { thread.isInterrupted }
        found.set(true)
        closing.join(5_000)
        assertFalse(thread.isAlive, "still looking")
        assertEquals(0, looks.get())
    }

    @Test
    fun `closed as its start looks at one, it finds it locked but doesn't ask (#731)`() {
        // A look the close's interrupt doesn't end: it answers LOCKED once interrupted.
        val looker = CompletableFuture<Thread>()
        val unlocked = java.util.concurrent.CountDownLatch(1)
        val slow = object : Secrets {
            override fun get(name: String): String? = null
            override fun put(name: String, value: String) {}
            override fun delete(name: String, ask: Boolean) {}
            override fun state(): KeyringState {
                looker.complete(Thread.currentThread())
                while (!Thread.currentThread().isInterrupted) Thread.onSpinWait()
                return KeyringState.LOCKED
            }
            override fun unlock() = unlocked.countDown()
        }
        val keyring = Keyring({ slow }, Duration.ofMillis(20)).made()
        keyring.openSoon(wanted = { true })
        val thread = looker.get(5, TimeUnit.SECONDS)
        keyring.close()
        assertFalse(thread.isAlive, "still looking")
        assertFalse(unlocked.await(500, TimeUnit.MILLISECONDS), "asked after it was closed")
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
