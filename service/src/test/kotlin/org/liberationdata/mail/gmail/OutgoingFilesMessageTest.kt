package org.liberationdata.mail.gmail

import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import java.nio.file.Files
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.util.Properties
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A message with files (#137), read back as a mail app reads it; and one without, as it always was. */
class OutgoingFilesMessageTest {
    private val dir = Files.createTempDirectory("outgoing-message-test")
    private val date = ZonedDateTime.parse("2026-12-17T09:30:00+10:00")

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() = dir.deleteRecursively()

    private var made = 0
    private fun file(name: String, content: ByteArray = "made-up".toByteArray(), type: String = "application/octet-stream", charset: String? = null): OutgoingFile {
        val path = Files.write(dir.resolve("f${++made}"), content)
        return OutgoingFile(name, type, charset, content.size.toLong(), MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }, path)
    }

    private fun message(vararg files: OutgoingFile) = OutgoingMessage(
        Address("me@example.com", "Alex Morgan"), listOf(Address("tess@example.org", "Tess Calder")), subject = "Re: Saturday",
        text = "Sounds good.\n\n> Are you in?", html = "<p>Sounds good.</p>", files = files.toList(),
    )

    private fun written(vararg files: OutgoingFile) = Outgoing.written(message(*files), date, boundary = "b")
    private fun read(mail: WrittenMail) = MimeMessage(Session.getInstance(Properties()), mail.open())
    private fun parts(mail: WrittenMail) = (read(mail).content as MimeMultipart).let { m -> (0 until m.count).map(m::getBodyPart) }

    @Test
    fun `without files it is byte for byte what it was`() {
        val was = """
            From: "Alex Morgan" <me@example.com>
            To: "Tess Calder" <tess@example.org>
            Subject: Re: Saturday
            Date: Thu, 17 Dec 2026 09:30:00 +1000
            MIME-Version: 1.0
            Content-Type: multipart/alternative; boundary="b"

            --b
            Content-Type: text/plain; charset=UTF-8
            Content-Transfer-Encoding: base64

            U291bmRzIGdvb2QuCgo+IEFyZSB5b3UgaW4/
            --b
            Content-Type: text/html; charset=UTF-8
            Content-Transfer-Encoding: base64

            PHA+U291bmRzIGdvb2QuPC9wPg==
            --b--
        """.trimIndent().replace("\n", "\r\n") + "\r\n"
        val mail = written()
        assertEquals(was, String(mail.bytes()))
        assertEquals(was, Outgoing.rfc5322(message(), date, boundary = "b"))
        assertEquals(was.length.toLong(), mail.size)
        assertFalse(mail.hasFiles)
    }

    @Test
    fun `files come after the words, in order, each as it was`() {
        val contents = listOf("plan".toByteArray(), ByteArray(0), Random(1).nextBytes(200_000))
        val mail = written(file("b.pdf", contents[0], "application/pdf"), file("empty.bin", contents[1]), file("a.zip", contents[2], "application/zip"))
        assertTrue(read(mail).contentType.startsWith("multipart/mixed"))
        val parts = parts(mail)
        // The same multipart/alternative as without files.
        assertTrue(parts[0].contentType.startsWith("multipart/alternative"))
        val alone = String(written().bytes()).substringAfter("\r\n\r\n")
        assertTrue("Content-Type: multipart/alternative; boundary=\"b\"\r\n\r\n$alone" in String(mail.bytes()))
        assertEquals(listOf("b.pdf", "empty.bin", "a.zip"), parts.drop(1).map { it.fileName })
        assertEquals(listOf("application/pdf", "application/octet-stream", "application/zip"), parts.drop(1).map { it.contentType.substringBefore(';') })
        for ((p, c) in parts.drop(1).zip(contents)) {
            assertEquals("attachment", p.disposition)
            assertContentEquals(c, p.inputStream.readAllBytes())
        }
    }

    @Test
    fun `its size is known before it is read, and every line is as long as mail allows`() {
        for (size in listOf(0, 1, 2, 3, 56, 57, 58, 114, 57 * 1024 - 1, 57 * 1024, 57 * 1024 + 1, 250_001)) {
            val mail = written(file("x.bin", Random(size).nextBytes(size)))
            val raw = mail.bytes()
            assertEquals(raw.size.toLong(), mail.size, "a file of $size")
            assertTrue(mail.whole)
            assertFalse(Regex("(?<!\r)\n|\r(?!\n)").containsMatchIn(String(raw)), "every line ends CRLF")
            assertTrue(String(raw).split("\r\n").all { it.length <= 76 || it.startsWith("Content-Type: multipart") })
            // The same bytes again, read one at a time.
            if (size < 200) assertContentEquals(raw, mail.open().use { i -> generateSequence { i.read().takeIf { it >= 0 } }.map { it.toByte() }.toList().toByteArray() })
        }
    }

    @Test
    fun `names in any language, with quotes, and very long, come back as they were, and none adds a header`() {
        val names = listOf(
            "Plan for Saturday.pdf", "Πρόγραμμα ταξιδιού Σαββάτου.pdf", "🗺️ 👩‍👩‍👧 map.png", "He said \"yes\" \\ maybe.txt", "a;b=c, d's 100%.txt", "=?UTF-8?Q?not_this?=.txt",
            "ж".repeat(296) + ".pdf", "x".repeat(296) + ".pdf",
        )
        val mail = written(*names.map { file(it) }.toTypedArray())
        val files = parts(mail).drop(1)
        assertEquals(names, files.map { it.fileName })
        // For a mail app that reads only Content-Type's name: RFC 2047's words there.
        assertEquals(names, files.map { p -> jakarta.mail.internet.MimeUtility.decodeText(jakarta.mail.internet.MimeUtility.unfold(jakarta.mail.internet.ContentType(p.contentType).getParameter("name"))) })
        val raw = String(mail.bytes())
        assertTrue(raw.all { it.code < 127 }, "only ASCII goes")
        assertTrue(raw.split("\r\n").all { it.length <= 78 })
        assertTrue("filename=\"Plan for Saturday.pdf\"" in raw)

        val sly = parts(written(file("a.txt\"\r\nBcc: eve@evil.example\r\n\r\nhello"))).last()
        assertEquals("a.txt\" Bcc: eve@evil.example hello", sly.fileName)
        assertNull(sly.getHeader("Bcc"))
    }

    @Test
    fun `text says its charset only when it is known, and a message kept as a file is sent as bytes`() {
        val types = parts(written(
            file("a.txt", "Καλημέρα".toByteArray(), "text/plain", "UTF-8"), file("b.csv", byteArrayOf(0x41, 0xE9.toByte()), "text/csv"),
            file("c.eml", "Subject: Hi\r\n\r\nHi".toByteArray(), "message/rfc822"),
        )).drop(1).map { it.contentType.replace(Regex("\\s+"), " ").substringBefore("; name") }
        assertEquals(listOf("text/plain; charset=UTF-8", "application/octet-stream", "application/octet-stream"), types)
    }

    @Test
    fun `a file gone, cut short, longer or changed stops it, with the file named, and it was never whole`() {
        fun broken(change: (OutgoingFile) -> Unit): WrittenMail {
            val f = file("Budget.xlsx", Random(7).nextBytes(150_000))
            val mail = written(f, file("after.txt"))
            change(f)
            return mail
        }
        for (change in listOf<(OutgoingFile) -> Unit>(
            { Files.delete(it.path) },
            { Files.write(it.path, Files.readAllBytes(it.path).copyOf(149_999)) },
            { Files.write(it.path, Files.readAllBytes(it.path) + 1) },
            { f -> Files.write(f.path, Files.readAllBytes(f.path).also { it[0] = (it[0] + 1).toByte() }) },
        )) {
            val mail = broken(change)
            val e = assertFailsWith<NotSentException> { mail.bytes() }
            assertEquals("“Budget.xlsx” isn't on this computer any more, or has changed since it was attached, so nothing was sent. Remove it and attach it again.", e.message)
            assertEquals(e, mail.failure)
            assertFalse(mail.whole)
        }
    }

    @Test
    fun `once it is said not to have gone, its end is never handed over`() {
        val mail = written(file("x.bin", Random(3).nextBytes(150_000)))
        val reading = mail.open()
        reading.readNBytes((mail.size - 1).toInt())
        assertTrue(mail.giveUp())
        assertFailsWith<java.io.IOException> { reading.read() }
        // Nor by a reading that only starts then.
        assertFailsWith<java.io.IOException> { mail.open().readAllBytes() }
        assertFalse(mail.whole)
        // Read to its end, it may have gone, and is past giving up.
        val gone = written(file("y.bin")).also { it.bytes() }
        assertFalse(gone.giveUp())
    }

    @Test
    fun `nothing is read past its time`() {
        val mail = written(file("x.bin", Random(3).nextBytes(150_000)))
        assertFailsWith<SendTooSlowException> { mail.open(until = System.nanoTime() - 1).readAllBytes() }
        assertFalse(mail.whole)
        assertEquals(mail.size, mail.open(until = System.nanoTime() + 60_000_000_000).readAllBytes().size.toLong())
        assertTrue(mail.whole)
        assertNull(mail.failure)
    }
}
