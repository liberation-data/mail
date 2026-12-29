package org.liberationdata.mail.store

import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Message HTML and attachment files on disk, beside the database in its owner-only directory: `bodies/` (each HTML
 * body gzipped), `files/` (attachments as Gmail gives them) and `pictures/` (senders' logos, made safe, and their pictures from the web). A file's name is a hash of its node id, never anything
 * from the mail, so no name a sender chose becomes a path. A file's thumbnail ([Thumbs]) sits beside it, its name and
 * `.thumb.jpg`. Directories are 0700 and files 0600 ([OwnerOnly]); a file is written to a
 * temp name and moved into place, so a reader never sees half of one. Paths kept in the graph are relative to [root].
 *
 * A file is put in its place and recorded in the store with nothing else written between ([MailStore.alone]), so none is
 * there that the store doesn't know, but for one a crash left, or whose message no longer has it (#600) ([FileSweep]). What takes long, writing the bytes and
 * drawing a thumbnail, is done before, under the temp name: [staging].
 */
class ContentFiles(val root: Path) {
    init {
        for (d in listOf(root, root.resolve(BODIES), root.resolve(FILES))) dir(d)
    }

    /** Files being written, under their temp names: never taken for left over. */
    private val writing: MutableSet<Path> = ConcurrentHashMap.newKeySet()

    /** Files for the store, written whole under temp names until [keep]; those not kept go when it is closed. */
    inner class Staging : AutoCloseable {
        private val waiting = LinkedHashMap<String, Path>()

        fun html(messageId: String, html: String): String = stage(htmlPath(messageId), gzipped(html))
        fun file(attachmentId: String, bytes: ByteArray): String = stage(filePath(attachmentId)) { it.write(bytes) }
        fun thumb(attachmentId: String, jpeg: ByteArray): String = stage(thumbPath(attachmentId)) { it.write(jpeg) }

        private fun stage(rel: String, body: (OutputStream) -> Unit): String {
            waiting.put(rel, temp(rel, body))?.let(::drop)
            return rel
        }

        /** Where the file for [rel] is until it is kept. */
        fun path(rel: String): Path? = waiting[rel]

        /**
         * Puts each file in its place, then runs [record], which tells the store of them; when either fails, none of them
         * stays. Call in [MailStore.alone], for files the store doesn't know yet.
         */
        fun keep(record: () -> Unit) {
            val placed = mutableListOf<String>()
            try {
                for ((rel, tmp) in waiting) {
                    place(tmp, rel)
                    placed += rel
                }
                record()
            } catch (e: Throwable) {
                for (rel in placed) runCatching { delete(listOf(rel)) }
                throw e
            }
        }

        override fun close() = waiting.values.forEach(::drop)
    }

    fun staging() = Staging()

    fun saveHtml(messageId: String, html: String): String = write(htmlPath(messageId), gzipped(html))

    private fun gzipped(html: String): (OutputStream) -> Unit = { out -> GZIPOutputStream(out).use { it.write(html.toByteArray(Charsets.UTF_8)) } }

    private fun htmlPath(messageId: String) = "$BODIES/${name(messageId)}.html.gz"
    private fun filePath(attachmentId: String) = "$FILES/${name(attachmentId)}"
    private fun thumbPath(attachmentId: String) = "$FILES/${name(attachmentId)}.thumb.jpg"
    /** Where [savePicture] puts a picture. */
    fun picturePath(account: String, domain: String) = "$PICTURES/${name("$account|$domain")}.svg"

    fun html(rel: String): String? {
        val p = resolve(rel) ?: return null
        if (!Files.exists(p)) return null
        return GZIPInputStream(Files.newInputStream(p)).use { String(it.readAllBytes(), Charsets.UTF_8) }
    }

    fun saveFile(attachmentId: String, bytes: ByteArray): String = write(filePath(attachmentId)) { it.write(bytes) }

    /** A thumbnail (JPEG) for an attachment, beside its file: written as files are. */
    fun saveThumb(attachmentId: String, jpeg: ByteArray): String = write(thumbPath(attachmentId)) { it.write(jpeg) }

    /**
     * A sender picture ([PictureNode]): an SVG already made safe, named by a hash of its account and domain, so each
     * account's is its own and goes with it.
     */
    fun savePicture(account: String, domain: String, svg: ByteArray): String = write(picturePath(account, domain)) { it.write(svg) }

    /** Where [saveWebPicture] puts a picture. */
    fun webPicturePath(id: String) = "$PICTURES/${name(id)}.jpg"

    /** A sender's picture from the web ([WebPictureNode], by its id), drawn again by Mail as a JPEG. */
    fun saveWebPicture(id: String, jpeg: ByteArray): String = write(webPicturePath(id)) { it.write(jpeg) }

    /** Deletes kept files, by the paths the store gave (an account signed out). A path outside [root] is left. */
    fun delete(rels: Collection<String>) {
        for (rel in rels) resolve(rel)?.let(Files::deleteIfExists)
    }

    /** The same, where one that can't be deleted keeps none of the others: how many are left, for [FileSweep] after the next start. */
    fun deleteEach(rels: Collection<String>): Int = rels.count { runCatching { delete(listOf(it)) }.isFailure }

    /** The file at [rel], or null when it is gone (or [rel] points outside [root]). */
    fun file(rel: String): Path? = resolve(rel)?.takeIf { Files.isRegularFile(it) }

    private fun resolve(rel: String): Path? {
        val p = root.resolve(rel).normalize()
        return p.takeIf { it.startsWith(root.normalize()) }
    }

    private fun write(rel: String, body: (OutputStream) -> Unit): String {
        val tmp = temp(rel, body)
        try {
            place(tmp, rel)
        } finally {
            drop(tmp)
        }
        return rel
    }

    /** [body] written whole under a temp name, in the folder [rel] goes in. */
    private fun temp(rel: String, body: (OutputStream) -> Unit): Path {
        val folder = resolve(rel)!!.parent
        dir(folder)
        val tmp = OwnerOnly.tempFile(folder, TEMP, "")
        writing.add(tmp)
        try {
            Files.newOutputStream(tmp).use(body)
            return tmp
        } catch (e: Throwable) {
            drop(tmp)
            throw e
        }
    }

    private fun place(tmp: Path, rel: String) {
        Files.move(tmp, resolve(rel)!!, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun drop(tmp: Path) {
        runCatching { Files.deleteIfExists(tmp) }
        writing.remove(tmp)
    }

    /** Whether [tmp] is a file this service is writing now. */
    internal fun isWriting(tmp: Path) = tmp in writing

    private fun dir(d: Path) = OwnerOnly.dir(d)

    /** Two levels by hash (`ab/abcdef…`), so no directory holds tens of thousands of files. */
    private fun name(id: String): String {
        val hex = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        return "${hex.take(2)}/$hex"
    }

    companion object {
        internal const val TEMP = ".tmp-"
        const val BODIES = "bodies"
        const val FILES = "files"
        const val PICTURES = "pictures"
        /** Files to send ([OutgoingFiles]), named by their ids. */
        const val OUTGOING = "outgoing"
    }
}
