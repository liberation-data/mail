package org.liberationdata.mail.store

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Message HTML and attachment files on disk, beside the database in its owner-only directory: `bodies/` (each HTML
 * body gzipped) and `files/` (attachments as Gmail gives them) and `pictures/` (senders' logos, made safe). A file's name is a hash of its node id, never anything
 * from the mail, so no name a sender chose becomes a path. A file's thumbnail ([Thumbs]) sits beside it, its name and
 * `.thumb.jpg`. Directories are 0700 and files 0600; a file is written to a
 * temp name and moved into place, so a reader never sees half of one. Paths kept in the graph are relative to [root].
 */
class ContentFiles(val root: Path) {
    private val dirPerms = PosixFilePermissions.fromString("rwx------")
    private val filePerms = PosixFilePermissions.fromString("rw-------")

    init {
        for (d in listOf(root, root.resolve(BODIES), root.resolve(FILES))) dir(d)
    }

    fun saveHtml(messageId: String, html: String): String {
        val rel = "$BODIES/${name(messageId)}.html.gz"
        write(rel) { out -> GZIPOutputStream(out).use { it.write(html.toByteArray(Charsets.UTF_8)) } }
        return rel
    }

    fun html(rel: String): String? {
        val p = resolve(rel) ?: return null
        if (!Files.exists(p)) return null
        return GZIPInputStream(Files.newInputStream(p)).use { String(it.readAllBytes(), Charsets.UTF_8) }
    }

    fun saveFile(attachmentId: String, bytes: ByteArray): String {
        val rel = "$FILES/${name(attachmentId)}"
        write(rel) { it.write(bytes) }
        return rel
    }

    /** A thumbnail (JPEG) for an attachment, beside its file: written as files are. */
    fun saveThumb(attachmentId: String, jpeg: ByteArray): String {
        val rel = "$FILES/${name(attachmentId)}.thumb.jpg"
        write(rel) { it.write(jpeg) }
        return rel
    }

    /**
     * A sender picture ([PictureNode]): an SVG already made safe, named by a hash of its account and domain, so each
     * account's is its own and goes with it.
     */
    fun savePicture(account: String, domain: String, svg: ByteArray): String {
        val rel = "$PICTURES/${name("$account|$domain")}.svg"
        write(rel) { it.write(svg) }
        return rel
    }

    /** Deletes kept files, by the paths the store gave (an account signed out). A path outside [root] is left. */
    fun delete(rels: Collection<String>) {
        for (rel in rels) resolve(rel)?.let(Files::deleteIfExists)
    }

    /** The file at [rel], or null when it is gone (or [rel] points outside [root]). */
    fun file(rel: String): Path? = resolve(rel)?.takeIf { Files.isRegularFile(it) }

    private fun resolve(rel: String): Path? {
        val p = root.resolve(rel).normalize()
        return p.takeIf { it.startsWith(root.normalize()) }
    }

    private fun write(rel: String, body: (java.io.OutputStream) -> Unit) {
        val target = resolve(rel)!!
        dir(target.parent)
        val tmp = Files.createTempFile(target.parent, ".tmp-", "", PosixFilePermissions.asFileAttribute(filePerms))
        try {
            Files.newOutputStream(tmp).use(body)
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun dir(d: Path) {
        if (!Files.isDirectory(d)) Files.createDirectories(d, PosixFilePermissions.asFileAttribute(dirPerms))
        Files.setPosixFilePermissions(d, dirPerms)
    }

    /** Two levels by hash (`ab/abcdef…`), so no directory holds tens of thousands of files. */
    private fun name(id: String): String {
        val hex = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        return "${hex.take(2)}/$hex"
    }

    companion object {
        const val BODIES = "bodies"
        const val FILES = "files"
        const val PICTURES = "pictures"
    }
}
