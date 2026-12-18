package org.liberationdata.mail.store

import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDResources
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import javax.imageio.ImageIO

/** Files made in the test, for thumbnails: never a real mail's. */
object Samples {
    /** A picture [w] by [h], red on the left half and blue on the right, in [format] (jpeg, png, gif, bmp). */
    fun picture(w: Int, h: Int, format: String = "jpeg", alpha: Boolean = false): ByteArray {
        val image = BufferedImage(w, h, if (alpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.color = Color.RED
        g.fillRect(0, 0, w / 2, h)
        g.color = if (alpha) Color(0, 0, 255, 0) else Color.BLUE
        g.fillRect(w / 2, 0, w - w / 2, h)
        g.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()
    }

    /** A PDF of [pages] pages of [size] (A4 by default), each with a black square. */
    fun pdf(pages: Int = 1, size: PDRectangle = PDRectangle.A4): ByteArray = PDDocument().use { doc ->
        repeat(pages) {
            val page = PDPage(size)
            doc.addPage(page)
            PDPageContentStream(doc, page).use { c ->
                c.setNonStrokingColor(Color.BLACK)
                c.addRect(50f, 50f, 100f, 100f)
                c.fill()
            }
        }
        ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
    }

    /**
     * A small PDF that would take hours to draw: a form that draws a form [fanOut] times, [depth] deep, so its one page
     * is fanOut^depth squares (a "billion laughs" of drawing). Only a draw that stops when told can be rid of it.
     */
    fun slowPdf(depth: Int = 9, fanOut: Int = 10): ByteArray = PDDocument().use { doc ->
        val page = PDPage(PDRectangle.A4)
        doc.addPage(page)
        var inner = PDFormXObject(doc).apply {
            bBox = PDRectangle(0f, 0f, 10f, 10f)
            resources = PDResources()
            stream.createOutputStream().use { it.write("0 0 1 1 re f\n".toByteArray()) }
        }
        repeat(depth) {
            val child = inner
            inner = PDFormXObject(doc).apply {
                bBox = PDRectangle(0f, 0f, 10f, 10f)
                resources = PDResources().apply { put(COSName.getPDFName("F"), child) }
                stream.createOutputStream().use { out -> repeat(fanOut) { out.write("q /F Do Q\n".toByteArray()) } }
            }
        }
        page.resources = PDResources().apply { put(COSName.getPDFName("F"), inner) }
        PDPageContentStream(doc, page).use { it.drawForm(inner) }
        ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
    }

    /**
     * A tiny PNG whose header claims a picture [w] by [h] (a decompression bomb's opening): its data is a few bytes, so
     * only reading the size first keeps it from costing w × h × 4 bytes. [filled]: every row there (all black), a
     * real picture that takes a while to read, in a file of a few hundred KB.
     */
    fun bombPng(w: Int = 100_000, h: Int = 100_000, filled: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        data.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, body: ByteArray) {
            data.writeInt(body.size)
            val t = type.toByteArray(Charsets.ISO_8859_1)
            data.write(t)
            data.write(body)
            data.writeInt(CRC32().apply { update(t); update(body) }.value.toInt())
        }
        val ihdr = ByteArrayOutputStream().also { b ->
            DataOutputStream(b).apply { writeInt(w); writeInt(h); writeByte(8); writeByte(2); writeByte(0); writeByte(0); writeByte(0) }
        }.toByteArray()
        chunk("IHDR", ihdr)
        val idat = if (!filled) java.util.zip.Deflater().run { setInput(ByteArray(64)); finish(); val b = ByteArray(128); val n = deflate(b); b.copyOf(n) }
        else ByteArrayOutputStream().also { b -> java.util.zip.DeflaterOutputStream(b).use { z -> val row = ByteArray(1 + w * 3); repeat(h) { z.write(row) } } }.toByteArray()
        chunk("IDAT", idat)
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    /** A JPEG's start with an EXIF block giving [orientation], in Motorola (big-endian) or Intel byte order. */
    fun exifHead(orientation: Int, intel: Boolean = false): ByteArray {
        val tiff = ByteArrayOutputStream()
        fun u16(v: Int) = if (intel) tiff.write(byteArrayOf(v.toByte(), (v shr 8).toByte())) else tiff.write(byteArrayOf((v shr 8).toByte(), v.toByte()))
        fun u32(v: Int) = if (intel) { u16(v and 0xffff); u16(v ushr 16) } else { u16(v ushr 16); u16(v and 0xffff) }
        tiff.write((if (intel) "II" else "MM").toByteArray())
        u16(42)
        u32(8)
        u16(2) // two entries: something else first, then the orientation
        u16(0x010F); u16(2); u32(1); u32(0)
        u16(0x0112); u16(3); u32(1); u16(orientation); u16(0)
        u32(0)
        val app1 = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + tiff.toByteArray()
        val len = app1.size + 2
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()) + app1 +
            byteArrayOf(0xFF.toByte(), 0xDA.toByte())
    }
}
