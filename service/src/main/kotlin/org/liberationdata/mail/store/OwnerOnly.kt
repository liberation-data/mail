package org.liberationdata.mail.store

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

/**
 * Directories and files only their owner may read: the store, its bodies and files, the accounts, the token, the
 * secrets file. Directories are 0700 and files 0600 where the file system has POSIX permissions (Linux, macOS).
 *
 * Where it has none (Windows' NTFS) asking for POSIX ones throws (UnsupportedOperationException), and the service would
 * not start. There a directory gets an access list instead ([ownerOnly]): its owner may do everything, nobody else
 * anything, and each file and directory made in it inherits that. Mail's are in the user's own profile
 * (C:\Users\<name>) unless MAIL_DB says otherwise, and a folder outside it (at the top of a drive, say) would otherwise
 * let every signed-in user read what is in it. A file system with neither (FAT) has them made as they are.
 */
object OwnerOnly {
    private val DIR = PosixFilePermissions.fromString("rwx------")
    private val FILE = PosixFilePermissions.fromString("rw-------")

    /** Whether [p]'s file system has POSIX permissions. */
    fun posix(p: Path): Boolean = "posix" in p.fileSystem.supportedFileAttributeViews()

    /** Makes [dir] (and its parents) if missing, and makes it owner-only: 0700, or [ownerOnly] where there are access lists. */
    fun dir(dir: Path) {
        if (!posix(dir)) {
            Files.createDirectories(dir)
            if (Files.getFileStore(dir).supportsFileAttributeView(AclFileAttributeView::class.java)) {
                val view = Files.getFileAttributeView(dir, AclFileAttributeView::class.java)
                view.acl = ownerOnly(view.owner)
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

    private fun fileAttributes(dir: Path): Array<FileAttribute<*>> =
        if (posix(dir)) arrayOf(PosixFilePermissions.asFileAttribute(FILE)) else emptyArray()
}
