package org.liberationdata.mail.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * How a To or Cc field is read before a message goes, by the table Compose's own check reads too (src/addresses.ts,
 * addresses.test.ts, #235): Compose says of an entry what the service would, before its window closes.
 */
class AddressCasesTest {
    private data class Case(val field: String, val emails: List<String>, val bad: List<String>)
    private data class Recipient(val to: String, val cc: String, val bcc: String = "", val emails: List<String>)
    private data class Strange(val entry: String, val why: String)
    private data class Table(val about: String, val aboutAround: String, val unseen: String, val quotes: String, val cases: List<Case>, val aboutStrange: String, val strange: List<Strange>, val aboutRecipients: String, val noOne: String, val recipients: List<Recipient>)

    private val table: Table = jacksonObjectMapper().readValue(javaClass.getResource("/address-cases.json")!!)

    @Test
    fun `each field is read as the table says, who it goes to or the first entry that is not an address`() {
        assertTrue(table.cases.size > 10)
        for (case in table.cases) {
            if (case.bad.isEmpty()) {
                assertEquals(case.emails, Addresses.parse(case.field).map { it.email }, case.field)
            } else {
                val e = assertFailsWith<IllegalArgumentException>(case.field) { Addresses.parse(case.field) }
                assertEquals("not an email address: ${case.bad.first()}", e.message, case.field)
            }
            // A draft's copy keeps the entries that are addresses alone.
            assertEquals(case.emails, Addresses.lenient(case.field).map { it.email }, case.field)
        }
    }

    @Test
    fun `each mark copied around an address is taken off its ends, and one that doesn't show inside it makes it none (#776)`() {
        assertTrue(table.unseen.length > 10 && table.quotes.length > 10)
        for (c in table.unseen + table.quotes) {
            assertEquals(listOf("ada@example.org"), Addresses.parse("${c}ada@example.org$c").map { it.email }, "U+%04X".format(c.code))
            assertEquals(listOf("ada@example.org"), Addresses.parse("Ada <${c}ada@example.org$c>").map { it.email }, "U+%04X".format(c.code))
        }
        for (c in table.unseen) assertFailsWith<IllegalArgumentException>("U+%04X".format(c.code)) { Addresses.parse("ad${c}a@example.org") }
    }

    @Test
    fun `an entry with a character Mail doesn't know, or one for private use, is refused with the reason the table says (#797)`() {
        assertTrue(table.strange.size > 3)
        for ((entry, why) in table.strange) {
            assertFailsWith<IllegalArgumentException>(entry) { Addresses.parse(entry) }
            assertEquals(why, Addresses.whyNot(entry), entry)
        }
        // The last is 255 long, one too many, though 254 with a plain letter for its astral character.
        for (entry in listOf("ada", "ad\u200ba@example.org", "ada\uE000", "a\u200bd\uE000a@example.org", "Ada \u2067 <a\uE000da@example.org>", "ada@example.org", "a".repeat(241) + "\uDBFF\uDFFD@example.org",
            // A joiner in a domain of plain letters, before the @, or beside something else that is wrong (#798).
            "ada@exam\u200Cple.org", "ad\u200Da@example.org", "a\u200Bda@\u0646\u0627\u0645\u0647\u200C\u0627\u06CC.example", "ada@exam\u200Cple.\u0646\u0627\u0645\u0647\u200C\u0627\u06CC.example")) assertEquals(null, Addresses.whyNot(entry), entry)
    }

    @Test
    fun `a semicolon in a quoted name or a comment is sent as typed, as Compose shows it (#776)`() {
        assertEquals("Reed; Priya", Addresses.parse("\"Reed; Priya\" <priya@example.net>").single().name)
        assertEquals("Reed; Priya", Addresses.lenient("priya@example.net (Reed; Priya)").single().name)
    }

    @Test
    fun `a long paste is read in time - a link's scheme is looked for once an entry, not at each colon after it (#776)`() {
        val started = System.nanoTime()
        assertEquals(emptyList(), Addresses.lenient("\u200B".repeat(100_000) + "mailto:" + ":".repeat(100_000)))
        assertTrue(System.nanoTime() - started < 2_000_000_000L, "${(System.nanoTime() - started) / 1_000_000} ms")
    }

    @Test
    fun `To, Cc and Bcc are read together, someone in any enough, as the table says (#248, #254)`() {
        assertTrue(table.recipients.any { it.to.isBlank() && it.emails.isNotEmpty() })
        assertTrue(table.recipients.any { it.to.isBlank() && it.cc.isBlank() && it.emails.isNotEmpty() })
        for (case in table.recipients) {
            val request = SendRequest(to = case.to, cc = case.cc, bcc = case.bcc, subject = "", text = "", html = "")
            if (case.emails.isEmpty()) {
                val e = assertFailsWith<SendRefusedException>(case.toString()) { request.recipients() }
                assertEquals(table.noOne, e.message, case.toString())
            } else {
                val read = request.recipients()
                assertEquals(case.emails, read.everyone.map { it.email }, case.toString())
            }
        }
    }
}
