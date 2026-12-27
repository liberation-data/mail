package org.liberationdata.mail.store

import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class WriteOutTest {
    private val dir = Files.createTempDirectory("write-out")

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() = dir.deleteRecursively()

    @Test
    fun `on Linux a file is written out and left as it was, one that isn't there is not made, and elsewhere nothing is done`() {
        val linux = "linux" in System.getProperty("os.name").lowercase()
        // Any name of a file: the system is given it as UTF-8.
        val file = dir.resolve("mail store é.db-wal")
        val words = ByteArray(100_000) { it.toByte() }
        Files.write(file, words)
        assertEquals(linux, WriteOut.of(file))
        assertContentEquals(words, Files.readAllBytes(file))
        assertFalse(WriteOut.of(dir.resolve("none")))
        assertFalse(Files.exists(dir.resolve("none")))
    }

    @Test
    fun `on Linux a file this process has open is written out by that, and one it hasn't is left`() {
        val linux = "linux" in System.getProperty("os.name").lowercase()
        val file = dir.resolve("mail store é.db")
        Files.write(file, ByteArray(100_000))
        assertFalse(WriteOut.opened(file))
        java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.READ).use {
            assertEquals(linux, WriteOut.opened(file))
            // Still open.
            assertEquals(100_000, it.size())
        }
        assertFalse(WriteOut.opened(file))
    }

    @Test
    fun `no file is left open`() {
        val open = dir.resolve("a")
        Files.write(open, ByteArray(10))
        val fds = java.io.File("/proc/self/fd")
        if (!fds.isDirectory) return
        repeat(200) { WriteOut.of(open) }
        assertEquals(0, fds.listFiles()!!.count { runCatching { Files.readSymbolicLink(it.toPath()) == open.toRealPath() }.getOrDefault(false) })
    }
}
