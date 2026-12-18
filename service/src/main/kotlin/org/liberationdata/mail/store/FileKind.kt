package org.liberationdata.mail.store

import java.util.Locale

/**
 * What a file is, decided here once from its MIME type and name: the app shows each kind as the service says (a
 * picture, a PDF's pages, text as text, or a file to save or open), [Thumbnailer] draws exactly the photos and PDFs,
 * and Quick Look's pages are only a PDF's. Sent as [json] with each of a thread's files.
 *
 * The type is read trimmed, lower case and without its parameters (`; name=…`); when it says nothing (none, or
 * `application/octet-stream`) the name's ending decides. HEIC/HEIF and SVG are files: nothing here draws them.
 * Text is plain text only, never HTML.
 */
enum class FileKind(val json: String) {
    PHOTO("photo"), PDF("pdf"), TEXT("text"), FILE("file");

    /** Whether a thumbnail is tried at all (it may still not draw: too big, or won't decode). */
    val drawable: Boolean get() = this == PHOTO || this == PDF

    companion object {
        /** The pictures Java reads (javax.imageio with TwelveMonkeys' WebP and JPEG readers). Not HEIC/HEIF: no reader. */
        private val PICTURES = setOf(
            "image/jpeg", "image/jpg", "image/pjpeg", "image/png", "image/gif", "image/webp", "image/bmp", "image/x-ms-bmp",
        )
        private val PICTURE_ENDINGS = setOf("jpg", "jpeg", "jfif", "png", "gif", "webp", "bmp")
        /** Shown as text, whatever the name. */
        private val TEXTS = setOf("text/plain", "text/csv", "text/markdown", "text/calendar")
        /** Shown as text by name, whatever the type (unless it is HTML). */
        private val TEXT_ENDINGS = setOf("txt", "text", "log", "csv", "tsv", "md", "markdown", "json", "xml", "yml", "yaml", "ics", "vcf")

        private fun ending(name: String?): String {
            val n = name.orEmpty()
            return if ('.' in n) n.substringAfterLast('.').lowercase(Locale.ROOT) else ""
        }

        /** A type as it is read: trimmed, lower case, no parameters. */
        private fun type(mimeType: String?): String = mimeType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)

        fun of(mimeType: String?, name: String?): FileKind {
            val type = type(mimeType)
            val ending = ending(name)
            val loose = type == "" || type == "application/octet-stream"
            return when {
                type == "application/pdf" || (loose && ending == "pdf") -> PDF
                type in PICTURES || (loose && ending in PICTURE_ENDINGS) -> PHOTO
                type == "text/html" -> FILE
                type in TEXTS || ending in TEXT_ENDINGS -> TEXT
                else -> FILE
            }
        }
    }
}
