package org.liberationdata.mail.gmail

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Made-up MIME trees in Gmail's format=full shape. */
object Parts {
    private val json = jacksonObjectMapper()
    fun b64(s: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))
    fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun part(
        partId: String,
        mimeType: String,
        filename: String = "",
        headers: Map<String, String> = emptyMap(),
        data: String? = null,
        attachmentId: String? = null,
        size: Long? = null,
        parts: List<Map<String, Any?>>? = null,
    ): Map<String, Any?> = buildMap {
        put("partId", partId)
        put("mimeType", mimeType)
        put("filename", filename)
        put("headers", headers.map { (k, v) -> mapOf("name" to k, "value" to v) })
        put("body", buildMap {
            put("size", size ?: data?.length?.toLong() ?: 0L)
            if (data != null) put("data", b64(data))
            if (attachmentId != null) put("attachmentId", attachmentId)
        })
        if (parts != null) put("parts", parts)
    }

    fun tree(p: Map<String, Any?>): JsonNode = json.valueToTree(p)
}

class MimeTest {
    @Test
    fun `a plain message is its text`() {
        val c = Mime.walk(Parts.tree(Parts.part("", "text/plain", data = "Hello there", headers = mapOf("Content-Type" to "text/plain; charset=UTF-8"))))
        assertEquals("Hello there", c.text)
        assertNull(c.html)
        assertTrue(c.attachments.isEmpty())
    }

    @Test
    fun `nested multiparts give the text, the HTML, inline pictures and files`() {
        val tree = Parts.part(
            "", "multipart/mixed",
            parts = listOf(
                Parts.part(
                    "0", "multipart/related",
                    parts = listOf(
                        Parts.part(
                            "0.0", "multipart/alternative",
                            parts = listOf(
                                Parts.part("0.0.0", "text/plain", data = "Plain words"),
                                Parts.part("0.0.1", "text/html", data = """<p>Rich <img src="cid:logo@x"></p>"""),
                            ),
                        ),
                        Parts.part("0.1", "image/png", filename = "logo.png", headers = mapOf("Content-ID" to "<logo@x>", "Content-Disposition" to "inline"), attachmentId = "A1", size = 2000),
                    ),
                ),
                Parts.part("1", "application/pdf", filename = "Report.pdf", headers = mapOf("Content-Disposition" to "attachment; filename=\"Report.pdf\""), attachmentId = "A2", size = 48000),
                // A picture marked inline that the HTML never shows: listed as a file, as a phone sends photos.
                Parts.part("2", "image/jpeg", filename = "IMG_1.jpg", headers = mapOf("Content-Disposition" to "inline", "Content-ID" to "<p1>"), attachmentId = "A3", size = 900000),
            ),
        )
        val c = Mime.walk(Parts.tree(tree))
        assertEquals("Plain words", c.text)
        assertEquals("""<p>Rich <img src="cid:logo@x"></p>""", c.html)
        assertEquals(listOf("logo.png", "Report.pdf", "IMG_1.jpg"), c.attachments.map { it.name })
        assertEquals(listOf(true, false, false), c.attachments.map { it.inline })
        assertEquals(listOf("0.1", "1", "2"), c.attachments.map { it.partId })
        assertEquals(listOf("A1", "A2", "A3"), c.attachments.map { it.attachmentId })
        assertEquals(48000L, c.attachments[1].size)
        assertEquals("logo@x", c.attachments[0].contentId)
    }

    @Test
    fun `a text part that is an attachment is a file, and text parts in a row are joined`() {
        val tree = Parts.part(
            "", "multipart/mixed",
            parts = listOf(
                Parts.part("0", "text/plain", data = "First"),
                Parts.part("1", "text/plain", filename = "notes.txt", headers = mapOf("Content-Disposition" to "attachment"), data = "file text"),
                Parts.part("2", "text/plain", data = "Second"),
                Parts.part("3", "text/plain", headers = mapOf("Content-Disposition" to "attachment"), attachmentId = "A9", size = 10),
            ),
        )
        val c = Mime.walk(Parts.tree(tree))
        assertEquals("First\n\nSecond", c.text)
        assertEquals(listOf("notes.txt", "attachment"), c.attachments.map { it.name })
        // A small file Gmail sent in the message carries its bytes.
        assertEquals("file text", c.attachments[0].data?.toString(Charsets.UTF_8))
    }

    @Test
    fun `a large body part is left to fetch by its attachmentId`() {
        val c = Mime.walk(Parts.tree(Parts.part("", "text/html", attachmentId = "BIG", size = 9_000_000, headers = mapOf("Content-Type" to "text/html; charset=\"iso-8859-1\""))))
        assertNull(c.html)
        assertEquals(listOf(PendingText("", true, "BIG", "text/html; charset=\"iso-8859-1\"")), c.pending)
    }

    @Test
    fun `charsets are honoured, and bad UTF-8 reads as Latin-1`() {
        assertEquals("café", Mime.decodeText("café".toByteArray(Charsets.ISO_8859_1), "ISO-8859-1"))
        assertEquals("café", Mime.decodeText("café".toByteArray(Charsets.UTF_8), null))
        assertEquals("café", Mime.decodeText("café".toByteArray(Charsets.ISO_8859_1), null))
        assertEquals("café", Mime.decodeText("café".toByteArray(Charsets.UTF_8), "x-unknown"))
        // Japanese mail's usual charset, from jdk.charsets: the packaged runtime's check is electron/RuntimeCharsets.java (#758).
        assertEquals("日本語", Mime.decodeText("日本語".toByteArray(charset("ISO-2022-JP")), "iso-2022-jp"))
    }

