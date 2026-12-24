package org.liberationdata.mail.pictures

import org.liberationdata.mail.store.Drawn
import org.liberationdata.mail.store.MailStore
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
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
        for (d in listOf("gmail.com", "yahoo.co.uk", "yahoo.com", "outlook.com", "hotmail.fr", "icloud.com", "proton.me", "mail.gmx.de", "qq.com")) assertNull(key(d), d)
        // Only a provider's own name: not one that starts like it.
        assertEquals("yahooish.example", key("yahooish.example"))
        for (d in listOf("", "localhost", "a b.example", "x/../y.example", "x?y.example", "é.example", "${"a".repeat(260)}.example")) assertNull(key(d), d)
        assertEquals("https://icons.duckduckgo.com/ip3/example.net.ico", DomainIcons.url("example.net").toString())
    }

    private fun image(size: Int, colour: Color?) = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB).also { i ->
        if (colour != null) i.createGraphics().run { color = colour; fillRect(size / 4, size / 4, size / 2, size / 2); dispose() }
    }

    private fun png(i: BufferedImage) = ByteArrayOutputStream().also { ImageIO.write(i, "png", it) }.toByteArray()

    /** [i] as an icon holds it without PNG: 32 bits a dot, bottom row first, and its mask. */
    private fun dib(i: BufferedImage): ByteArray {
        val n = i.width
        val out = ByteBuffer.allocate(40 + n * n * 4 + (n + 31) / 32 * 4 * n).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(40).putInt(n).putInt(n * 2).putShort(1).putShort(32).putInt(0).putInt(0).putInt(0).putInt(0).putInt(0).putInt(0)
        for (y in n - 1 downTo 0) for (x in 0 until n) out.putInt(i.getRGB(x, y))
        return out.array()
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
        )) {
            val got = drawn(icon)
            assertEquals(32 to 32, got.width to got.height, what)
            val middle = Color(got.getRGB(16, 16))
            assertEquals(true, middle.red > 200 && middle.green < 60 && middle.blue < 60, "$what: $middle")
            assertEquals(true, Color(got.getRGB(1, 1)).let { it.red > 240 && it.green > 240 && it.blue > 240 }, what)
        }
        assertEquals(80, drawn(png(image(400, Color.RED))).width)
    }

    @Test
    fun `one that couldn't be made out, or is nothing, is none`() {
        for ((what, bytes) in listOf("white" to png(image(32, Color.WHITE)), "clear" to png(image(32, null)), "tiny" to png(image(8, Color.RED)), "empty" to ByteArray(0), "text" to "<html>".toByteArray(), "cut" to ico(32 to dib(image(32, Color.RED))).copyOf(60))) {
            assertEquals(Drawn.None, DomainIcons().draw(bytes), what)
        }
    }
}
