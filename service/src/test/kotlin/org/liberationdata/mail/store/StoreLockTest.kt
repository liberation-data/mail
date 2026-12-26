package org.liberationdata.mail.store

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StoreLockTest {
    private val dir = Files.createTempDirectory("store-lock-test")
    private val db = dir.resolve("mail.db")
    private val said = mutableListOf<String>()
    private val children = mutableListOf<Process>()

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() {
        children.forEach { it.destroyForcibly().waitFor() }
        dir.deleteRecursively()
    }

    private fun take(at: Path = db, patience: Duration = Duration.ZERO) = StoreLock.take(at, said::add, patience)

    /** Another JVM of these tests' classes, whose own home is [dir]. */
    private fun java(main: String, vararg args: String, store: String = db.toString()): Process {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        return ProcessBuilder(listOf(java, "-Duser.home=$dir", "-cp", System.getProperty("java.class.path"), main) + args)
            .also { it.environment().keys.removeIf { k -> k.startsWith("MAIL_") }; it.environment()["MAIL_DB"] = store; it.environment()["MAIL_SECRETS"] = "file" }
            .directory(Files.createDirectories(dir.resolve("work")).toFile()).redirectErrorStream(true).start().also(children::add)
    }

    private fun holder() = java("org.liberationdata.mail.store.StoreLockHolderKt", db.toString()).also { assertEquals("held", it.inputReader().readLine()) }

    @Test
    fun `a store has one service at a time, and is free again when that ends, also when it is killed`() {
        val other = holder()
        assertFailsWith<StoreInUseException> { take() }
        other.destroyForcibly().waitFor()
        val mine = assertNotNull(take())
        assertFailsWith<StoreInUseException> { take() }
        mine.close()
        assertNotNull(take()).close()
        assertTrue(said.isEmpty(), "$said")
    }

    @Test
    fun `one that is stopping is waited for`() {
        val other = holder()
        Thread.ofPlatform().daemon().start { Thread.sleep(500); other.destroy() }
        assertNotNull(take(patience = Duration.ofSeconds(20))).close()
    }

    @Test
    fun `a store is the same by another path to it, and another store beside it isn't`() {
        db.writeText("")
        val link = Files.createSymbolicLink(dir.resolve("link.db"), db)
        take().use {
            assertFailsWith<StoreInUseException> { take(link) }
            assertNotNull(take(dir.resolve("other.db"))).close()
        }
    }

    @Test
    fun `where there can be no lock, Mail goes on without, and says so`() {
        Files.createDirectory(dir.resolve("mail.db.lock"))
        assertNull(take())
        assertEquals(1, said.size)
        assertTrue(said.single().startsWith("No lock on the store ("), said.single())
    }

    @Test
    fun `a second service says Mail is already running, ends with its own code, and never opens the store`() {
        holder()
        val second = java("org.liberationdata.mail.MainKt", "serve", "--port", "0", "--no-sync")
        // Its end first: one let in would never end, nor would its output.
        assertTrue(second.waitFor(60, TimeUnit.SECONDS), "the second service still runs")
        val output = second.inputReader().readText()
        assertEquals(75, second.exitValue(), output)
        assertTrue("Another Mail service is already running on this mail." in output, output)
        assertFalse("Exception" in output, output)
        assertEquals(setOf("mail.db.lock", "work"), Files.list(dir).use { files -> files.map { it.fileName.toString() }.toList().toSet() })
    }

    @Test
    fun `the store is in the home folder the app gives, an empty MAIL_DB counting as none`() {
        val status = java("org.liberationdata.mail.MainKt", "status", store = "")
        assertTrue(status.waitFor(60, TimeUnit.SECONDS), "status still runs")
        val output = status.inputReader().readText()
        assertEquals(0, status.exitValue(), output)
        assertTrue(Files.isRegularFile(dir.resolve(".local/share/mail/mail.db")), output)
    }
}