    @Test
    fun `file names from the headers, by RFC 2231 and its continuations, RFC 2047, and Content-Type name`() {
        assertEquals("€ rates.pdf", Mime.fileName("", "attachment; filename*=UTF-8''%E2%82%AC%20rates.pdf", null))
        assertEquals("€ rates.pdf", Mime.fileName("", "attachment;\r\n filename*0*=UTF-8''%E2%82%AC%20ra;\r\n filename*1*=tes.pdf", null))
        assertEquals("long name here.txt", Mime.fileName("", "attachment; filename*0=\"long name \"; filename*1=\"here.txt\"", null))
        assertEquals("Über.pdf", Mime.fileName("", "attachment; filename=\"=?UTF-8?B?w5xiZXIucGRm?=\"", null))
        assertEquals("plan.doc", Mime.fileName("", null, "application/msword; name=\"plan.doc\""))
        assertEquals("a;b.txt", Mime.fileName("", "attachment; filename=\"a;b.txt\"; size=3", null))
        // Gmail's own decoded name wins, and a path is never kept.
        assertEquals("Q4.pdf", Mime.fileName("Q4.pdf", "attachment; filename=other.pdf", null))
        assertEquals("passwd", Mime.fileName("../../etc/passwd", null, null))
        assertNull(Mime.fileName("", "inline", "image/png"))
    }

    @Test
    fun `plain text beside the HTML, not another form of it, is told apart, from Gmail and IMAP alike (#157)`() {
        val html = "text/html" to "<p>Hi</p>"
        fun mixed(vararg parts: Pair<String, String>) = "multipart/mixed" to parts.toList()
        val both = "multipart/alternative" to listOf("text/plain" to "Hi", html)
        for ((parts, apart) in listOf(
            mixed(html, "text/plain" to "Sent with a footer") to true,
            mixed(html, "text/plain" to "\r\n ") to false,
            mixed("text/plain" to "Hi", "text/plain" to "More") to false,
            both to false,
        )) {
            val gmail = Parts.part("", parts.first, parts = parts.second.mapIndexed { i, (type, data) -> Parts.part("$i", type, data = data) })
            assertEquals(apart, Mime.walk(Parts.tree(gmail)).textApart, "$parts")
            val body = jakarta.mail.internet.MimeMultipart(parts.first.substringAfter('/'))
            for ((type, data) in parts.second) body.addBodyPart(jakarta.mail.internet.MimeBodyPart().apply { setContent(data, type); setHeader("Content-Type", type) })
            val imap = jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(java.util.Properties())).apply { setContent(body); saveChanges() }
            assertEquals(apart, MimeParts.walk(imap).textApart, "$parts")
        }
        // The usual draft with a file: its text in both forms, in one part of it.
        val usual = Parts.part("", "multipart/mixed", parts = listOf(
            Parts.part("0", "multipart/alternative", parts = listOf(Parts.part("0.0", "text/plain", data = "Hi"), Parts.part("0.1", "text/html", data = "<p>Hi</p>"))),
            Parts.part("1", "application/pdf", filename = "plan.pdf", attachmentId = "A", size = 5),
        ))
        assertEquals(false, Mime.walk(Parts.tree(usual)).textApart)
        // An alternative without HTML is no other form of the HTML beside it: its words show nowhere.
        val textOnly = Parts.part("", "multipart/mixed", parts = listOf(Parts.part("0", "multipart/alternative", parts = listOf(Parts.part("0.0", "text/plain", data = "Hi"))), Parts.part("1", "text/html", data = "<p>A footer</p>")))
        assertEquals(true, Mime.walk(Parts.tree(textOnly)).textApart)
        val imap = "Content-Type: multipart/mixed; boundary=b\r\n\r\n--b\r\nContent-Type: multipart/alternative; boundary=c\r\n\r\n--c\r\nContent-Type: text/plain\r\n\r\nHi\r\n--c--\r\n--b\r\nContent-Type: text/html\r\n\r\n<p>A footer</p>\r\n--b--\r\n"
        assertEquals(true, MimeParts.walk(jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(java.util.Properties()), imap.byteInputStream())).textApart)
        // As Apple Mail writes a file among the words: its HTML a level further in, still the text's other form.
        val among = Parts.part("", "multipart/alternative", parts = listOf(Parts.part("0", "text/plain", data = "Hi"), Parts.part("1", "multipart/mixed", parts = listOf(Parts.part("1.0", "text/html", data = "<p>Hi</p>"), Parts.part("1.1", "application/pdf", filename = "plan.pdf", attachmentId = "A", size = 5)))))
        assertEquals(false, Mime.walk(Parts.tree(among)).textApart)
        // An empty text part, which Gmail gives without data or an id to fetch it by, has no words.
        val empty = Parts.part("", "multipart/mixed", parts = listOf(Parts.part("0", "text/html", data = "<p>Hi</p>"), Parts.part("1", "text/plain")))
        assertEquals(false, Mime.walk(Parts.tree(empty)).textApart)
        // Large, its HTML or its text still to be fetched: told all the same.
        val large = Parts.part("", "multipart/mixed", parts = listOf(Parts.part("0", "text/html", attachmentId = "H", size = 9), Parts.part("1", "text/plain", attachmentId = "T", size = 9)))
        assertEquals(true, Mime.walk(Parts.tree(large)).textApart)
    }

    @Test
    fun `an unnamed file gets a name from its type`() {
        val c = Mime.walk(Parts.tree(Parts.part("", "multipart/mixed", parts = listOf(Parts.part("0", "text/plain", data = "x"), Parts.part("1", "image/png", attachmentId = "A", size = 5)))))
        assertEquals("image.png", c.attachments.single().name)
    }
}
