package org.liberationdata.mail.store

import org.liberationdata.mail.accounts.FileSecrets
import org.liberationdata.mail.gmail.FileTokenStore
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.common.jimfs.Configuration
import com.google.common.jimfs.Jimfs
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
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

    @Test
    fun `where there are access lists and no POSIX permissions, as on NTFS, a directory is its owner's alone, and what is made in it`() {
        Jimfs.newFileSystem(Configuration.windows().toBuilder().setAttributeViews("basic", "owner", "acl").build()).use { fs ->
            val root = fs.getPath("C:\\Mail data")
            Files.createDirectories(root)
            val view = Files.getFileAttributeView(root, AclFileAttributeView::class.java)
            // As a folder made at the top of a drive (MAIL_DB set there): every signed-in user may read and change what is in it.
            val everyone = fs.userPrincipalLookupService.lookupPrincipalByGroupName("Authenticated Users")
            view.acl = listOf(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(everyone).setPermissions(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA).setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT).build())
            assertFalse(OwnerOnly.posix(root))

            val data = root.resolve("data")
            val protected = mutableListOf<java.nio.file.Path>()
            OwnerOnly.dir(data, protected::add)
            OwnerOnly.dir(root, protected::add)
            for (d in listOf(root, data)) assertEquals(OwnerOnly.ownerOnly(view.owner), Files.getFileAttributeView(d, AclFileAttributeView::class.java).acl, "$d")
            assertEquals(listOf(data, root), protected, "each list changed is closed to inheritance too")

            OwnerOnly.dir(data, protected::add)
            OwnerOnly.dir(root, protected::add)
            assertEquals(listOf(data, root), protected, "a list already owner-only is left as it is")
            OwnerOnly.protectOnWindows(root) // Off Windows' own file system it leaves inheritance alone, rather than run icacls.
        }
    }

    @Test
    fun `a command that never ends is stopped at its timeout, not waited for, and one that fails says what it printed`() {
        val started = System.nanoTime()
        val e = assertFailsWith<java.io.IOException> { OwnerOnly.run(listOf("sh", "-c", "echo hanging; exec sleep 30"), "Couldn't", timeoutSeconds = 1) }
        assertTrue((System.nanoTime() - started) / 1_000_000_000 < 10, "stopped at its timeout")
        assertTrue("hanging" in e.message!!, e.message)
        val failed = assertFailsWith<java.io.IOException> { OwnerOnly.run(listOf("sh", "-c", "echo Access is denied.; exit 5"), "Couldn't close it") }
        assertEquals("Couldn't close it: Access is denied.", failed.message)
        OwnerOnly.run(listOf("sh", "-c", "echo processed"), "Couldn't")
    }

    @Test
    fun `what a command prints is kept to a bounded size, and one left running when the wait is interrupted is stopped`() {
        val e = assertFailsWith<java.io.IOException> { OwnerOnly.run(listOf("sh", "-c", "head -c 1000000 /dev/zero | tr '\\0' x; exit 1"), "Couldn't") }
        assertTrue(e.message!!.length < 10_000, "${e.message!!.length} characters")
        val before = ProcessHandle.current().children().count()
        Thread.currentThread().interrupt()
        assertFailsWith<InterruptedException> { OwnerOnly.run(listOf("sleep", "30"), "Couldn't") }
        Thread.interrupted()
        Thread.sleep(500)
        assertEquals(before, ProcessHandle.current().children().filter { it.isAlive }.count(), "the command is stopped")
    }

    @Test
    fun `the owner-only access list, where the owner may do everything, and so may nobody else, in it and everything made in it`() {
        val owner = java.nio.file.attribute.UserPrincipal { "someone" }
        val acl = OwnerOnly.ownerOnly(owner)
        assertEquals(1, acl.size)
        with(acl.single()) {
            assertEquals(AclEntryType.ALLOW, type())
            assertEquals(owner, principal())
            assertEquals(AclEntryPermission.entries.toSet(), permissions())
            assertEquals(setOf(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT), flags())
        }
    }
}
