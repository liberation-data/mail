package org.liberationdata.mail.pictures

import org.liberationdata.mail.store.Drawn
import org.liberationdata.mail.store.MailStore
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** What is asked for a domain's icon, and what is drawn of it: no network. */
class DomainIconsTest {
    private fun key(domain: String) = DomainIcons().keyOf(MailStore.Sender("jo@$domain", domain))

    @Test
    fun `it is asked for by the organisation's domain, and not at all for a mail provider's`() {
        assertEquals("example.net", key("example.net"))
        assertEquals("example.net", key("news.mail.example.net"))
        assertEquals("example.co.uk", key("post.example.co.uk"))
        for (d in listOf("gmail.com", "yahoo.co.uk", "yahoo.com", "outlook.com", "hotmail.fr", "icloud.com", "proton.me", "mail.gmx.de", "qq.com", "shop.onmicrosoft.com")) assertNull(key(d), d)
        // Only a provider's own name: not one that starts like it.
        assertEquals("yahooish.example", key("yahooish.example"))
        for (d in listOf("", "localhost", "a b.example", "x/../y.example", "x?y.example", "é.example", "${"a".repeat(260)}.example")) assertNull(key(d), d)
        assertEquals("https://icons.duckduckgo.com/ip3/example.net.ico", DomainIcons.url("example.net").toString())
    }

    @Test
    fun `nobody else is asked after it, and one blocked on the way hasn't answered`() {
        assertEquals(URI("https://icons.duckduckgo.com/x"), DomainIcons.itsOwn(URI("https://icons.duckduckgo.com/x")))
        for (other in listOf("http://icons.duckduckgo.com/x", "https://duckduckgo.com/x", "https://icons.duckduckgo.com.example.net/x", "https://example.net/x")) assertNull(DomainIcons.itsOwn(URI(other)), other)
        for (blocked in listOf("0.0.0.0", "127.0.0.1", "10.0.0.1")) {
            val at = { _: String -> listOf(InetAddress.getByName(blocked)) }
            assertEquals(Fetched.Failed, DomainIcons(at, { _, _ -> error("never asked") }).fetch("example.net"), blocked)
            assertEquals(Fetched.Failed, Gravatar(at, { _, _ -> error("never asked") }).fetch("cy@example.net"), blocked)
        }
    }

