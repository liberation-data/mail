package org.liberationdata.mail.store

import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import javax.imageio.ImageIO
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Thumbnails of pictures and PDFs, the guards around drawing them, and the backlog pass. */
class ThumbsTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private lateinit var files: ContentFiles
    private val acct = Ids.account("me@example.com")

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("thumbs-test")
        store = MailStore(dir.resolve("mail.db"))
        files = ContentFiles(dir.resolve("data"))
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        store.close()
        dir.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray): Path = dir.resolve(name).also { Files.write(it, bytes) }

    private fun made(d: Drawn<ByteArray>): BufferedImage {
        assertIs<Drawn.Made<ByteArray>>(d)
        val bytes = d.value
        // A JPEG, small.
        assertEquals(0xFF, bytes[0].toInt() and 0xff)
        assertEquals(0xD8, bytes[1].toInt() and 0xff)
        assertTrue(bytes.size < 40_000, "${bytes.size} bytes")
        return ImageIO.read(ByteArrayInputStream(bytes))
    }

    @Test
    fun `a JPEG is scaled to 256 px on its longest side, keeping its shape`() {
        val t = made(Thumbnailer.thumbnail(file("a.jpg", Samples.picture(1200, 800)), "image/jpeg", "a.jpg"))
        assertEquals(256, t.width)
        assertEquals(171, t.height)
        // Left red, right blue, as drawn.
        assertTrue((t.getRGB(20, 85) shr 16 and 0xff) > 200)
        assertTrue((t.getRGB(236, 85) and 0xff) > 200)
    }

    @Test
    fun `a PNG is never scaled up, and transparency becomes white`() {
        val t = made(Thumbnailer.thumbnail(file("a.png", Samples.picture(120, 60, "png", alpha = true)), "image/png", "a.png"))
        assertEquals(120, t.width)
        assertEquals(60, t.height)
        val right = t.getRGB(100, 30)
        assertTrue((right shr 16 and 0xff) > 240 && (right shr 8 and 0xff) > 240 && (right and 0xff) > 240, Integer.toHexString(right))
    }

    @Test
    fun `GIF and BMP draw too, and a file sent as octet-stream is known by its name`() {
        assertEquals(256, made(Thumbnailer.thumbnail(file("a.gif", Samples.picture(512, 300, "gif")), "image/gif", "a.gif")).width)
        assertEquals(256, made(Thumbnailer.thumbnail(file("a.bmp", Samples.picture(300, 512, "bmp")), "image/bmp", "a.bmp")).height)
        assertEquals(256, made(Thumbnailer.thumbnail(file("b.jpg", Samples.picture(600, 400)), "application/octet-stream", "b.JPG")).width)
        assertEquals(Drawn.None, Thumbnailer.thumbnail(file("c.zip", Samples.picture(600, 400)), "application/zip", "c.zip"))
        // A photo the window shows but Java doesn't read (AVIF) is never handed to a reader, whatever its bytes.
        assertEquals(Drawn.None, Thumbnailer.thumbnail(file("d.avif", Samples.picture(600, 400, "png")), "image/avif", "d.avif"))
        assertEquals(Drawn.None, Thumbnailer.thumbnail(file("e.tiff", Samples.picture(600, 400, "png")), "image/tiff", "e.tiff"))
    }

    @Test
    fun `only what FileKind calls a photo or a PDF is tried - HEIC is no picture, a padded type is read trimmed`() {
        // No reader for HEIC/HEIF, so not tried at all (the app shows them as files).
        assertEquals(false, Thumbnailer.drawable("image/heic", "p.heic"))
        assertEquals(false, Thumbnailer.drawable("image/HEIF", "p"))
        assertEquals(false, Thumbnailer.drawable("application/octet-stream", "p.HEIC"))
        assertEquals(false, Thumbnailer.drawable(null, "p.heif"))
        assertEquals(false, Thumbnailer.drawable("text/plain", "notes.txt"))
        assertEquals(true, Thumbnailer.drawable(" application/pdf ", "d"))
        assertEquals(true, Thumbnailer.drawable("application/octet-stream ", "d.pdf"))
        assertEquals(true, Thumbnailer.drawable(" image/png", "p"))
        // A padded PDF type is drawn as a PDF, its first page.
        assertEquals(256, made(Thumbnailer.thumbnail(file("p.bin", Samples.pdf(pages = 1)), " Application/PDF ", "p.bin")).height)
    }

    @Test
    fun `a PDF gives its first page`() {
        val t = made(Thumbnailer.thumbnail(file("a.pdf", Samples.pdf(pages = 3)), "application/pdf", "a.pdf"))
        // A4 is 595 by 842 points.
        assertEquals(256, t.height)
        assertEquals(181, t.width)
        // The black square near the bottom left (PDF y runs up), on white.
        assertTrue((t.getRGB(40, 256 - 40) and 0xff) < 60)
        assertTrue((t.getRGB(150, 20) and 0xff) > 240)
        // A landscape page whatever size it claims: 256 wide.
        val big = made(Thumbnailer.thumbnail(file("b.pdf", Samples.pdf(size = PDRectangle(14_400f, 7_200f))), "application/pdf", "b.pdf"))
        assertEquals(256, big.width)
        assertEquals(128, big.height)
    }

    @Test
    fun `Quick Look's PDF pages - how many, and each drawn large`() {
        val pdf = file("a.pdf", Samples.pdf(pages = 3))
        assertEquals(Drawn.Made(3 to 3), Thumbnailer.pageCount(pdf))
        val page = ImageIO.read(ByteArrayInputStream((Thumbnailer.page(pdf, 2) as Drawn.Made).value))
        assertEquals(Thumbnailer.PAGE_SIZE, page.height)
        assertEquals(Drawn.None, Thumbnailer.page(pdf, 3))
        assertEquals(Drawn.None, Thumbnailer.page(pdf, Thumbnailer.PAGES))
        assertEquals(Drawn.Made(Thumbnailer.PAGES to 25), Thumbnailer.pageCount(file("b.pdf", Samples.pdf(pages = 25))))
    }

    @Test
    fun `drawn pages are kept by bytes, the least recently shown let go first`() {
        val pages = PageCache(maxBytes = 10)
        pages.put("a", 0, ByteArray(4))
        pages.put("a", 1, ByteArray(4))
        assertNotNull(pages.get("a", 0)) // now the most recent
        pages.put("b", 0, ByteArray(4)) // 12 bytes: a/1, the least recent, goes
        assertNull(pages.get("a", 1))
        assertNotNull(pages.get("a", 0))
        assertNotNull(pages.get("b", 0))
        // One bigger than the whole cache isn't kept, and lets nothing go.
        pages.put("c", 0, ByteArray(11))
        assertNull(pages.get("c", 0))
        assertNotNull(pages.get("a", 0))
        assertEquals(8, pages.bytes())
    }

    @Test
    fun `a picture claiming 10 gigapixels is refused unread, at once`() {
        val bomb = file("bomb.png", Samples.bombPng())
        assertTrue(Files.size(bomb) < 200)
        val started = System.nanoTime()
        assertEquals(Drawn.None, Thumbnailer.thumbnail(bomb, "image/png", "bomb.png"))
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        // Just over the limit too; a big picture under it is read subsampled.
        assertEquals(Drawn.None, Thumbnailer.thumbnail(file("b.png", Samples.bombPng(10_000, 5_001)), "image/png", "b.png"))
    }

    @Test
    fun `a corrupt or empty file gives no thumbnail and throws nothing`() {
        val junk = ByteArray(5000) { (it * 31 % 251).toByte() }
        assertEquals(Drawn.None, Thumbnailer.thumbnail(file("x.jpg", junk), "image/jpeg", "x.jpg"))
        assertEquals(Drawn.None, Thumbnailer.thumbnail(file("x.pdf", junk), "application/pdf", "x.pdf"))
        assertEquals(Drawn.None, Thumbnailer.thumbnail(file("y.pdf", Samples.pdf().copyOf(400)), "application/pdf", "y.pdf"))
        assertEquals(Drawn.None, Thumbnailer.thumbnail(file("y.png", Samples.picture(400, 400, "png").copyOf(100)), "image/png", "y.png"))
        assertEquals(Drawn.None, Thumbnailer.thumbnail(file("e.jpg", ByteArray(0)), "image/jpeg", "e.jpg"))
        assertEquals(Drawn.None, Thumbnailer.thumbnail(dir.resolve("missing.jpg"), "image/jpeg", "missing.jpg"))
        // HEIC: no reader in Java, so none.
        assertEquals(Drawn.None, Thumbnailer.thumbnail(file("p.heic", junk), "image/heic", "p.heic"))
    }

    @Test
    fun `a draw that runs too long, or throws anything, is no thumbnail`() {
        val started = System.nanoTime()
        assertEquals(Drawn.None, Thumbnailer.draw<String>(timeLimitMs = 200) { Thread.sleep(10_000); "late" })
        assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
        assertEquals(Drawn.None, Thumbnailer.draw<String> { throw OutOfMemoryError("Java heap space") })
        assertEquals(Drawn.None, Thumbnailer.draw<String> { throw IllegalStateException() })
        // Its turn back: the next draws still run.
        repeat(Thumbnailer.CONCURRENT + 1) { assertEquals(Drawn.Made("ok"), Thumbnailer.draw { "ok" }) }
    }

    @Test
    fun `a PDF that would draw for hours is stopped at the time limit, so its turn comes back`() {
        val slow = file("slow.pdf", Samples.slowPdf())
        repeat(Thumbnailer.CONCURRENT) {
            assertEquals(Drawn.None, Thumbnailer.draw(timeLimitMs = 500) { Thumbnailer.pdfPage(slow, 0, Thumbnailer.SIZE) })
        }
        // Every turn was held by those two: the next draw runs once they have stopped, not hours later.
        val started = System.nanoTime()
        assertEquals(Drawn.Made("ok"), Thumbnailer.draw { "ok" })
        assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000, "waited for the slow draws to end")
    }

    @Test
    fun `a picture's read stops once its drawing thread is interrupted, so its turn comes back`() {
        val big = file("big.png", Samples.bombPng(7_000, 7_000, filled = true))
        var started = System.nanoTime()
        assertNotNull(Thumbnailer.picture(big, Thumbnailer.SIZE))
        val whole = (System.nanoTime() - started) / 1_000_000
        var result: BufferedImage? = null
        val reading = Thread { result = runCatching { Thumbnailer.picture(big, Thumbnailer.SIZE) }.getOrNull() }
        reading.start()
        Thread.sleep(whole / 4)
        started = System.nanoTime()
        reading.interrupt()
        reading.join()
        val after = (System.nanoTime() - started) / 1_000_000
        assertNull(result)
        assertTrue(after < whole / 2, "read on for $after ms of $whole after the interrupt")
    }

    @Test
    fun `a draw given up on before its thread started still gives its turn back`() {
        // A pool whose only thread is busy: the draws queue behind it, and the time limit cancels them unstarted.
        val busy = java.util.concurrent.Executors.newSingleThreadExecutor()
        val gate = java.util.concurrent.CountDownLatch(1)
        try {
            busy.submit { gate.await() }
            repeat(Thumbnailer.CONCURRENT) {
                assertEquals(Drawn.None, Thumbnailer.draw(timeLimitMs = 50, on = busy) { "never" })
            }
            val started = System.nanoTime()
            assertEquals(Drawn.Made("ok"), Thumbnailer.draw { "ok" })
            assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000, "waited for turns never given back")
        } finally {
            gate.countDown()
            busy.shutdownNow()
        }
    }

    @Test
    fun `a thumbnail made while its message is deleted is deleted too`() {
        val photo = attachment("m1", 1000, "photo.jpg", "image/jpeg", Samples.picture(300, 200))
        val node = store.attachment(photo)!!
        val path = files.file(node.localPath!!)!!
        store.deleteMessages(listOf(Ids.message(acct, "m1")))
        assertFalse(Thumbs(store, files).make(node, path))
        Files.list(path.parent).use { listed -> assertFalse(listed.anyMatch { it.fileName.toString().endsWith(".thumb.jpg") }) }
    }

    @Test
    fun `a phone photo's EXIF orientation is read and applied`() {
        assertEquals(6, Thumbnailer.orientationOf(Samples.exifHead(6)))
        assertEquals(8, Thumbnailer.orientationOf(Samples.exifHead(8, intel = true)))
        assertEquals(1, Thumbnailer.orientationOf(Samples.picture(10, 10)))
        assertEquals(1, Thumbnailer.orientationOf(byteArrayOf(1, 2, 3)))
        assertEquals(1, Thumbnailer.orientationOf(Samples.exifHead(6).copyOf(20)))
        val wide = ImageIO.read(ByteArrayInputStream(Samples.picture(40, 20, "png")))
        // 6: turned a quarter clockwise, so the red left half ends on top.
        val turned = Thumbnailer.oriented(wide, 6)
        assertEquals(20, turned.width)
        assertEquals(40, turned.height)
        assertTrue((turned.getRGB(10, 5) shr 16 and 0xff) > 200)
        assertTrue((turned.getRGB(10, 35) and 0xff) > 200)
        assertEquals(wide, Thumbnailer.oriented(wide, 1))
    }

    private fun attachment(id: String, at: Long, name: String, mime: String, bytes: ByteArray?): String {
        val m = Ids.message(acct, id)
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage(id, "t$id", listOf("INBOX"), "s", at, 100, "multipart/mixed", mapOf("from" to "a@example.org")))))
        val aid = "$m:a:1"
        val path = bytes?.let { files.saveFile(aid, it) } ?: "files/00/gone"
        store.saveContent(listOf(MailStore.Content(m, Ids.thread(acct, "t$id"), null, listOf(
            AttachmentNode(aid, m, acct, Ids.thread(acct, "t$id"), at, "1", null, name, mime, 1000, inline = false, listed = true, localPath = path),
        ))))
        return aid
    }

    @Test
    fun `the backlog pass - files kept before, newest first, once, each kind handled`() {
        val photo = attachment("m1", 1000, "photo.jpg", "image/jpeg", Samples.picture(900, 600))
        val pdf = attachment("m2", 3000, "report.pdf", "application/pdf", Samples.pdf())
        val zip = attachment("m3", 2000, "code.zip", "application/zip", byteArrayOf(1, 2, 3))
        val gone = attachment("m4", 4000, "gone.png", "image/png", null)
        val broken = attachment("m5", 500, "broken.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
        assertEquals(listOf(gone, pdf, zip, photo, broken), store.thumbsToMake())

        // Stopped after the first batch of two: the newest two only.
        var batches = 0
        val thumbs = Thumbs(store, files)
        assertEquals(1, thumbs.backlog(stop = { batches++ >= 3 }, batch = 2, pauseMillis = 0))
        assertNotNull(store.attachment(pdf)!!.thumbPath)
        // Gone from the disk: as if it had never come, so that it has its thumbnail once it does again.
        assertNull(store.attachment(gone)!!.noThumb)
        assertNull(store.attachment(gone)!!.localPath)
        assertNull(store.attachment(photo)!!.thumbPath)

        assertEquals(1, thumbs.backlog(pauseMillis = 0))
        val p = store.attachment(photo)!!
        assertEquals(256, ImageIO.read(files.file(p.thumbPath!!)!!.toFile()).width)
        assertEquals(true, store.attachment(zip)!!.noThumb)
        assertEquals(true, store.attachment(broken)!!.noThumb)
        assertNull(store.attachment(broken)!!.thumbPath)
        assertTrue(store.thumbsToMake().isEmpty())
        // Once: nothing to do the next time.
        assertEquals(0, thumbs.backlog(pauseMillis = 0))

        // Beside the file, owner-only, and deleted with its message.
        val thumbFile = files.file(p.thumbPath)!!
        assertEquals(files.file(p.localPath!!)!!.parent, thumbFile.parent)
        assertTrue(p.thumbPath.endsWith(".thumb.jpg"))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(thumbFile)))
        val removed = store.deleteMessages(listOf(Ids.message(acct, "m1")))
        assertTrue(p.thumbPath in removed && p.localPath in removed, removed.toString())
    }

    @Test
    fun `the backlog passes over files deleted or tried after its list was read`() {
        val newest = attachment("m1", 3000, "newest.jpg", "image/jpeg", Samples.picture(300, 200))
        val tried = attachment("m2", 2000, "tried.jpg", "image/jpeg", Samples.picture(300, 200))
        val oldest = attachment("m3", 1000, "oldest.jpg", "image/jpeg", Samples.picture(300, 200))
        // Asked first once the list is read: the newest's message deleted, the next one tried meanwhile.
        var asked = false
        val stop = {
            if (!asked) { asked = true; store.deleteMessages(listOf(Ids.message(acct, "m1"))); store.markNoThumb(tried) }
            false
        }
        assertEquals(1, Thumbs(store, files).backlog(stop = stop, batch = 1, pauseMillis = 0))
        assertNull(store.attachment(newest))
        assertNull(store.attachment(tried)!!.thumbPath)
        assertNotNull(store.attachment(oldest)!!.thumbPath)
    }

    @Test
    fun `an account signed out takes its thumbnails with it`() {
        val photo = attachment("m1", 1000, "photo.jpg", "image/jpeg", Samples.picture(300, 200))
        Thumbs(store, files).backlog(pauseMillis = 0)
        val thumb = store.attachment(photo)!!.thumbPath!!
        assertTrue(thumb in store.removeAccount(acct))
        assertFalse(store.thumbsToMake().any())
    }

    @Test
    fun `a person's photo is made again - square, small, a JPEG with nothing of the file it came in`() {
        // Wide, with a comment in it (as a camera's maker notes or place would be): what is kept is drawn afresh.
        val wide = Samples.picture(900, 300)
        val tagged = wide.copyOfRange(0, 2) + byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 14) + "Taken at home".toByteArray() + byteArrayOf(0) + wide.copyOfRange(2, wide.size)
        val photo = made(Thumbnailer.photo(tagged))
        assertEquals(Thumbnailer.PHOTO_SIZE, photo.width)
        assertEquals(Thumbnailer.PHOTO_SIZE, photo.height)
        val bytes = (Thumbnailer.photo(tagged) as Drawn.Made).value
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("Taken at home"))
        // Its middle: red and blue halves of the wide one, so both are in the square.
        assertTrue(java.awt.Color(photo.getRGB(10, 64)).red > 200 && java.awt.Color(photo.getRGB(118, 64)).blue > 200)
        // A small one isn't made larger; PNG and GIF too.
        assertEquals(40, made(Thumbnailer.photo(Samples.picture(40, 60, "png", alpha = true))).width)
        assertEquals(Thumbnailer.PHOTO_SIZE, made(Thumbnailer.photo(Samples.picture(300, 300, "gif"))).height)
        // Not a picture, half of one, none at all, or more than is read: no photo.
        assertEquals(Drawn.None, Thumbnailer.photo("BEGIN:VCARD".toByteArray()))
        assertEquals(Drawn.None, Thumbnailer.photo(ByteArray(0)))
        assertEquals(Drawn.None, Thumbnailer.photo(ByteArray(Thumbnailer.PHOTO_BYTES + 1)))
        assertEquals(Drawn.None, Thumbnailer.photo(Samples.picture(400, 400, "png").copyOf(100)))
    }

    @Test
    fun `a photo's long thin picture is read only in its middle square - a strip under the pixel limit isn't held whole`() {
        // 6000 × 100: within MAX_PIXELS, and too short to be read at a step. Held whole, a longer one would be hundreds of MB.
        val strip = Samples.picture(6000, 100, "png")
        val read = Thumbnailer.read({ ImageIO.createImageInputStream(ByteArrayInputStream(strip)) }, Thumbnailer.PHOTO_SIZE, cover = true)!!
        assertEquals(100 to 100, read.width to read.height)
        assertEquals(100, made(Thumbnailer.photo(strip)).width)
    }
}
