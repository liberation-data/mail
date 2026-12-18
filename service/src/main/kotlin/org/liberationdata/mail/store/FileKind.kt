package org.liberationdata.mail.store

import java.util.Locale

/**
 * What a file is, decided here once from its MIME type and name: the app shows each kind as the service says (a
 * picture, a PDF's pages, text as text, or a file to save or open), and Quick Look's pages are only a PDF's. Sent as
 * [json] with each of a thread's files.
 *
 * A photo is a picture the window shows (Chromium: JPEG, PNG, GIF, WebP, AVIF, BMP, ICO); whether the service can
 * also draw its thumbnail is [drawable], a narrower question: AVIF and ICO are photos, shown as themselves, that no
 * reader here is handed. HEIC/HEIF, TIFF and SVG are files: the window doesn't show them (or, SVG, mustn't).
 *
 * The type is read trimmed, lower case and without its parameters (`; name=…`); when it says nothing (none, or
 * `application/octet-stream`) the name's ending decides. Text is plain text only, never HTML.
 */
enum class FileKind(val json: String) {
    PHOTO("photo"), PDF("pdf"), TEXT("text"), FILE("file");

    companion object {
        /** The pictures Java reads (javax.imageio with TwelveMonkeys' WebP and JPEG readers): what is drawn. */
        private val READ = setOf(
            "image/jpeg", "image/jpg", "image/pjpeg", "image/png", "image/gif", "image/webp", "image/bmp", "image/x-ms-bmp",
        )
        private val READ_ENDINGS = setOf("jpg", "jpeg", "jfif", "png", "gif", "webp", "bmp")
        /** The pictures the window shows: those, and some no reader here takes. */
        private val PICTURES = READ + setOf("image/avif", "image/x-icon", "image/vnd.microsoft.icon")
        private val PICTURE_ENDINGS = READ_ENDINGS + setOf("avif", "ico")
        /** Shown as text, whatever the name. */
        private val TEXTS = setOf("text/plain", "text/csv", "text/markdown", "text/calendar")
        /** Shown as text by name, whatever the type (unless it is HTML). */
        private val TEXT_ENDINGS = setOf("txt", "text", "log", "csv", "tsv", "md", "markdown", "json", "xml", "yml", "yaml", "ics", "vcf")

        private fun ending(name: String?): String {
            val n = name.orEmpty()
            return if ('.' in n) n.substringAfterLast('.').lowercase(Locale.ROOT) else ""
        }

        /** A type as it is read: trimmed, lower case, no parameters (what the content endpoint checks and sends). */
        fun type(mimeType: String?): String = mimeType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)

        private fun loose(type: String) = type == "" || type == "application/octet-stream"

        fun of(mimeType: String?, name: String?): FileKind {
            val type = type(mimeType)
            val ending = ending(name)
            val loose = loose(type)
            return when {
                type == "application/pdf" || (loose && ending == "pdf") -> PDF
                type in PICTURES || (loose && ending in PICTURE_ENDINGS) -> PHOTO
                type == "text/html" -> FILE
                type in TEXTS || ending in TEXT_ENDINGS -> TEXT
                else -> FILE
            }
        }

        /**
         * Whether [Thumbnailer] tries a thumbnail at all (it may still not draw: too big, or won't decode): a PDF, or a
         * photo of a kind Java reads. Nothing else is ever handed to a reader.
         */
        fun drawable(mimeType: String?, name: String?): Boolean = when (of(mimeType, name)) {
            PDF -> true
            PHOTO -> type(mimeType).let { it in READ || (loose(it) && ending(name) in READ_ENDINGS) }
            TEXT, FILE -> false
        }
    }
}