    private fun image(size: Int, colour: Color?) = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB).also { i ->
        if (colour != null) i.createGraphics().run { color = colour; fillRect(size / 4, size / 4, size / 2, size / 2); dispose() }
    }

    private fun png(i: BufferedImage) = ByteArrayOutputStream().also { ImageIO.write(i, "png", it) }.toByteArray()

    private fun header(n: Int, bits: Int) = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).putInt(40).putInt(n).putInt(n * 2).putShort(1).putShort(bits.toShort()).array()

    /** Which dots of [image]'s are clear: those around the middle half. */
    private fun mask(n: Int): ByteArray = (0 until n).map { y -> ByteArray((n + 31) / 32 * 4).also { row -> for (x in 0 until n) if (x !in n / 4 until n * 3 / 4 || y !in n / 4 until n * 3 / 4) row[x / 8] = (row[x / 8].toInt() or (0x80 shr x % 8)).toByte() } }.reduce(ByteArray::plus)

    /** [i] as an icon holds it without PNG: 32 bits a dot, bottom row first, and its mask; without [alpha], that alone says what is clear. */
    private fun dib(i: BufferedImage, alpha: Boolean = true): ByteArray {
        val n = i.width
        val out = ByteBuffer.allocate(n * n * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (y in n - 1 downTo 0) for (x in 0 until n) out.putInt(i.getRGB(x, y) and (if (alpha) -1 else 0xffffff))
        return header(n, 32) + out.array() + (if (alpha) ByteArray((n + 31) / 32 * 4 * n) else mask(n))
    }

    private fun ico(vararg some: Pair<Int, ByteArray>): ByteArray {
        val head = ByteBuffer.allocate(6 + 16 * some.size).order(ByteOrder.LITTLE_ENDIAN).putShort(0).putShort(1).putShort(some.size.toShort())
        var at = head.capacity()
        for ((size, bytes) in some) {
            head.put(size.toByte()).put(size.toByte()).put(0).put(0).putShort(1).putShort(32).putInt(bytes.size).putInt(at)
            at += bytes.size
        }
        return head.array() + some.map { it.second }.reduce(ByteArray::plus)
    }

    private fun drawn(bytes: ByteArray) = ImageIO.read(assertIs<Drawn.Made<ByteArray>>(DomainIcons().draw(bytes)).value.inputStream())

    @Test
    fun `the largest picture in an icon is drawn, on white, whichever way it is kept`() {
        val red = image(32, Color.RED)
        for ((what, icon) in listOf(
            "bitmaps" to ico(16 to dib(image(16, Color.BLUE)), 32 to dib(red)), "png" to ico(32 to png(red), 16 to png(image(16, Color.BLUE))), "no icon but a png" to png(red),
            "8 bits" to ico(32 to indexed(8)), "4 bits" to ico(32 to indexed(4)), "1 bit" to ico(32 to indexed(1)), "24 bits" to ico(32 to rgb()), "32 bits, by its mask" to ico(32 to dib(red, alpha = false)),
            "one outside the file" to ico(32 to dib(red), 48 to ByteArray(0)),
        )) {
            val got = drawn(icon)
            assertEquals(32 to 32, got.width to got.height, what)
            val middle = Color(got.getRGB(16, 16))
            assertEquals(true, middle.red > 200 && middle.green < 60 && middle.blue < 60, "$what: $middle")
            assertEquals(true, Color(got.getRGB(1, 1)).let { it.red > 240 && it.green > 240 && it.blue > 240 }, what)
        }
        assertEquals(80, drawn(png(image(400, Color.RED))).width)
        assertEquals(80, drawn(ico(32 to png(image(400, Color.RED)))).width, "by the PNG's own size, not the one it is listed as")
    }

    /** A 32 px bitmap of [bits] a dot, red in the middle, clear around it by its mask. */
    private fun indexed(bits: Int): ByteArray = bitmap(bits, 1 shl bits) { row, x, red -> if (red) row[x * bits / 8] = (row[x * bits / 8].toInt() or (1 shl (8 - bits - x * bits % 8))).toByte() }
    private fun rgb(): ByteArray = bitmap(24, 0) { row, x, red -> if (red) row[3 * x + 2] = -1 }

    private fun bitmap(bits: Int, colours: Int, dot: (ByteArray, Int, Boolean) -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(header(32, bits))
        // Colour 1 is red; the rest are blue.
        repeat(colours) { out.write(if (it == 1) byteArrayOf(0, 0, -1, 0) else byteArrayOf(-1, 0, 0, 0)) }
        for (y in 0 until 32) out.write(ByteArray((32 * bits + 31) / 32 * 4).also { row -> for (x in 0 until 32) dot(row, x, x in 8..23 && y in 8..23) })
        out.write(mask(32))
        return out.toByteArray()
    }

    @Test
    fun `an icon that isn't what it lists is no picture, and costs little`() {
        // A PNG of 20,000 px a side, listed as 32: refused by its own size.
        val huge = ByteArrayOutputStream().also { o ->
            val out = java.io.DataOutputStream(o)
            fun chunk(type: String, bytes: ByteArray) = (type.toByteArray() + bytes).let { b -> out.writeInt(bytes.size); out.write(b); out.writeInt(java.util.zip.CRC32().also { it.update(b) }.value.toInt()) }
            out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 13, 10, 26, 10))
            chunk("IHDR", ByteBuffer.allocate(13).putInt(20_000).putInt(20_000).put(1).put(0).put(0).put(0).put(0).array())
            chunk("IDAT", ByteArrayOutputStream().also { z -> java.util.zip.DeflaterOutputStream(z).use { it.write(ByteArray(20_000 * 2_501)) } }.toByteArray())
            chunk("IEND", ByteArray(0))
        }.toByteArray()
        val threads = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        // The least of a few: other threads' counts too.
        val cost = (1..5).minOf {
            val before = threads.totalThreadAllocatedBytes
            assertEquals(Drawn.None, DomainIcons().draw(ico(32 to huge)))
            threads.totalThreadAllocatedBytes - before
        }
        assertEquals(true, cost < 20_000_000, "$cost")
        val fine = dib(image(32, Color.RED))
        fun with(at: Int, value: Int) = ByteBuffer.wrap(fine.copyOf()).order(ByteOrder.LITTLE_ENDIAN).putInt(at, value).array()
        for ((what, bytes) in listOf("wide" to with(4, 100_000), "tall" to with(8, Int.MAX_VALUE), "upside down" to with(8, -64), "packed" to with(16, 1), "long header" to with(0, 1 shl 20), "cut" to fine.copyOf(600), "nothing" to ByteArray(0))) {
            assertEquals(Drawn.None, DomainIcons().draw(ico(32 to bytes)), what)
        }
        assertEquals(Drawn.None, DomainIcons().draw(ByteArray(30).also { it[2] = 1; it[4] = -1; it[5] = -1 }), "a list longer than the file")
        // Only an icon is read so: no attachment or person's picture is.
        assertEquals(Drawn.None, org.liberationdata.mail.store.Thumbnailer.small(ico(32 to fine), 80))
    }

    @Test
    fun `one that couldn't be made out, or is nothing, is none`() {
        for ((what, bytes) in listOf("white" to png(image(32, Color.WHITE)), "clear" to png(image(32, null)), "tiny" to png(image(8, Color.RED)), "empty" to ByteArray(0), "text" to "<html>".toByteArray(), "cut" to ico(32 to dib(image(32, Color.RED))).copyOf(60))) {
            assertEquals(Drawn.None, DomainIcons().draw(bytes), what)
        }
    }
}
