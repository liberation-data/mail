package org.liberationdata.mail.search

import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The searches kept as mailboxes (#7), in a temp folder. */
class SmartMailboxesTest {
    private val file = Files.createTempDirectory("smart-mailboxes-test").resolve(SmartMailboxes.FILE)
    private val receipts = SmartMailbox("a", "Receipts", "receipts from this year")
    private val ada = SmartMailbox("b", "Ada", "from ada", trash = true)

    @Test
    fun `kept in their order, for the next start too, readable by their owner alone`() {
        val kept = SmartMailboxes(file)
        assertEquals(SmartMailboxList(), kept.get())
        assertEquals(SmartMailboxList(1, listOf(ada, receipts)), kept.put(0, listOf(ada, receipts.copy(name = " Receipts "))))
        assertEquals(SmartMailboxList(1, listOf(ada, receipts)), SmartMailboxes(file).get())
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun `a window that read them before another changed them keeps nothing`() {
        val kept = SmartMailboxes(file)
        kept.put(0, listOf(ada))
        assertEquals(null, kept.put(0, listOf(receipts)))
        assertEquals(listOf(ada), kept.get().mailboxes)
    }

    @Test
    fun `one without a name or words, too long, twice, or too many are refused`() {
        val kept = SmartMailboxes(file)
        val bad = listOf(
            listOf(ada.copy(id = "")), listOf(ada.copy(name = " ")), listOf(ada.copy(words = " ")),
            listOf(ada.copy(id = "x".repeat(SmartMailboxes.LONGEST_ID + 1))), listOf(ada.copy(name = "x".repeat(SmartMailboxes.LONGEST_NAME + 1))),
            listOf(ada.copy(words = "x".repeat(SmartMailboxes.LONGEST_WORDS + 1))), listOf(ada, ada), List(SmartMailboxes.MOST + 1) { ada.copy(id = "$it") },
        )
        for (b in bad) assertFailsWith<IllegalArgumentException>("$b".take(80)) { kept.put(0, b) }
        assertEquals(SmartMailboxList(), kept.get())
    }

    @Test
    fun `a file that can't be read is kept beside the new one`() {
        Files.writeString(file, "{not json")
        val kept = SmartMailboxes(file)
        assertEquals(SmartMailboxList(), kept.get())
        kept.put(0, listOf(ada))
        assertEquals("{not json", Files.readString(file.resolveSibling("${SmartMailboxes.FILE}.damaged")))
        assertTrue(Files.readString(file).contains("from ada"))
    }

    @Test
    fun `an empty file, a null for a mailbox or its name, or another kind of value is a damaged file`() {
        for (bad in listOf("", "null", "[]", """{"rev":1,"mailboxes":null}""", """{"rev":1,"mailboxes":[null]}""", """{"rev":1,"mailboxes":[{"id":"a","name":null,"words":"x"}]}""", """{"rev":1,"mailboxes":[{"id":"a","words":"x"}]}""")) {
            Files.writeString(file, bad)
            assertEquals(SmartMailboxList(), SmartMailboxes(file).get(), bad)
            assertEquals(bad, Files.readString(file.resolveSibling("${SmartMailboxes.FILE}.damaged")))
        }
    }

    @Test
    fun `a file the disk doesn't give is no empty list, and is left where it is`() {
        Files.createDirectory(file) // Reading it fails, as of a disk that does.
        val kept = SmartMailboxes(file)
        assertFailsWith<UncheckedIOException> { kept.get() }
        assertFailsWith<UncheckedIOException> { kept.put(0, listOf(ada)) }
        assertTrue(Files.isDirectory(file))
        Files.delete(file)
        assertEquals(SmartMailboxList(1, listOf(ada)), kept.put(0, listOf(ada)))
    }

    @Test
    fun `a damaged file that can't be put aside is not written over`() {
        Files.writeString(file, "{not json")
        Files.createDirectories(file.resolveSibling("${SmartMailboxes.FILE}.damaged").resolve("full"))
        assertFailsWith<UncheckedIOException> { SmartMailboxes(file).put(0, listOf(ada)) }
        assertEquals("{not json", Files.readString(file))
    }

    @Test
    fun `a write that fails changes nothing`() {
        val kept = SmartMailboxes(file)
        kept.put(0, listOf(ada))
        file.parent.toFile().deleteRecursively()
        assertFailsWith<UncheckedIOException> { kept.put(1, listOf(receipts)) }
        assertEquals(SmartMailboxList(1, listOf(ada)), kept.get())
    }

    @Test
    fun `what a later Mail adds is passed over`() {
        Files.writeString(file, """{"rev":4,"later":1,"mailboxes":[{"id":"b","name":"Ada","words":"from ada","later":true}]}""")
        assertEquals(SmartMailboxList(4, listOf(ada.copy(trash = false))), SmartMailboxes(file).get())
    }
}
