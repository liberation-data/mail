package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.OutgoingFile
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.megabytes
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A file that can't be kept to send, in words to show; [status] is the HTTP status that says the same. */
class FileRefusedException(val status: Int, message: String) : RuntimeException(message)

/**
 * The files to send (#137): each kept whole in `outgoing/` beside the store (an owner-only folder, [OwnerOnly]) under an
 * id made here, and recorded as an [OutgoingFileNode]. Its name never becomes a path, and no path is taken from or given
 * to the page: an id that isn't one made here names nothing. What isn't named by a draft or a message still to go is
 * removed by [sweep], a day after it was first found so. Nothing of a name or a content is ever logged.
 */
class OutgoingFiles(
    private val store: MailStore,
    /** The store's folder ([ContentFiles.root]). */
    root: Path,
    /** The most one file may be. */
    val oneFile: Long = ONE_FILE,
    private val freeSpace: (Path) -> Long = { Files.getFileStore(it).usableSpace },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dir = root.resolve(ContentFiles.OUTGOING)

    /** Files on the disk whose record isn't kept yet: never taken for left over. */
    private val making: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        OwnerOnly.dir(dir)
        // Uploads a stop cut short: only the service that has the store writes here, and it is only starting.
        runCatching { Files.newDirectoryStream(dir, "$TEMP*").use { for (f in it) Files.deleteIfExists(f) } }
    }

    /**
     * Keeps [body] as a file named [name], read to its end and written as it comes: whole, or not at all. [length]: its
     * size, if it was said. Throws [FileRefusedException] when it is too big or the disk has too little room, and
     * whatever reading [body] throws.
     */
    fun keep(name: String, body: InputStream, length: Long? = null): OutgoingFileNode {
        if (length != null && length > oneFile) throw tooBig()
        if (freeSpace(dir) - (length ?: 0) < FREE_FLOOR) throw noRoom()
        val tmp = onDisk { OwnerOnly.tempFile(dir, TEMP, "") }
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            var size = 0L
            onDisk { Files.newOutputStream(tmp) }.use { to ->
                val buffer = ByteArray(BUFFER)
                var checked = 0L
                while (true) {
                    val n = body.read(buffer)
                    if (n < 0) break
                    size += n
                    if (size > oneFile) throw tooBig()
                    // Its size wasn't said, or other things fill the disk meanwhile.
                    if (size - checked > ROOM_EVERY) {
                        checked = size
                        if (freeSpace(dir) < FREE_FLOOR) throw noRoom()
                    }
                    hash.update(buffer, 0, n)
                    onDisk { to.write(buffer, 0, n) }
                }
            }
            if (length != null && size != length) throw IOException("the upload stopped before its end")
            return record(name, size, hash) { onDisk { Files.move(tmp, it, StandardCopyOption.ATOMIC_MOVE) } }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /**
     * Keeps the received file at [from] (in `files/`) to send on, as [name]. Not copied where the disk allows: a second
     * name (a hard link) for the same bytes, which go once neither is kept. Safe, as a kept file is never written to
     * again, only replaced whole ([ContentFiles]). Where there are no such links, a copy.
     */
    fun keepReceived(name: String, from: Path): OutgoingFileNode {
        val size = Files.size(from)
        if (size > oneFile) throw tooBig()
        val hash = MessageDigest.getInstance("SHA-256")
        read(from) { buffer, n -> hash.update(buffer, 0, n) }
        return record(name, size, hash) { to ->
            try {
                Files.createLink(to, from)
            } catch (_: Exception) {
                if (freeSpace(dir) - size < FREE_FLOOR) throw noRoom()
                val tmp = onDisk { OwnerOnly.tempFile(dir, TEMP, "") }
                try {
                    onDisk { Files.copy(from, tmp, StandardCopyOption.REPLACE_EXISTING) }
                    onDisk { Files.move(tmp, to, StandardCopyOption.ATOMIC_MOVE) }
                } finally {
                    Files.deleteIfExists(tmp)
                }
            }
        }
    }

    /** A new file, put in place by [put] and then recorded; neither stays without the other. */
    private fun record(name: String, size: Long, hash: MessageDigest, put: (Path) -> Unit): OutgoingFileNode {
        val id = UUID.randomUUID().toString()
        val to = dir.resolve(id)
        making += id
        try {
            put(to)
            val safe = safeName(name)
            val type = FileKind.typeOf(safe, Files.newInputStream(to).use { it.readNBytes(FileKind.HEAD) })
            val node = OutgoingFileNode(
                id = id, name = safe, type = type, charset = if (type.startsWith("text/") && utf8(to)) "UTF-8" else null,
                size = size, sha256 = hash.digest().joinToString("") { "%02x".format(it) }, at = clock(),
            )
            store.saveOutgoing(node)
            return node
        } catch (e: Throwable) {
            runCatching { Files.deleteIfExists(to) }
            throw e
        } finally {
            making -= id
        }
    }

    /** The file [id] and where it is; null when none is kept under it, its bytes included. */
    fun file(id: String): Pair<OutgoingFileNode, Path>? {
        val node = kept(listOf(id)).firstOrNull() ?: return null
        val path = path(id)?.takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) } ?: return null
        return node to path
    }

    /** Those of [ids] that are kept, in their order. */
    fun kept(ids: List<String>): List<OutgoingFileNode> {
        val found = store.outgoing(ids.filter(ID::matches)).associateBy { it.id }
        return ids.mapNotNull(found::get)
    }

    /**
     * [ids] to send, in order, each read through and found as it was attached. Throws [SendRefusedException], naming
     * the file, when one is gone or changed: nothing is sent without it.
     */
    fun forSending(ids: List<String>): List<OutgoingFile> {
        if (ids.isEmpty()) return emptyList()
        val found = kept(ids).associateBy { it.id }
        return ids.map { id ->
            val f = found[id] ?: throw SendRefusedException("A file on this message isn't on this computer any more, so nothing was sent. Remove it and attach it again.")
            val file = OutgoingFile(f.name, f.type, f.charset, f.size, f.sha256, dir.resolve(id))
            if (!asAttached(file)) throw SendRefusedException(file.gone)
            file
        }
    }

    private fun asAttached(f: OutgoingFile): Boolean = try {
        val hash = MessageDigest.getInstance("SHA-256")
        Files.isRegularFile(f.path, LinkOption.NOFOLLOW_LINKS) && Files.size(f.path) == f.size && run {
            read(f.path) { buffer, n -> hash.update(buffer, 0, n) }
            hash.digest().joinToString("") { "%02x".format(it) } == f.sha256
        }
    } catch (_: IOException) {
        false
    }

    /**
     * Removes the files nothing names ([MailStore.sweepOutgoing]), [GRACE] after they were first found so: an undone
     * Discard, or a window not saved yet, still has its own. Those on the disk with no record (a stop between the two) go
     * once as old. Run at start and daily; gives how many went.
     */
    fun sweep(): Int {
        val now = clock()
        val before = now - GRACE.toMillis()
        val was = store.outgoing(onDiskIds()).mapTo(HashSet()) { it.id }
        val keeps = store.sweepOutgoing(now, before)
        var gone = 0
        for (id in onDiskIds()) {
            if (id in keeps || id in making) continue
            val path = dir.resolve(id)
            // Recorded until now, its day is over; never recorded, it is told by its age, and by the record again, as it may be new.
            val old = id in was || (store.outgoing(listOf(id)).isEmpty() && runCatching { Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() }.getOrDefault(now) < before)
            if (old && runCatching { Files.deleteIfExists(path) }.getOrDefault(false)) gone++
        }
        return gone
    }

    private fun onDiskIds(): List<String> = Files.newDirectoryStream(dir).use { all -> all.map { it.fileName.toString() }.filter(ID::matches) }

    private fun path(id: String): Path? = if (ID.matches(id)) dir.resolve(id) else null

    private fun tooBig() = FileRefusedException(413, "This file is over ${megabytes(oneFile).replace(".0 ", " ")}, more than Mail can attach. Send a link to it instead.")

    private fun noRoom() = FileRefusedException(507, "This computer's disk has too little room to keep this file. Make some room, then attach it again.")

    /** [block], which writes to the disk, its failure said as that. */
    private fun <T> onDisk(block: () -> T): T = try {
        block()
    } catch (_: IOException) {
        throw FileRefusedException(507, "Mail couldn't keep this file on this computer. Check that its disk has room, then attach it again.")
    }

    private fun read(path: Path, each: (ByteArray, Int) -> Unit) = Files.newInputStream(path).use {
        val buffer = ByteArray(BUFFER)
        while (true) {
            val n = it.read(buffer)
            if (n < 0) break
            each(buffer, n)
        }
    }

    /** Whether the whole file is text in UTF-8. */
    private fun utf8(path: Path): Boolean = try {
        Files.newBufferedReader(path).use {
            val buffer = CharArray(BUFFER)
            var text = true
            while (text) {
                val n = it.read(buffer)
                if (n < 0) break
                for (i in 0 until n) if (buffer[i] == '\u0000') text = false
            }
            text
        }
    } catch (_: CharacterCodingException) {
        false
    }

    companion object {
        /** More than any of the mail services take, whole; enough that the account's own limit is what is met first. */
        const val ONE_FILE = 100L * 1024 * 1024

        /** Left free on the disk, for the store and everything else on it. */
        const val FREE_FLOOR = 1024L * 1024 * 1024

        /** How long a file nothing names stays. */
        val GRACE: Duration = Duration.ofDays(1)

        /** An id, as made here: nothing else is ever joined to the folder. */
        val ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

        private const val TEMP = ".tmp-"
        private const val BUFFER = 64 * 1024
        private const val ROOM_EVERY = 16L * 1024 * 1024
        private const val NAME_MOST = 255

        /** Where the file [id] is, relative to the store's folder, as [ContentFiles.delete] takes it. */
        fun pathOf(id: String): String = "${ContentFiles.OUTGOING}/$id"

        /** Characters that aren't seen or turn the text around (`exe.gpj` shown as `jpg.exe`); not the joiner emoji are made with. */
        private val UNSEEN = Regex("[\\p{Cntrl}\\u0080-\\u009f\\u061c\\u200b\\u200e\\u200f\\u2028-\\u202e\\u2060-\\u2069\\ufeff]")

        /**
         * [given] as a name that is safe in a header and to show: its last part (no folders), on one line, without
         * characters that hide what it is, at most [NAME_MOST] long with its ending kept; "file" when nothing is left.
         */
        fun safeName(given: String): String {
            val whole = StringBuilder()
            // Half a character (a lone surrogate) is none.
            for (cp in given.substringAfterLast('/').substringAfterLast('\\').codePoints()) if (cp !in 0xd800..0xdfff) whole.appendCodePoint(cp)
            val name = Normalizer.normalize(whole, Normalizer.Form.NFC).replace(Regex("\\s+"), " ").replace(UNSEEN, "").trim()
            if (name.all { it == '.' || it == ' ' }) return "file"
            if (name.length <= NAME_MOST) return name
            val ending = name.substringAfterLast('.', "").takeIf { it.length in 1..16 }?.let { ".$it" }.orEmpty()
            var cut = NAME_MOST - ending.length
            if (name[cut - 1].isHighSurrogate()) cut--
            return name.take(cut) + ending
        }
    }
}
