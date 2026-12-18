package org.liberationdata.mail.store

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions

/**
 * Directories and files only their owner may read: the store, its bodies and files, the accounts, the token, the
 * secrets file. Directories are 0700 and files 0600 where the file system has POSIX permissions (Linux, macOS).
 *
 * Where it has none (Windows' NTFS) they are made as they are, with no permissions given: asking for POSIX ones there
 * throws (UnsupportedOperationException), and the service would not start. There a new file takes the access list of
 * the directory it is made in, and Mail's are in the user's own profile (C:\Users\<name>), which only that user (and
 * the system and its administrators) may open.
 */
object OwnerOnly {
    private val DIR = PosixFilePermissions.fromString("rwx------")
    private val FILE = PosixFilePermissions.fromString("rw-------")

    /** Whether [p]'s file system has POSIX permissions. */
    fun posix(p: Path): Boolean = "posix" in p.fileSystem.supportedFileAttributeViews()

    /** Makes [dir] (and its parents) if missing, and makes it owner-only (0700) where there are POSIX permissions. */
    fun dir(dir: Path) {
        if (!posix(dir)) {
            Files.createDirectories(dir)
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

    private fun fileAttributes(dir: Path): Array<FileAttribute<*>> =
        if (posix(dir)) arrayOf(PosixFilePermissions.asFileAttribute(FILE)) else emptyArray()
}
