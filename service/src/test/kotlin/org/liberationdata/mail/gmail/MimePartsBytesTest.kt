package org.liberationdata.mail.gmail

import jakarta.mail.MessagingException
import jakarta.mail.Session
import jakarta.mail.internet.InternetHeaders
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeUtility
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A part's data read [MimeParts.PIECE] bytes at a time (#672): decoded whole across the pieces, whatever the encoding; an
 * encoding Jakarta Mail doesn't know gives the data as it is (#686).
 */
class MimePartsBytesTest {
    private fun encoded(data: ByteArray, encoding: String, header: String = encoding): MimeBodyPart {
        val out = ByteArrayOutputStream()
        MimeUtility.encode(out, encoding).use { it.write(data) }
        return part(out.toByteArray(), header)
    }

    private fun part(content: ByteArray, encoding: String): MimeBodyPart {
        val headers = InternetHeaders().apply {
            setHeader("Content-Type", "application/octet-stream")
            setHeader("Content-Transfer-Encoding", encoding)
        }
        return MimeBodyPart(headers, content)
    }

    /**
     * Bytes of every value but CR and LF (quoted-printable keeps line breaks as text's), with runs it escapes and runs it
     * keeps, so pieces end inside both.
     */
    private val data = ByteArray(3 * MimeParts.PIECE + 777) { i ->
        if (i / 1000 % 2 == 0) (i % 256).let { if (it == 10 || it == 13) 0 else it }.toByte() else ('a' + i % 26).code.toByte()
    }

    @Test
    fun `base64 and quoted-printable come whole when read in pieces, and between runs after each full one`() {
        for (encoding in listOf("base64", "quoted-printable", "binary")) {
            var between = 0
            assertContentEquals(data, MimeParts.bytes(encoded(data, encoding)) { between++ }, encoding)
            assertEquals(data.size / MimeParts.PIECE, between, encoding)
        }
    }

    @Test
    fun `what between throws ends the read`() {
        var between = 0
        assertFailsWith<MessagingException> { MimeParts.bytes(encoded(data, "base64")) { if (++between == 2) throw MessagingException("closed") } }
        assertEquals(2, between)
    }

    @Test
    fun `known encodings decode, whatever their case and spaces around them`() {
        for ((encoding, header) in listOf(
            "base64" to "base64", "base64" to " Base64 ", "base64" to "BASE64",
            "quoted-printable" to "Quoted-Printable", "quoted-printable" to "quoted-printable ",
            "binary" to "binary", "binary" to "Binary", "uuencode" to "x-uuencode",
        )) {
            assertContentEquals(data, MimeParts.bytes(encoded(data, encoding, header)), header)
            assertEquals(false, MimeParts.unknownEncoding(encoded(data, encoding, header)), header)
        }
        val text = "Plain words,\r\nline by line.\r\n".toByteArray()
        for (header in listOf("7bit", "8bit", " 7BIT ", "8Bit")) assertContentEquals(text, MimeParts.bytes(part(text, header)), header)
    }

    @Test
    fun `a file in an encoding Jakarta Mail doesn't know comes as it is (#686)`() {
        for (header in listOf("x-made-up", " X-Made-Up ")) {
            var between = 0
            assertContentEquals(data, MimeParts.bytes(part(data, header)) { between++ }, header)
            assertEquals(data.size / MimeParts.PIECE, between, header)
        }
    }

    @Test
    fun `a body and a file in an unknown encoding come as they are from a whole message's MIME (#686)`() {
        val mime = (
            "From: tess@example.com\r\nTo: ada@example.org\r\nSubject: Odd\r\nMIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=b\r\n\r\n" +
                "--b\r\nContent-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: x-made-up\r\n\r\nThe words, as they came.\r\n" +
                "--b\r\nContent-Type: application/octet-stream; name=odd.bin\r\nContent-Disposition: attachment; filename=odd.bin\r\n" +
                "Content-Transfer-Encoding: x-made-up\r\n\r\nRAW-FILE-BYTES\r\n--b--\r\n"
            ).toByteArray()
        val message = MimeMessage(Session.getInstance(Properties()), mime.inputStream())
        val content = MimeParts.walk(message)
        assertEquals("The words, as they came.", content.text?.trim())
        val file = content.attachments.single()
        assertEquals("odd.bin", file.name)
        assertContentEquals("RAW-FILE-BYTES".toByteArray(), MimeParts.bytes(MimeParts.find(message, file.partId)!!))
    }

    @Test
    fun `an encoding given as it is, as an IMAP server's BODYSTRUCTURE gives it, is asked of Jakarta Mail as it is (#686)`() {
        for (encoding in listOf(" base64 ", "")) {
            val part = object : MimeBodyPart(InternetHeaders().apply { setHeader("Content-Type", "application/octet-stream") }, data) {
                override fun getEncoding() = encoding
            }
            assertContentEquals(data, MimeParts.bytes(part), "'$encoding'")
        }
    }

    @Test
    fun `an encoding header Jakarta Mail can't parse is unknown too, and the data comes as it is (#686)`() {
        for (header in listOf("\"base64", "(base64")) assertContentEquals(data, MimeParts.bytes(part(data, header)), header)
    }

    @Test
    fun `a part gone from the server while its encoding is asked throws, not read as unknown (#686)`() {
        val part = object : MimeBodyPart(InternetHeaders().apply { setHeader("Content-Type", "application/octet-stream") }, data) {
            override fun getEncoding(): String = throw jakarta.mail.MessageRemovedException("expunged")
        }
        assertFailsWith<jakarta.mail.MessageRemovedException> { MimeParts.bytes(part) }
    }

    @Test
    fun `a message of one part in an unknown encoding comes as it is (#686)`() {
        val mime = "Content-Type: text/plain\r\nContent-Transfer-Encoding: x-made-up\r\n\r\nThe words, as they came."
        val message = MimeMessage(Session.getInstance(Properties()), mime.byteInputStream())
        assertEquals("The words, as they came.", MimeParts.walk(message).text)
    }

    /** A part whose data stops [after] bytes in, as a dropped connection does. */
    private fun dropping(content: ByteArray, encoding: String, after: Int) = object : MimeBodyPart(
        InternetHeaders().apply {
            setHeader("Content-Type", "application/octet-stream")
            setHeader("Content-Transfer-Encoding", encoding)
        },
        content,
    ) {
        override fun getContentStream(): InputStream = object : InputStream() {
            var at = 0
            override fun read(): Int = if (at >= after) throw IOException("connection dropped") else content[at++].toInt() and 0xff
        }
    }

    @Test
    fun `a read that fails part way throws, in a known encoding or an unknown one, and gives no part of the data`() {
        val base64 = ByteArrayOutputStream().also { out -> MimeUtility.encode(out, "base64").use { it.write(data) } }.toByteArray()
        for ((content, encoding) in listOf(base64 to "base64", data to "x-made-up", data to "binary")) {
            assertFailsWith<IOException>(encoding) { MimeParts.bytes(dropping(content, encoding, MimeParts.PIECE + 100)) }
        }
    }
}
