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

        /** A type that says nothing: just bytes. */
        const val BYTES = "application/octet-stream"

        /** The types of a file to send, by its name's ending, where its content doesn't say. Any other: [BYTES]. */
        private val TYPES = mapOf(
            "txt" to "text/plain", "text" to "text/plain", "log" to "text/plain", "csv" to "text/csv", "tsv" to "text/tab-separated-values",
            "md" to "text/markdown", "markdown" to "text/markdown", "htm" to "text/html", "html" to "text/html", "ics" to "text/calendar", "vcf" to "text/vcard",
            "json" to "application/json", "xml" to "application/xml", "eml" to "message/rfc822", "rtf" to "application/rtf",
            "doc" to "application/msword", "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "xls" to "application/vnd.ms-excel", "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "ppt" to "application/vnd.ms-powerpoint", "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "odt" to "application/vnd.oasis.opendocument.text", "ods" to "application/vnd.oasis.opendocument.spreadsheet", "odp" to "application/vnd.oasis.opendocument.presentation",
            "zip" to "application/zip", "gz" to "application/gzip", "epub" to "application/epub+zip", "svg" to "image/svg+xml", "heic" to "image/heic", "tif" to "image/tiff", "tiff" to "image/tiff",
            "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "wav" to "audio/wav", "mp4" to "video/mp4", "mov" to "video/quicktime",
        )

        /** How much of a file's start [typeOf] looks at. */
        const val HEAD = 1024

        /**
         * The type of a file to send: by its content ([head], its first [HEAD] bytes) for the pictures and PDFs Mail
         * shows, whatever its name; else by its name's ending. One named as such a picture or PDF whose content isn't is [BYTES].
         */
        fun typeOf(name: String, head: ByteArray): String {
            val start = String(head, Charsets.ISO_8859_1)
            val ending = ending(name)
            return when {
                start.startsWith("%PDF-") || (ending == "pdf" && "%PDF-" in start) -> "application/pdf"
                start.startsWith("\u00ff\u00d8\u00ff") -> "image/jpeg"
                start.startsWith("\u0089PNG\r\n\u001a\n") -> "image/png"
                start.startsWith("GIF87a") || start.startsWith("GIF89a") -> "image/gif"
                start.startsWith("RIFF") && start.startsWith("WEBP", 8) -> "image/webp"
                start.startsWith("ftypavif", 4) || start.startsWith("ftypavis", 4) -> "image/avif"
                // Too short a mark to go by alone.
                ending == "bmp" && start.startsWith("BM") -> "image/bmp"
                ending == "ico" && start.startsWith("\u0000\u0000\u0001\u0000") -> "image/vnd.microsoft.icon"
                else -> TYPES[ending] ?: BYTES
            }
        }

        private fun ending(name: String?): String {
            val n = name.orEmpty()
            return if ('.' in n) n.substringAfterLast('.').lowercase(Locale.ROOT) else ""
        }

        /** A type as it is read: trimmed, lower case, no parameters (what the content endpoint checks and sends). */
        fun type(mimeType: String?): String = mimeType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)

        private fun loose(type: String) = type == "" || type == BYTES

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
