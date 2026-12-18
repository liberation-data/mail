package org.liberationdata.mail.store

import org.liberationdata.mail.accounts.FileSecrets
import org.liberationdata.mail.gmail.FileTokenStore
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Owner-only directories and files: 0700 and 0600 where there are POSIX permissions, and made all the same where there
 * are none (Windows), rather than the service failing to start. A zip file system stands in for one without: like
 * NTFS, it has no "posix" view, and asking it for POSIX permissions throws as Windows does.
 */
class OwnerOnlyTest {
    private val dir = Files.createTempDirectory("owner-only-test")
    private val zip = FileSystems.newFileSystem(dir.resolve("no-posix.zip"), mapOf("create" to "true"))

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() {
        zip.close()
        dir.deleteRecursively()
    }

    @Test
    fun `where there are POSIX permissions, directories are 0700 and files 0600`() {
        assertTrue(OwnerOnly.posix(dir))
        val data = dir.resolve("a/b")
        OwnerOnly.dir(data)
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(data)))
        Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rwxr-xr-x"))
        OwnerOnly.dir(data)
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(data)), "an existing one is made owner-only too")

        val file = data.resolve("accounts.json")
        OwnerOnly.write(file, "[]".toByteArray())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(OwnerOnly.tempFile(data, ".tmp-", ""))))
    }

    @Test
    fun `where there are none, as on Windows, the store's directories and every owner-only file are still made`() {
        val root = zip.getPath("/Users/someone/.local/share/mail")
        assertFalse(OwnerOnly.posix(root))
        OwnerOnly.dir(root)
        OwnerOnly.dir(root)
        assertTrue(Files.isDirectory(root))
        assertFailsWith<UnsupportedOperationException>("POSIX permissions throw here, as on Windows") {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
        }

        val files = ContentFiles(root)
        val rel = files.saveHtml("m1", "<p>hello</p>")
        assertEquals("<p>hello</p>", files.html(rel))

        OwnerOnly.write(root.resolve("accounts.json"), "[]".toByteArray())
        assertEquals("[]", Files.readString(root.resolve("accounts.json")))

        // (Read back as text: their own readers go through Path.toFile, which a zip file system hasn't.)
        FileSecrets(root.resolve("secrets.json")).put("a", "b")
        assertEquals("""{"a":"b"}""", Files.readString(root.resolve("secrets.json")))

        val token = jacksonObjectMapper().createObjectNode().put("token", "t")
        FileTokenStore(root.resolve("token.json")).write(token)
        assertEquals(token, jacksonObjectMapper().readTree(Files.readString(root.resolve("token.json"))))

        val left = Files.list(root).use { s -> s.map { it.fileName.toString().trimEnd('/') }.sorted().toList() }
        assertEquals(listOf("accounts.json", "bodies", "files", "secrets.json", "token.json"), left, "no temporary file left behind")
    }
}
