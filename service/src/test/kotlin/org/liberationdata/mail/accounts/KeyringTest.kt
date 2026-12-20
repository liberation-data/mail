package org.liberationdata.mail.accounts

import org.junit.jupiter.api.Assumptions.assumeTrue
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

    private fun keyring(elsewhere: (anyway: Boolean, Secrets) -> Boolean = { _, _ -> true }, patience: Duration = Duration.ofMillis(100)) =
        Keyring({ anyway -> openSecrets(file, {}, inFile = false, keyring = ::secrets) { elsewhere(anyway, it) } }, Duration.ofMillis(20), patience).apply { changed = { states += it } }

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
        val presses = (1..5).map { CompletableFuture.supplyAsync { keyring.ask() } }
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
    fun `with no keyring to come, the file is used as someone signs in again, and not before`() {
        fake.leave()
        val keyring = keyring({ anyway, _ -> !anyway }).apply { openSoon { true } }
        until("not missing") { keyring.state == KeyringState.MISSING }
        assertFalse(keyring.isFile)
        keyring.settle()
        keyring.put(ada, "hers")
        assertTrue(keyring.isFile)
        assertEquals("hers", FileSecrets(file).get(ada))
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
