package org.liberationdata.mail.store

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.util.concurrent.TimeUnit

/**
 * Directories and files only their owner may read: the store, its bodies and files, the accounts, the token, the
 * secrets file. Directories are 0700 and files 0600 where the file system has POSIX permissions (Linux, macOS).
 *
 * Where it has none (Windows' NTFS) asking for POSIX ones throws (UnsupportedOperationException), and the service would
 * not start. There a directory gets an access list instead ([ownerOnly]): its owner may do everything, nobody else
 * anything, and each file and directory made in it inherits that. Mail's are in the user's own profile
 * (C:\Users\<name>) unless MAIL_DB says otherwise, and a folder outside it (at the top of a drive, say) would otherwise
 * let every signed-in user read what is in it. A file system with neither (FAT) has them made as they are.
 *
 * Setting an access list through the JDK (AclFileAttributeView) replaces the whole list, inherited entries included, but
 * leaves the folder open to inheritance: the JDK writes it with SetFileSecurity and never sets SE_DACL_PROTECTED, and
 * has no way to. A later change made on a parent folder and passed down to what is in it (Explorer's "Replace all child
 * object permission entries", `icacls /t`, `icacls /reset`) would then bring the parent's entries back. So on Windows a
 * folder whose list was just changed is also closed to inheritance with Windows' own icacls (`/inheritance:r`, which
 * sets SE_DACL_PROTECTED), as the JDK can't and the service has no native code. What is made in it after inherits
 * only the owner's entry. The release build's Windows smoke test checks a store outside the profile with icacls.
 */
object OwnerOnly {
    private val DIR = PosixFilePermissions.fromString("rwx------")
    private val FILE = PosixFilePermissions.fromString("rw-------")

    /** Whether [p]'s file system has POSIX permissions. */
    fun posix(p: Path): Boolean = "posix" in p.fileSystem.supportedFileAttributeViews()

    /**
     * Makes [dir] (and its parents) if missing, and makes it owner-only: 0700, or [ownerOnly] where there are access
     * lists. An access list already owner-only is left as it is (a folder made in an owner-only one inherits that); one
     * that isn't is replaced and then [protect]ed from inheritance.
     */
    fun dir(dir: Path, protect: (Path) -> Unit = ::protectOnWindows) {
        if (!posix(dir)) {
            Files.createDirectories(dir)
            if (Files.getFileStore(dir).supportsFileAttributeView(AclFileAttributeView::class.java)) {
                val view = Files.getFileAttributeView(dir, AclFileAttributeView::class.java)
                val wanted = ownerOnly(view.owner)
                // The JDK reads an inherited entry as it does one set here (it doesn't report INHERITED_ACE).
                if (view.acl != wanted) {
                    view.acl = wanted
                    protect(dir)
                }
            }
            return
        }
        if (!Files.isDirectory(dir)) Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(DIR))
        Files.setPosixFilePermissions(dir, DIR)
    }

    /** A new empty file in [dir], owner-only (0600) from the start where there are POSIX permissions. */
    fun tempFile(dir: Path, prefix: String, suffix: String?): Path =
        Files.createTempFile(dir, prefix, suffix, *fileAttributes(dir))

    /** Writes [bytes] to [file] whole or not at all (a temporary file beside it, moved over it), readable only by the user. */
    fun write(file: Path, bytes: ByteArray) {
        val tmp = tempFile(file.toAbsolutePath().parent, ".${file.fileName.toString().substringBefore('.')}-", ".tmp")
        try {
            Files.write(tmp, bytes)
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** The access list of an owner-only directory: [owner] may do everything, in it and in all made in it; nobody else. */
    fun ownerOnly(owner: UserPrincipal): List<AclEntry> = listOf(
        AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner).setPermissions(AclEntryPermission.entries.toSet())
            .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT).build(),
    )

    /**
     * Closes [dir] to inheritance (SE_DACL_PROTECTED) with Windows' icacls, from System32 rather than the PATH; its list
     * is already owner-only, so nothing else changes. Only on Windows' own file system; anything else is left as it is.
     * Throws if icacls fails, as the folder would otherwise be owner-only only until a parent's entries are passed down.
     */
    fun protectOnWindows(dir: Path) {
        if (dir.fileSystem != FileSystems.getDefault() || !System.getProperty("os.name").startsWith("Windows")) return
        val icacls = Path.of(System.getenv("SystemRoot") ?: "C:\\Windows", "System32", "icacls.exe").toString()
        run(listOf(icacls, dir.toAbsolutePath().toString(), "/inheritance:r", "/q"), "Couldn't close $dir to inherited permissions (icacls /inheritance:r)")
    }

    /**
     * Runs [command] (no shell) and waits for it at most [timeoutSeconds]; throws, with [failure] and what it printed, if
     * it fails or takes longer (then it is stopped, as it is if the wait is interrupted). Its output, the first
     * [OUTPUT_LIMIT] characters of it, is read on a thread of its own, so a command that never ends can't hold the read
     * past the timeout.
     */
    internal fun run(command: List<String>, failure: String, timeoutSeconds: Long = 30) {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().use {
                    val buffer = CharArray(4096)
                    while (true) {
                        val n = it.read(buffer).takeIf { n -> n >= 0 } ?: break
                        synchronized(output) { output.append(buffer, 0, minOf(n, OUTPUT_LIMIT - output.length)) }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val ended = try {
            process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        if (!ended) process.waitFor(5, TimeUnit.SECONDS)
        reader.join(1000)
        if (!ended || process.exitValue() != 0) throw IOException("$failure: ${synchronized(output) { output.toString() }.trim()}")
    }

    private const val OUTPUT_LIMIT = 4000

    private fun fileAttributes(dir: Path): Array<FileAttribute<*>> =
        if (posix(dir)) arrayOf(PosixFilePermissions.asFileAttribute(FILE)) else emptyArray()
}
