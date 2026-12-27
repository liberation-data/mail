package org.liberationdata.mail.gmail

import jakarta.mail.MessagingException
import jakarta.mail.internet.InternetHeaders
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeUtility
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A part's data read [MimeParts.PIECE] bytes at a time (#672): decoded whole across the pieces, whatever the encoding. */
class MimePartsBytesTest {
    private fun encoded(data: ByteArray, encoding: String): MimeBodyPart {
        val out = ByteArrayOutputStream()
        MimeUtility.encode(out, encoding).use { it.write(data) }
        val headers = InternetHeaders().apply {
            setHeader("Content-Type", "application/octet-stream")
            setHeader("Content-Transfer-Encoding", encoding)
        }
        return MimeBodyPart(headers, out.toByteArray())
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
}
