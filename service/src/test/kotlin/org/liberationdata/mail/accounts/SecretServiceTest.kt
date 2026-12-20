package org.liberationdata.mail.accounts

import com.github.javakeyring.PasswordAccessException
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.time.Duration
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Linux keyring that refuses, stays locked or starts again, as it is met: a made-up one, on a bus of its own. */
class SecretServiceTest {
    private val dir = Files.createTempDirectory("secrets")
    private val fake = assumeTrue(FakeSecretService.canRun, "needs dbus-daemon").let { FakeSecretService(dir) }
    private val secrets = KeyringSecrets("Mail (test)", null) { SecretService(fake.connect(), Duration.ofSeconds(1)) }
    private val ada = "ada@example.org"
    private val its = mapOf("service" to "Mail (test)", "account" to ada)

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        fake.close()
        dir.deleteRecursively()
    }

    private fun values() = fake.entries.values.map { it.value }
    private fun questions(work: () -> Unit): Int = fake.asked.get().let { before -> work(); fake.asked.get() - before }

    @Test
    fun `an entry is kept, replaced, given back and forgotten, in one session and unasked`() {
        assertNull(secrets.get(ada))
        secrets.put(ada, "one é 漢")
        assertEquals("one é 漢", secrets.get(ada))
        secrets.put(ada, "two")
        assertEquals("two", secrets.get(ada))
        assertEquals(listOf("two"), values())
        secrets.delete(ada)
        assertNull(secrets.get(ada))
        assertEquals(0 to 1, fake.asked.get() to fake.opened.get())
    }

    @Test
    fun `left locked, a write fails with what to do, the entry as it was, asked once - new or not, put away or not answered`() {
        for (said in listOf(false, null)) for (entry in listOf(true, false)) {
            if (entry) secrets.put(ada, "before")
            fake.locked = true
            fake.answer = said
            assertEquals(1, questions {
                val e = assertFailsWith<SecretNotKeptException> { secrets.put(ada, "after") }
                assertEquals("the system keyring didn't take it. If it is locked, unlock it and try again.", e.message)
            })
            assertEquals(if (entry) listOf("before") else emptyList(), values())
            if (entry) assertEquals(1, questions { assertFailsWith<PasswordAccessException> { secrets.get(ada) } })
            fake.locked = false
            secrets.delete(ada)
        }
        assertEquals(1, fake.opened.get())
    }

    @Test
    fun `unlocked when asked, the write is kept`() {
        fake.locked = true
        assertEquals(1, questions { secrets.put(ada, "kept") })
        assertEquals("kept", secrets.get(ada))
    }

    @Test
    fun `a keyring that started again is asked in a new session, for a write over an entry, a new one and a read`() {
        secrets.put(ada, "one")
        fake.startAgain()
        secrets.put(ada, "two")
        assertEquals(listOf("two"), values())
        fake.startAgain()
        secrets.put("bo@example.org", "bo's")
        assertEquals(setOf("two", "bo's"), values().toSet())
        fake.startAgain()
        assertEquals("two", secrets.get(ada))
        assertEquals(4, fake.opened.get())
    }

    @Test
    fun `started again and locked, it is asked once, and no answer to an earlier question is taken for this one's`() {
        fake.locked = true
        secrets.put(ada, "one")
        // Its first question has the name the first one had before.
        fake.startAgain(locked = true)
        fake.answer = false
        assertEquals(1, questions { assertFailsWith<SecretNotKeptException> { secrets.put(ada, "two") } })
        fake.answer = true
        assertEquals(1, questions { secrets.put(ada, "two") })
        assertEquals(listOf("two"), values())
        assertEquals(2, fake.opened.get())
    }

    @Test
    fun `a write dropped without a word is said, after one new session and no more`() {
        secrets.put(ada, "one")
        fake.drops = true
        assertFailsWith<SecretNotKeptException> { secrets.put(ada, "two") }
        assertEquals(listOf("one"), values())
        assertEquals(2, fake.opened.get())
    }

    @Test
    fun `a keyring that asks before it keeps an entry is asked once, and a no is the answer`() {
        fake.asksToKeep = true
        fake.answer = false
        assertEquals(1, questions { assertFailsWith<SecretNotKeptException> { secrets.put(ada, "one") } })
        fake.answer = true
        assertEquals(1, questions { secrets.put(ada, "one") })
        assertEquals("one", secrets.get(ada))
        // Its question to unlock too, named as its others are.
        fake.locked = true
        assertEquals(1, questions { assertEquals("one", secrets.get(ada)) })
    }

    @Test
    fun `opened while locked, it asks once, and is the keyring to use whatever the answer`() {
        fake.add(its, "one")
        fake.locked = true
        fake.answer = false
        assertEquals(1, questions { secrets.open() })
        fake.answer = true
        assertEquals("one", secrets.get(ada))
    }

    @Test
    fun `one that can't be asked to unlock as it is opened isn't opened, for another try to follow`() {
        fake.locked = true
        fake.silent = setOf("Unlock")
        assertFailsWith<PasswordAccessException> { SecretService(fake.connect()) }
    }

    @Test
    fun `a search not answered isn't taken for no sign-in, but with no default collection there is none`() {
        fake.add(its, "one")
        fake.silent = setOf("SearchItems")
        assertFailsWith<PasswordAccessException> { secrets.get(ada) }
        fake.silent = setOf("SearchItems", "Get")
        assertNull(secrets.get(ada))
    }

    @Test
    fun `two entries for one sign-in are one after a write, also when the first wasn't found in time`() {
        fake.add(its, "a")
        fake.add(its, "b")
        assertNull(secrets.get(ada))
        secrets.put(ada, "c")
        assertEquals(listOf("c"), values())
        fake.slowSearch = true
        secrets.put(ada, "d")
        assertEquals(listOf("d"), values())
        fake.add(its, "e")
        secrets.delete(ada)
        assertTrue(fake.entries.isEmpty())
    }

    @Test
    fun `with no Secret Service on the bus there is none to use`() {
        fake.leave()
        val e = assertFailsWith<PasswordAccessException> { SecretService(fake.connect()) }
        assertEquals("No keyring service answers", e.message)
    }
}
