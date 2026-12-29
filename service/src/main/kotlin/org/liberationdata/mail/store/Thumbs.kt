package org.liberationdata.mail.store

import org.apache.pdfbox.Loader
import org.apache.pdfbox.io.MemoryUsageSetting
import org.apache.pdfbox.io.RandomAccessReadBufferedFile
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.rendering.PageDrawer
import org.apache.pdfbox.rendering.PageDrawerParameters
import org.apache.pdfbox.contentstream.operator.Operator
import org.apache.pdfbox.cos.COSBase
import java.util.concurrent.CancellationException
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.ImageWriteParam
import javax.imageio.event.IIOReadProgressListener
import javax.imageio.stream.ImageInputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What came of drawing a file: the picture, nothing to be had (not a kind we draw, or one that won't decode), or no room to try now. */
sealed interface Drawn<out T> {
    data class Made<T>(val value: T) : Drawn<T>
    data object None : Drawn<Nothing>
    data object Busy : Drawn<Nothing>
}

/**
 * Small pictures of files, made in the service so the list and Media load a few KB rather than the whole file: a
 * picture scaled to [SIZE] px on its longest side (never up), or a PDF's first page, as JPEG. Mail's files are
 * whatever a sender chose, so every draw is guarded:
 *
 * - **Pictures** (javax.imageio, with TwelveMonkeys' WebP and JPEG readers): the size is read from the header first,
 *   and a picture over [MAX_PIXELS] is refused unread, so a small file claiming a huge picture (a decompression bomb)
 *   costs nothing; a big one is read subsampled, never whole. A phone photo's EXIF orientation is applied, since the
 *   JPEG written has none. HEIC isn't readable in Java: no thumbnail.
 * - **PDFs** (PDFBox): the first page only, drawn at the scale that gives [SIZE] px whatever size the page claims,
 *   with PDFBox's memory for the document held to [PDF_MEMORY] in memory (never temp files: the mail stays in the
 *   owner-only directory) and pictures in it subsampled.
 * - **Every draw** runs on a thread of its own ([draw]), [CONCURRENT] at a time, within [TIME_LIMIT_MS]; anything it
 *   throws, out-of-memory included, is no thumbnail. A picture's read and a PDF's drawing stop when the limit interrupts them; a draw
 *   that won't stop holds its turn, so a few bad files can only ever stall thumbnails, never pile up threads.
 */
object Thumbnailer {
    const val SIZE = 256
    /** A person's photo, square: twice the largest circle it is drawn in (a person's page, 64 px). */
    const val PHOTO_SIZE = 128
    /** The most of a photo that is read: an address book's are far smaller (iCloud's cards are 256 KB at most). */
    const val PHOTO_BYTES = 1024 * 1024
    /** Quick Look's pages of a PDF: drawn this size on the longest side, the first [PAGES] of them. */
    const val PAGE_SIZE = 1600
    const val PAGES = 20
    const val MAX_PIXELS = 50_000_000L
    const val PDF_MEMORY = 64L * 1024 * 1024
    const val TIME_LIMIT_MS = 20_000L
    const val CONCURRENT = 2
    /** How long a draw waits for a turn before it gives up for now ([Drawn.Busy]). */
    const val WAIT_MS = 30_000L

    init {
        // No window system is needed to draw, and none must be looked for.
        if (System.getProperty("java.awt.headless") == null) System.setProperty("java.awt.headless", "true")
        // Never a cache file in the temp directory: what's drawn is mail.
        ImageIO.setUseCache(false)
    }

    /** Whether a thumbnail is tried at all: a PDF, or a photo Java reads ([FileKind.drawable]). */
    fun drawable(mimeType: String?, name: String?): Boolean = FileKind.drawable(mimeType, name)

    /** [path]'s thumbnail as JPEG bytes, under [draw]'s limits. */
    fun thumbnail(path: Path, mimeType: String?, name: String?): Drawn<ByteArray> = when {
        !drawable(mimeType, name) -> Drawn.None
        FileKind.of(mimeType, name) == FileKind.PDF -> draw { pdfPage(path, 0, SIZE)?.let(::jpeg) }
        else -> draw { picture(path, SIZE)?.let(::jpeg) }
    }

    /** The picture in [bytes], whatever kind Java reads, as a JPEG [size] px at most on its longest side, under [draw]'s limits. */
    fun small(bytes: ByteArray, size: Int): Drawn<ByteArray> = draw {
        read({ ImageIO.createImageInputStream(bytes.inputStream()) }, size, cover = false)?.let { oriented(fit(it, size), orientationOf(bytes)) }?.let(::jpeg)
    }

    /**
     * The website's icon in [bytes] (an .ico, by [IconFile], or any picture Java reads) as a JPEG on white [size] px at
     * most on its longest side; none for one that couldn't be made out: under 16 px, or white on white.
     */
    fun icon(bytes: ByteArray, size: Int): Drawn<ByteArray> = draw {
        val held = if (IconFile.isOne(bytes)) IconFile.largest(bytes) else null
        val image = if (held == null || held.isPng) read({ ImageIO.createImageInputStream((held?.bytes ?: bytes).inputStream()) }, size, cover = false)?.let { fit(it, size) } else IconFile.bitmap(held.bytes)?.let { fit(it, size) }
        image?.takeIf { max(it.width, it.height) >= 16 && shows(it) }?.let(::jpeg)
    }

    /** Whether at least one dot in fifty of [image], on white, can be told from it. */
    private fun shows(image: BufferedImage): Boolean {
        val dots = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        return dots.count { minOf(it shr 16 and 0xff, it shr 8 and 0xff, it and 0xff) < 215 } * 50 >= dots.size
    }

    /** How many of a PDF's pages Quick Look shows (at most [PAGES]), and how many it has. */
    fun pageCount(path: Path): Drawn<Pair<Int, Int>> = draw { pdf(path) { doc -> min(doc.numberOfPages, PAGES) to doc.numberOfPages } }

    /** Page [n] (from 0) of a PDF for Quick Look, [PAGE_SIZE] px on its longest side, as JPEG. */
    fun page(path: Path, n: Int): Drawn<ByteArray> =
        if (n !in 0 until PAGES) Drawn.None else draw { pdfPage(path, n, PAGE_SIZE)?.let(::jpeg) }

    // ---- the guard ------------------------------------------------------------------------------------------------

    private val turns = Semaphore(CONCURRENT)
    private val threads = Executors.newCachedThreadPool { r ->
        Thread(r, "thumbnails").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    /**
     * Runs [block] on a drawing thread, at most [CONCURRENT] at once, giving up on it after [TIME_LIMIT_MS] (it is
     * interrupted; one that ignores that keeps its turn until it ends). Whatever it throws is [Drawn.None].
     */
    internal fun <T : Any> draw(timeLimitMs: Long = TIME_LIMIT_MS, on: ExecutorService = threads, block: () -> T?): Drawn<T> {
        if (!turns.tryAcquire(WAIT_MS, TimeUnit.MILLISECONDS)) return Drawn.Busy
        // The turn is given back once: by the task when it runs, or by the canceller when it never will.
        val claimed = AtomicBoolean()
        val task = try {
            on.submit<T?> {
                if (!claimed.compareAndSet(false, true)) return@submit null
                try {
                    block()
                } catch (_: Throwable) {
                    // A file that won't draw (OutOfMemoryError included: it was this draw's allocation) is no thumbnail.
                    null
                } finally {
                    turns.release()
                }
            }
        } catch (e: Throwable) {
            turns.release()
            return Drawn.Busy
        }
        fun cancel() {
            task.cancel(true)
            if (claimed.compareAndSet(false, true)) turns.release()
        }
        return try {
            task.get(timeLimitMs, TimeUnit.MILLISECONDS)?.let { Drawn.Made(it) } ?: Drawn.None
        } catch (_: TimeoutException) {
            cancel()
            Drawn.None
        } catch (_: ExecutionException) {
            Drawn.None
        } catch (_: CancellationException) {
            Drawn.None
        } catch (_: InterruptedException) {
            cancel()
            Thread.currentThread().interrupt()
            Drawn.Busy
        }
    }

    // ---- pictures -------------------------------------------------------------------------------------------------

    /** A picture read no bigger than needed for [size], oriented as its EXIF says; null when it can't be or is too big. */
    internal fun picture(path: Path, size: Int): BufferedImage? =
        read({ ImageIO.createImageInputStream(path.toFile()) }, size, cover = false)?.let { oriented(fit(it, size), orientation(path)) }

    /**
     * A person's photo from their address book (#481), as Mail keeps and shows it: read under [draw]'s limits as any
     * picture is, from at most [PHOTO_BYTES], turned as its EXIF says, cut to a square from its middle and scaled to
     * [PHOTO_SIZE] px, then written again as a JPEG, so nothing of the file it came in (its metadata, a place it was
     * taken among them) is kept. None: not a picture Java reads, or too big.
     */
    fun photo(bytes: ByteArray): Drawn<ByteArray> {
        if (bytes.isEmpty() || bytes.size > PHOTO_BYTES) return Drawn.None
        return draw {
            read({ ImageIO.createImageInputStream(bytes.inputStream()) }, PHOTO_SIZE, cover = true)
                ?.let { oriented(it, orientationOf(bytes)) }?.let { jpeg(fit(square(it), PHOTO_SIZE)) }
        }
    }

    /** [image]'s middle, as wide as it is high. */
    internal fun square(image: BufferedImage): BufferedImage {
        val side = min(image.width, image.height)
        return image.getSubimage((image.width - side) / 2, (image.height - side) / 2, side, side)
    }

    /**
     * The picture in what [open] gives, read no bigger than needed for [size] on its longest side, or its shortest when
     * it is to [cover] that size (then its middle square alone); null when it can't be or is too big.
     */
    internal fun read(open: () -> ImageInputStream?, size: Int, cover: Boolean): BufferedImage? =
        open()?.use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.setInput(input, true, true)
                val w = reader.getWidth(0)
                val h = reader.getHeight(0)
                if (w <= 0 || h <= 0 || w.toLong() * h > MAX_PIXELS) return null
                // Read every s-th pixel: still at least twice the size wanted, for a smooth scale after.
                val step = max(1, (if (cover) min(w, h) else max(w, h)) / (size * 2))
                val param = reader.defaultReadParam.apply {
                    if (step > 1) setSourceSubsampling(step, step, 0, 0)
                    // To cover it, only its middle square is kept ([square]): read alone, so a long thin picture, read at
                    // no step, isn't held whole.
                    if (cover) min(w, h).let { side -> sourceRegion = java.awt.Rectangle((w - side) / 2, (h - side) / 2, side, side) }
                }
                // ImageIO doesn't heed interrupts: the reader is aborted when [draw]'s limit interrupts this thread, so
                // a picture that reads for too long gives its turn back, and what it read is not a thumbnail.
                reader.addIIOReadProgressListener(StopWhenInterrupted)
                reader.read(0, param).takeUnless { Thread.currentThread().isInterrupted }
                    ?: throw CancellationException("drawing stopped")
            } finally {
                reader.dispose()
            }
        }

    /** Aborts a picture's read, at its next row or so, once its thread is interrupted. */
    private object StopWhenInterrupted : IIOReadProgressListener {
        private fun check(source: ImageReader) {
            if (Thread.currentThread().isInterrupted) source.abort()
        }
        override fun imageStarted(source: ImageReader, imageIndex: Int) = check(source)
        override fun imageProgress(source: ImageReader, percentageDone: Float) = check(source)
        override fun sequenceStarted(source: ImageReader, minIndex: Int) {}
        override fun sequenceComplete(source: ImageReader) {}
        override fun imageComplete(source: ImageReader) {}
        override fun thumbnailStarted(source: ImageReader, imageIndex: Int, thumbnailIndex: Int) {}
        override fun thumbnailProgress(source: ImageReader, percentageDone: Float) {}
        override fun thumbnailComplete(source: ImageReader) {}
        override fun readAborted(source: ImageReader) {}
    }

    /**
     * A JPEG's EXIF orientation (1 to 8; 1 when it has none or isn't a JPEG), from its APP1 segment: read by hand, a
     * few hundred bytes, since ImageIO's JPEG metadata leaves EXIF unparsed.
     */
    internal fun orientation(path: Path): Int = runCatching {
        Files.newInputStream(path).use { it.readNBytes(256 * 1024) }.let(::orientationOf)
    }.getOrDefault(1)

    internal fun orientationOf(b: ByteArray): Int {
        fun u16(i: Int, le: Boolean) = if (le) (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8) else ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
        fun u32(i: Int, le: Boolean) = if (le) u16(i, true).toLong() or (u16(i + 2, true).toLong() shl 16) else (u16(i, false).toLong() shl 16) or u16(i + 2, false).toLong()
        if (b.size < 4 || (b[0].toInt() and 0xff) != 0xFF || (b[1].toInt() and 0xff) != 0xD8) return 1
        var i = 2
        while (i + 4 <= b.size) {
            if ((b[i].toInt() and 0xff) != 0xFF) return 1
            val marker = b[i + 1].toInt() and 0xff
            if (marker == 0xDA || marker == 0xD9) return 1
            val len = u16(i + 2, false)
            if (len < 2) return 1
            val start = i + 4
            if (marker == 0xE1 && start + 14 <= b.size && String(b, start, 4, Charsets.ISO_8859_1) == "Exif") {
                val tiff = start + 6
                val le = when (String(b, tiff, 2, Charsets.ISO_8859_1)) {
                    "II" -> true
                    "MM" -> false
                    else -> return 1
                }
                val ifd = tiff + u32(tiff + 4, le).toInt()
                if (ifd < tiff || ifd + 2 > b.size) return 1
                val entries = u16(ifd, le)
                for (e in 0 until entries) {
                    val at = ifd + 2 + e * 12
                    if (at + 12 > b.size) return 1
                    if (u16(at, le) == 0x0112) return u16(at + 8, le).takeIf { it in 1..8 } ?: 1
                }
                return 1
            }
            i = start + len - 2
        }
        return 1
    }

    /** [image] turned as EXIF orientation [o] says (2 to 8: mirrored and rotated); itself for 1. */
    internal fun oriented(image: BufferedImage, o: Int): BufferedImage {
        if (o !in 2..8) return image
        val w = image.width
        val h = image.height
        val swap = o >= 5
        val out = BufferedImage(if (swap) h else w, if (swap) w else h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until h) for (x in 0 until w) {
            val (dx, dy) = when (o) {
                2 -> (w - 1 - x) to y
                3 -> (w - 1 - x) to (h - 1 - y)
                4 -> x to (h - 1 - y)
                5 -> y to x
                6 -> (h - 1 - y) to x
                7 -> (h - 1 - y) to (w - 1 - x)
                else -> y to (w - 1 - x)
            }
            out.setRGB(dx, dy, image.getRGB(x, y))
        }
        return out
    }

    /**
     * [image] scaled to fit [size] px on its longest side, never up, on white (a JPEG has no transparency): halved a
     * step at a time, then the rest, so a big picture scales smoothly.
     */
    internal fun fit(image: BufferedImage, size: Int): BufferedImage {
        val scale = min(1.0, size.toDouble() / max(image.width, image.height))
        val tw = max(1, (image.width * scale).roundToInt())
        val th = max(1, (image.height * scale).roundToInt())
        var current = image
        var cw = image.width
        var ch = image.height
        do {
            cw = if (cw / 2 >= tw) cw / 2 else tw
            ch = if (ch / 2 >= th) ch / 2 else th
            val next = BufferedImage(cw, ch, BufferedImage.TYPE_INT_RGB)
            val g = next.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                g.color = Color.WHITE
                g.fillRect(0, 0, cw, ch)
                g.drawImage(current, 0, 0, cw, ch, null)
            } finally {
                g.dispose()
            }
            current = next
        } while (cw != tw || ch != th)
        return current
    }

    // ---- PDFs -----------------------------------------------------------------------------------------------------

    private fun <T> pdf(path: Path, use: (PDDocument) -> T): T =
        Loader.loadPDF(RandomAccessReadBufferedFile(path.toFile()), "", null, null, MemoryUsageSetting.setupMainMemoryOnly(PDF_MEMORY).streamCache)
            .use(use)

    /** Page [n] of a PDF drawn [size] px on its longest side (rotation counted), or null when it has no such page. */
    internal fun pdfPage(path: Path, n: Int, size: Int): BufferedImage? = pdf(path) { doc ->
        if (n >= doc.numberOfPages) return@pdf null
        val box = doc.getPage(n).cropBox
        val longest = max(box.width, box.height)
        if (!(longest > 0f) || longest.isInfinite()) return@pdf null
        val renderer = StoppablePdfRenderer(doc).apply { isSubsamplingAllowed = true }
        renderer.renderImage(n, size / longest, ImageType.RGB)
    }

    /**
     * A renderer whose drawing ends when its thread is interrupted ([draw]'s time limit): checked at every operator, so
     * a page that would draw for hours (forms drawing forms, fanned out) gives its turn back, rather than holding it.
     */
    private class StoppablePdfRenderer(doc: PDDocument) : PDFRenderer(doc) {
        override fun createPageDrawer(parameters: PageDrawerParameters): PageDrawer = object : PageDrawer(parameters) {
            override fun processOperator(operator: Operator, operands: List<COSBase>) {
                // Not an IOException: PDFBox passes over those from a form (Do) and draws on.
                if (Thread.currentThread().isInterrupted) throw CancellationException("drawing stopped")
                super.processOperator(operator, operands)
            }
        }
    }

    /** [image] as a JPEG, quality 0.82: a 256 px thumbnail is a few KB. */
    internal fun jpeg(image: BufferedImage): ByteArray {
        val rgb = if (image.type == BufferedImage.TYPE_INT_RGB) image else fit(image, max(image.width, image.height))
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        try {
            ImageIO.createImageOutputStream(out).use { stream ->
                writer.output = stream
                val param = writer.defaultWriteParam.apply {
                    compressionMode = ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = 0.82f
                }
                writer.write(null, IIOImage(rgb, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return out.toByteArray()
    }
}

/**
 * Thumbnails of the files kept ([Thumbnailer]), saved beside them ([ContentFiles.saveThumb]) and recorded on their
 * Attachment (`thumbPath`, or `noThumb` when none can be made, so it isn't tried again).
 */
class Thumbs(private val store: MailStore, private val files: ContentFiles, private val log: (String) -> Unit = {}) {
    /** The thumbnail of a new file, [staged] with it at [path]: where it will be, or noThumb true; both null to try later. */
    fun forNew(id: String, mimeType: String?, name: String?, path: Path?, staged: ContentFiles.Staging): Pair<String?, Boolean?> {
        if (path == null) return null to null
        return when (val t = Thumbnailer.thumbnail(path, mimeType, name)) {
            is Drawn.Made -> staged.thumb(id, t.value) to null
            Drawn.None -> null to true
            Drawn.Busy -> null to null
        }
    }

    /** Makes and records [a]'s thumbnail from its file at [path]; true when it has one now. */
    fun make(a: AttachmentNode, path: Path): Boolean = when (val t = Thumbnailer.thumbnail(path, a.mimeType, a.name)) {
        is Drawn.Made -> record(a.id, t.value)
        Drawn.None -> {
            store.markNoThumb(a.id)
            false
        }
        Drawn.Busy -> false
    }

    /** Makes and records [a]'s thumbnail from its [bytes], which aren't kept: a file downloaded only for its tile (#658). */
    fun makeAlone(a: AttachmentNode, bytes: ByteArray): Boolean = files.staging().use { staged -> make(a, staged.path(staged.file(a.id, bytes))!!) }

    /**
     * Saves a thumbnail and records it on its Attachment. Not when that went meanwhile (its message deleted, its
     * account signed out): false then.
     */
    private fun record(id: String, jpeg: ByteArray): Boolean = files.staging().use { staged ->
        val rel = staged.thumb(id, jpeg)
        store.alone {
            if (store.attachment(id) == null) return@alone false
            staged.keep { store.setThumb(id, rel) }
            true
        }
    }

    /**
     * File [id], gone from the disk, and its thumbnail, are forgotten, to be fetched again as if they never had been: not
     * if it has come again meanwhile.
     */
    fun forgetGone(id: String) = store.alone {
        if (store.attachment(id)?.localPath?.let(files::file) == null) store.forgetFile(id)
    }

    /**
     * The files kept before thumbnails were made, newest first, [batch] at a time with [pauseMillis] between batches,
     * until none is left or [stop]: run once, in the background, at a low priority. A file whose kind has no
     * thumbnail is only marked; one gone from disk is forgotten ([forgetGone]). Returns how many thumbnails it made.
     */
    fun backlog(stop: () -> Boolean = { false }, batch: Int = 10, pauseMillis: Long = 200): Int {
        var made = 0
        // Their ids read once, each batch read again by them (#298): asked for a batch at a time, every batch read every file.
        val queue = ArrayDeque(store.thumbsToMake())
        while (!stop() && queue.isNotEmpty()) {
            val ids = List(minOf(batch, queue.size)) { queue.removeFirst() }
            // Tried meanwhile (a file opened gets its thumbnail as it is fetched), or deleted: passed over.
            val now = store.attachments(ids).associateBy { it.id }
            val todo = ids.mapNotNull(now::get).filter { it.localPath != null && it.thumbPath == null && it.noThumb == null }
            if (todo.isEmpty()) continue
            var progressed = false
            val busy = ArrayList<String>()
            for (a in todo) {
                if (stop()) break
                val path = a.localPath?.let(files::file)
                if (path == null) {
                    forgetGone(a.id)
                    progressed = true
                    continue
                }
                if (!Thumbnailer.drawable(a.mimeType, a.name)) {
                    store.markNoThumb(a.id)
                    progressed = true
                    continue
                }
                when (val t = Thumbnailer.thumbnail(path, a.mimeType, a.name)) {
                    is Drawn.Made -> {
                        if (record(a.id, t.value)) made++
                        progressed = true
                    }
                    Drawn.None -> {
                        store.markNoThumb(a.id)
                        progressed = true
                    }
                    Drawn.Busy -> busy += a.id
                }
            }
            // Tried again first, as the newest left.
            for (id in busy.asReversed()) queue.addFirst(id)
            // Every drawing thread is held by files that won't stop: the rest wait for the next start.
            if (!progressed) break
            if (pauseMillis > 0) Thread.sleep(pauseMillis)
        }
        if (made > 0) log("Thumbnails made for $made files kept before")
        return made
    }
}

/**
 * Quick Look's drawn PDF pages, kept in memory up to [maxBytes] (the least recently shown let go first), so stepping
 * back and forth through a PDF doesn't draw its pages again. A file's pages never change, so its id and the page
 * number name one. A PDF to send has its thumbnail here too, as page -1 (#148). Nothing here is on disk.
 */
class PageCache(private val maxBytes: Long = 32L * 1024 * 1024) {
    private val pages = LinkedHashMap<Pair<String, Int>, ByteArray>(16, 0.75f, true)
    private var total = 0L

    @Synchronized
    fun get(id: String, n: Int): ByteArray? = pages[id to n]

    @Synchronized
    fun put(id: String, n: Int, jpeg: ByteArray) {
        if (jpeg.size > maxBytes) return
        pages.put(id to n, jpeg)?.let { total -= it.size }
        total += jpeg.size
        val oldest = pages.entries.iterator()
        while (total > maxBytes && oldest.hasNext()) {
            total -= oldest.next().value.size
            oldest.remove()
        }
    }

    @Synchronized
    fun bytes(): Long = total
}
