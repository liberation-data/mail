package org.liberationdata.mail.store

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration

/**
 * Removes received mail's files that the store doesn't know: what a crash, or a disk that failed, left in `bodies/`,
 * `files/` and `pictures/`, and files no longer in their message ([MailStore.saveContent]). Run a while after the start, and on signing out ([org.liberationdata.mail.accounts.Accounts]).
 *
 * It may remove only what Mail can fetch again: those three folders hold received messages' HTML, attachments and
 * thumbnails ([ContentFiles]), and senders' logos. What a person made is elsewhere and never looked at: a draft's and an
 * unsent message's files are in `outgoing/` under names of their own ([OutgoingFiles]; a forwarded one is a second name for
 * the same bytes, which stay), their words are in the database, as are the records of both. Of the three, only files
 * named as [ContentFiles] names them are touched, never a link, nor anything in a folder that is one.
 *
 * None in use is taken for left over: a file is put in its place and recorded inside one [MailStore.alone], so the files are
 * listed first, then the lock is taken once (what was being recorded is), and only then the store is read. One put there
 * since has another identity or time, looked at again inside the lock before it goes. And none under [AGE] old goes, for
 * another Mail on the same store (`mail-service bodies`), which this lock doesn't hold. Any other database in the
 * folder might be a store with files here: then nothing is removed. Nor when there are more than [MOST] the store doesn't
 * know and it knows fewer than that: it isn't the store they were kept by (lost and made anew, or put back from long ago), and
 * the one that was may come back, its mail then without them. Those of an account signed out of go all the same, by name.
 */
class FileSweep(private val store: MailStore, private val files: ContentFiles, private val clock: () -> Long = System::currentTimeMillis) {
    private class Found(val rel: String, val path: Path, val key: Any?, val at: Long)

    /** Why nothing was removed, when [run] gave null. */
    var why: String? = null
        private set

    /**
     * Gives how many files went; null when they may be another store's, and nothing was removed ([why]). Only another
     * database keeps those [signedOut] of (paths), or any with [however] many, when no account is left.
     */
    fun run(signedOut: Set<String> = emptySet(), however: Boolean = false): Int? {
        if (anotherStore()) return null.also { why = "another database is in Mail's folder" }
        val before = clock() - AGE.toMillis()
        val old = listed().filter { it.at < before }
        if (old.isEmpty()) return 0
        store.alone { }
        val known = store.contentPaths()
        var unknown = old.filter { it.rel !in known }
        val others = unknown.count { it.rel !in signedOut }
        if (!however && others > MOST && others > known.size) {
            why = "the store knows ${known.size} and not $others others, so it may not be theirs"
            unknown = unknown.filter { it.rel in signedOut }
            if (unknown.isEmpty()) return null
        }
        var gone = 0
        for (some in unknown.chunked(100)) store.alone {
            for (f in some) if (unchanged(f) && runCatching { Files.deleteIfExists(f.path) }.getOrDefault(false)) gone++
        }
        return gone
    }

    private fun listed(): List<Found> {
        val found = mutableListOf<Found>()
        for ((folder, name) in NAMES) {
            val top = files.root.resolve(folder)
            for (sub in entries(top)) {
                val two = sub.fileName.toString()
                if (!TWO.matches(two)) continue
                for (f in entries(sub)) {
                    val n = f.fileName.toString()
                    if (n.startsWith(ContentFiles.TEMP)) {
                        if (files.isWriting(f)) continue
                    } else if (!name.matches(n) || !n.startsWith(two)) continue
                    val a = attributes(f) ?: continue
                    found += Found("$folder/$two/$n", f, a.fileKey(), a.lastModifiedTime().toMillis())
                }
            }
        }
        return found
    }

    private fun unchanged(f: Found): Boolean = !files.isWriting(f.path) && attributes(f.path)?.let { it.fileKey() == f.key && it.lastModifiedTime().toMillis() == f.at } == true

    /** A plain file's; null for anything else, a link included, and for one gone. */
    private fun attributes(f: Path): BasicFileAttributes? =
        runCatching { Files.readAttributes(f, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()?.takeIf { it.isRegularFile }

    private fun entries(dir: Path): List<Path> =
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) emptyList() else Files.newDirectoryStream(dir).use { it.toList() }

    /**
     * Only a database's own file is opened to look, never SQLite's beside it (`-wal`, `-shm`, `-journal`), which start with
     * no database's header anyway. On Linux and macOS SQLite's locks are POSIX ones, the process's own on each file, and
     * closing any descriptor of a file drops them all: a look at the store's `-shm` took away the service's hold on it,
     * and another program opening the store (Drivine Studio, #297) then found it unheld, cut it short and rebuilt it,
     * while the service still had it mapped: a SIGBUS, and the service gone. Nor is the store opened, nor the index, nor
     * the AI's passages ([PASSAGES]), nor their `-shm`, under another name: by its identity on the disk (a second link, or `Mail.db` on a Mac's folder,
     * which ignores case, for a store opened as `mail.db`), as a close of any of them drops those locks just the same.
     * Their identity is taken at each look, through links. On Windows there is none (fileKey null), and no need: SQLite's
     * locks there are the handle's own, which a close of another handle leaves, so a second name is only looked into.
     *
     * Nor the service's own lock beside the store ([StoreLock], #642), which a close here would let go of in the same way; on
     * Windows, where a locked file can't be read, it would be taken for another database.
     */
    private fun anotherStore(): Boolean {
        val lock = StoreLock.fileFor(store.path)
        val ours = setOf(store.path.fileName.toString(), SEARCH, PASSAGES, lock.fileName.toString())
        val held = (listOf(store.path, files.root.resolve(SEARCH), files.root.resolve(PASSAGES)).flatMap { db -> listOf(db, db.resolveSibling("${db.fileName}-shm")) } + listOf(lock))
            .mapNotNull { runCatching { Files.readAttributes(it, BasicFileAttributes::class.java).fileKey() }.getOrNull() }.toSet()
        return Files.newDirectoryStream(files.root).use { all ->
            all.any { f ->
                f.fileName.toString().let { n -> n !in ours && SIDE.none(n::endsWith) } &&
                    runCatching { Files.readAttributes(f, BasicFileAttributes::class.java) }.getOrNull()?.let { it.isRegularFile && it.fileKey() !in held } == true &&
                    runCatching { Files.newInputStream(f).use { it.readNBytes(SQLITE.size) }.contentEquals(SQLITE) }.getOrDefault(true)
            }
        }
    }

    companion object {
        /** None younger goes: far longer than from a file's writing to its record. */
        val AGE: Duration = Duration.ofMinutes(10)

        /** More than a crash leaves. */
        const val MOST = 100

        /** The search index, beside the store. */
        private const val SEARCH = "search.db"
        /** The AI's passages, beside the store: [org.liberationdata.mail.ai.Passages.FILE]. */
        internal const val PASSAGES = "passages.db"
        private val SQLITE = "SQLite format 3\u0000".toByteArray()
        /** SQLite's files beside a database: its log, the log's index (shared memory, mapped), its rollback journal. */
        private val SIDE = listOf("-wal", "-shm", "-journal")
        private val TWO = Regex("[0-9a-f]{2}")
        private val NAMES = mapOf(
            ContentFiles.BODIES to Regex("[0-9a-f]{64}\\.html\\.gz"),
            ContentFiles.FILES to Regex("[0-9a-f]{64}(\\.thumb\\.jpg)?"),
            ContentFiles.PICTURES to Regex("[0-9a-f]{64}\\.(svg|jpg)"),
        )
    }
}
