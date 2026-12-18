package org.liberationdata.mail.store

import java.io.IOException
import java.nio.file.FileSystem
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
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.nio.file.attribute.UserPrincipalLookupService
import java.util.concurrent.TimeUnit

/**
 * Directories and files only their owner may read: the store, its bodies and files, the accounts, the token, the
 * secrets file. Directories are 0700 and files 0600 where the file system has POSIX permissions (Linux, macOS).
 *
 * Where it has none (Windows' NTFS) asking for POSIX ones throws (UnsupportedOperationException), and the service would
 * not start. There a directory gets an access list instead ([ownerOnly]): the user the service runs as ([runningUser])
 * may do everything, nobody else anything, and each file and directory made in it inherits that. It is that user's, not
 * the folder's owner's: a folder made by Mail run as administrator is owned by the Administrators group, and a list for
 * its owner would shut the user out the next time Mail runs as them. Mail's are in the user's own profile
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
     * Makes [dir] (and its parents) if missing, and makes it owner-only: 0700, or [ownerOnly] for the user the service
     * runs as ([user], [runningUser]) where there are access lists. A list already that user's alone is left as it is (a
     * folder made in an owner-only one inherits that); any other, someone else's alone included, is replaced, the folder
     * is made the user's own where Windows lets it, and it is then [protect]ed from inheritance. Throws, saying why, if
     * the user can't be found or the list can't be replaced: the service then doesn't start, rather than keep mail in a
     * folder others may read or that it can't.
     */
    fun dir(dir: Path, protect: (Path) -> Unit = ::protectOnWindows, user: (FileSystem) -> UserPrincipal = ::runningUser) {
        if (!posix(dir)) {
            Files.createDirectories(dir)
            if (Files.getFileStore(dir).supportsFileAttributeView(AclFileAttributeView::class.java)) {
                val view = Files.getFileAttributeView(dir, AclFileAttributeView::class.java)
                val me = user(dir.fileSystem)
                // The JDK reads an inherited entry as it does one set here (it doesn't report INHERITED_ACE).
                if (view.acl != ownerOnly(me)) replace(dir, view, me, protect)
            }
            return
        }
        if (!Files.isDirectory(dir)) Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(DIR))
        Files.setPosixFilePermissions(dir, DIR)
    }

    /** Makes [dir]'s list (through [view]) [me]'s alone, [me] its owner where Windows lets it, and [protect]s it. */
    internal fun replace(dir: Path, view: AclFileAttributeView, me: UserPrincipal, protect: (Path) -> Unit) {
        try {
            view.acl = ownerOnly(me)
        } catch (e: IOException) {
            throw IOException(
                "Couldn't make $dir readable by ${me.name} alone (${e.message}). It may have been made by another user, or " +
                    "by Mail run as administrator: run Mail as administrator once, which makes it ${me.name}'s, or move it away.",
                e,
            )
        }
        // The list's done: that is what keeps others out. Owning it too lets the user change it later, but Windows lets
        // a user take a folder only with the right to (which the list just given includes), so a refusal is let be.
        try {
            view.owner = me
        } catch (refused: IOException) {
        } catch (unsupported: UnsupportedOperationException) {
        }
        protect(dir)
    }

    /**
     * The user this service runs as, on [fs] (Windows'): `USERDOMAIN\user.name`, else `user.name` alone. The JDK takes
     * user.name from Windows' GetUserNameW, the account of the process's own token, which running as administrator
     * doesn't change; USERDOMAIN is the account's domain (the computer's name for a local account, AzureAD for an
     * Azure AD one), so a domain user isn't taken for a local account of the same name. Both come as Unicode, which
     * a command's output (whoami's, say, in the console's code page) doesn't for a name like "José". The owner of a new
     * file isn't used either: one made by Mail run as administrator is owned by the Administrators group.
     *
     * Only a user will do, never a group (a name may be both), and with USERDOMAIN set only its account, never another
     * of the same name: throws, with the names tried, if no such user is found.
     * Looked up once on the default file system, as every store folder (one per message body's hash) asks.
     */
    fun runningUser(fs: FileSystem): UserPrincipal =
        if (fs == FileSystems.getDefault()) defaultUser.getOrThrow()
        else lookUpUser(fs.userPrincipalLookupService, System.getenv("USERDOMAIN"), System.getProperty("user.name"))

    private val defaultUser by lazy {
        runCatching { lookUpUser(FileSystems.getDefault().userPrincipalLookupService, System.getenv("USERDOMAIN"), System.getProperty("user.name")) }
    }

    /**
     * The user [domain]\[name], else [name]; a group, or none, is refused with the reason, as is an account [name]
     * alone finds that Windows doesn't name [domain]\[name] (a local one of the same name as a domain user, say).
     */
    internal fun lookUpUser(users: UserPrincipalLookupService, domain: String?, name: String?): UserPrincipal {
        if (name.isNullOrBlank()) throw IOException("Couldn't tell which user Mail runs as (no user.name), so can't keep its folders theirs alone")
        val names = listOfNotNull(domain?.takeIf { it.isNotBlank() }?.let { "$it\\$name" }, name)
        val why = mutableListOf<String>()
        for (n in names) {
            val found = try {
                users.lookupPrincipalByName(n)
            } catch (e: IOException) {
                why += "$n: ${e.message ?: e.javaClass.simpleName}"
                continue
            }
            if (found is GroupPrincipal) {
                why += "$n is a group"
                continue
            }
            if (n == name && names.size > 1 && !found.name.equals(names[0], ignoreCase = true)) {
                why += "$n is ${found.name}, not ${names[0]}"
                continue
            }
            return found
        }
        throw IOException("Couldn't find the user Mail runs as, so can't keep its folders theirs alone (${why.joinToString("; ")})")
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

    /** The access list of an owner-only directory: [owner] (the user) may do everything, in it and in all made in it; nobody else. */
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
