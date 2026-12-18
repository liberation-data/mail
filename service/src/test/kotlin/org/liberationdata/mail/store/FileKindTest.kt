package org.liberationdata.mail.store

import kotlin.test.Test
import kotlin.test.assertEquals

/** A file's kind, decided once here for the app, the thumbnails and Quick Look's pages. */
class FileKindTest {
    private data class Case(val mimeType: String?, val name: String?, val kind: FileKind, val why: String)

    private val cases = listOf(
        // By type.
        Case("application/pdf", "Report.pdf", FileKind.PDF, "a PDF"),
        Case("image/jpeg", "IMG_1.jpg", FileKind.PHOTO, "a JPEG"),
        Case("image/png", "a", FileKind.PHOTO, "a PNG with no ending"),
        Case("image/webp", "a.webp", FileKind.PHOTO, "WebP"),
        Case("image/x-ms-bmp", "a.bmp", FileKind.PHOTO, "BMP's other type"),
        Case("image/jpeg", "IMG_10.heic", FileKind.PHOTO, "the type wins over the name"),
        Case("text/csv", "data.csv", FileKind.TEXT, "CSV is text"),
        Case("application/zip", "x.zip", FileKind.FILE, "anything else"),
        Case("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "a.docx", FileKind.FILE, "Word"),
        // Padded, upper case, with parameters: read trimmed, lower case, without them.
        Case(" application/pdf ", "d", FileKind.PDF, "a padded PDF type"),
        Case("Application/PDF", "d", FileKind.PDF, "an upper-case PDF type"),
        Case("application/pdf; name=\"d.pdf\"", "d", FileKind.PDF, "a PDF type with a parameter"),
        Case(" image/png", "p", FileKind.PHOTO, "a padded picture type"),
        Case(" Text/Plain ", "readme", FileKind.TEXT, "a padded text type"),
        Case("text/plain; charset=utf-8", "readme", FileKind.TEXT, "text with a charset"),
        // A type that says nothing: the name's ending decides.
        Case("application/octet-stream", "Scan.PDF", FileKind.PDF, "octet-stream named .PDF"),
        Case("application/octet-stream ", "d.pdf", FileKind.PDF, "padded octet-stream named .pdf"),
        Case(null, "IMG_2.jpeg", FileKind.PHOTO, "no type, named .jpeg"),
        Case(" ", "Deck.pdf", FileKind.PDF, "a blank type, named .pdf"),
        Case("application/octet-stream", "b.JPG", FileKind.PHOTO, "octet-stream named .JPG"),
        Case("application/octet-stream", "data.CSV", FileKind.TEXT, "octet-stream named .CSV"),
        Case("application/octet-stream", "blob", FileKind.FILE, "octet-stream with no ending"),
        Case(null, null, FileKind.FILE, "nothing at all"),
        // A type that says something is not overruled by the name, except that text endings show as text.
        Case("text/plain", "notes.pdf", FileKind.TEXT, "text named .pdf is text, not a PDF"),
        Case("application/zip", "c.jpg", FileKind.FILE, "a zip named .jpg"),
        Case("application/json", "x.json", FileKind.TEXT, "JSON by name"),
        Case("application/octet-stream", "events.ics", FileKind.TEXT, "a calendar by name"),
        Case("text/calendar", "invite", FileKind.TEXT, "a calendar by type"),
        Case("text/markdown", "README", FileKind.TEXT, "Markdown by type"),
        // HEIC/HEIF: nothing here draws them, so files, by type or by name.
        Case("image/heic", "IMG_6.HEIC", FileKind.FILE, "HEIC by type"),
        Case("Image/HEIF", "IMG_7", FileKind.FILE, "HEIF by type, upper case"),
        Case("application/octet-stream", "IMG_8.heic", FileKind.FILE, "HEIC by name"),
        Case(null, "IMG_9.heif", FileKind.FILE, "HEIF by name, no type"),
        // SVG is a file: never drawn.
        Case("image/svg+xml", "logo.svg", FileKind.FILE, "SVG by type"),
        Case("application/octet-stream", "drawing.svg", FileKind.FILE, "SVG by name"),
        // Pictures the window shows but the service can't read: photos (shown as themselves), never drawn here.
        Case("image/avif", "IMG_11.avif", FileKind.PHOTO, "AVIF by type"),
        Case("application/octet-stream", "IMG_12.AVIF", FileKind.PHOTO, "AVIF by name"),
        Case("image/x-icon", "favicon.ico", FileKind.PHOTO, "an icon"),
        // Pictures the window can't show: files.
        Case("image/tiff", "scan.tiff", FileKind.FILE, "TIFF by type"),
        Case(null, "scan.tif", FileKind.FILE, "TIFF by name"),
        Case("image/x-whatever", "x.img", FileKind.FILE, "an image type nothing knows"),
        // HTML is never text here, whatever its name.
        Case("text/html", "page.html", FileKind.FILE, "HTML"),
        Case(" TEXT/HTML ", "page.txt", FileKind.FILE, "HTML named .txt"),
        Case("application/octet-stream", "page.html", FileKind.FILE, "octet-stream named .html"),
    )

    @Test
    fun `each file's kind, by type, then by name when the type says nothing`() {
        for (c in cases) assertEquals(c.kind, FileKind.of(c.mimeType, c.name), "${c.why}: ${c.mimeType} ${c.name}")
    }

    @Test
    fun `drawn are the PDFs and the photos Java reads, not every photo`() {
        val notRead = setOf("AVIF by type", "AVIF by name", "an icon")
        for (c in cases) {
            val drawn = c.kind == FileKind.PDF || (c.kind == FileKind.PHOTO && c.why !in notRead)
            assertEquals(drawn, FileKind.drawable(c.mimeType, c.name), c.why)
            assertEquals(drawn, Thumbnailer.drawable(c.mimeType, c.name), c.why)
        }
        // Never a picture by name when the type says something else.
        assertEquals(false, FileKind.drawable("application/zip", "c.jpg"))
        assertEquals(false, FileKind.drawable("image/avif", "c.jpg"))
    }

    @Test
    fun `sent as the app's words`() {
        assertEquals(listOf("photo", "pdf", "text", "file"), FileKind.entries.map { it.json })
    }
}
