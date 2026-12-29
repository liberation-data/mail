package org.liberationdata.mail.contacts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What Mail takes from a card, in the forms address books write them. Everyone in them is made up. */
class VCardsTest {
    private fun card(vararg lines: String, eol: String = "\r\n") = VCards.parse((listOf("BEGIN:VCARD") + lines + "END:VCARD").joinToString(eol, postfix = eol))

    @Test
    fun `a card as iCloud writes it - 3_0, addresses in groups, a photo passed over`() {
        val photo = (1..3_000).joinToString("") { "\r\n " + "QUJD".repeat(18) }
        assertEquals(
            Card("Ada Lindqvist", listOf("Addie", "Northwind Bakery"), listOf("ada@example.org", "ada@work.example")),
            card(
                "VERSION:3.0", "PRODID:-//Apple Inc.//iCloud Web Address Book//EN", "N:Lindqvist;Ada;;;", "FN:Ada Lindqvist", "NICKNAME:Addie", "ORG:Northwind Bakery;Bread",
                "item1.EMAIL;type=INTERNET;type=pref:Ada@Example.org", "item1.X-ABLabel:_\$!<Home>!\$_", "EMAIL;type=INTERNET;type=WORK:ada@work.example", "PHOTO;ENCODING=b;TYPE=JPEG:$photo", "UID:1",
            ),
        )
    }

    @Test
    fun `4_0 - mailto, quoted parameters with colons and commas, several names`() {
        assertEquals(
            Card("Bo Åkesson", listOf("Bosse", "BÅ"), listOf("bo@example.org")),
            card("VERSION:4.0", "FN;LANGUAGE=sv:Bo Åkesson", "NICKNAME:Bosse,BÅ", "EMAIL;TYPE=\"home,x:y;z\";PREF=1:mailto:bo@example.org", eol = "\n"),
        )
    }

    @Test
    fun `lines folded anywhere, and what is escaped`() {
        assertEquals(Card("Lindqvist, Ada; \\ the baker", emptyList(), listOf("ada@example.org")), card("FN:Lindqvist\\, A\r\n da\\; \\\\\\nthe ba\r\n\tker", "EMA\r\n IL:ada@exam\r\n ple.org"))
        // An escaped separator doesn't part the name or the organisation.
        assertEquals(Card("Ada Berg; Lee", listOf("A;B"), emptyList()), card("N:Berg\\; Lee;Ada;;Dr.;", "ORG:A\\;B;C"))
        assertEquals(Card("Ada Maria Elena Berg", emptyList(), emptyList()), card("N:Berg;Ada;Maria,Elena;;"))
    }

    @Test
    fun `2_1's quoted-printable, with its own line breaks and character set`() {
        assertEquals(
            Card("Zoë Ångström-Lee", emptyList(), listOf("zoe@example.org")),
            card("VERSION:2.1", "FN;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:Zo=C3=AB =C3=85ngstr=C3=B6m=", "-Lee", "EMAIL;INTERNET;PREF:zoe@example.org"),
        )
        assertEquals("Zoë", card("FN;QUOTED-PRINTABLE;CHARSET=ISO-8859-1:Zo=EB")?.name)
        // Not the set it says it is, one no one knows, and an "=" that is only that.
        assertEquals("Zoë", card("FN;ENCODING=QUOTED-PRINTABLE;CHARSET=UTF-8:Zo=EB")?.name)
        assertEquals("Zoë", card("FN;ENCODING=QUOTED-PRINTABLE;CHARSET=made-up:Zo=C3=AB")?.name)
        assertEquals("a=b =ZZ", card("FN;ENCODING=QUOTED-PRINTABLE:a=3Db =ZZ")?.name)
    }

    @Test
    fun `a name from what there is - the whole one, its parts, a nickname, where they work`() {
        assertEquals("Ada Berg", card("FN:", "N:Berg;Ada;;;", "EMAIL:a@example.org")?.name)
        assertEquals("Addie", card("N:;;;;", "NICKNAME:Addie", "ORG:Northwind")?.name)
        assertEquals("Northwind", card("ORG:Northwind;Bread")?.name)
        assertNull(card("EMAIL:a@example.org")!!.name)
        assertEquals(200, card("FN:" + "x".repeat(9_000))!!.name!!.length)
        assertEquals("a b", card("FN:a\u0000\u0007 \tb")!!.name)
    }

    @Test
    fun `half a character, or a line break of another kind, is in no name`() {
        // Cut in the middle of an emoji, at the longest a line may be.
        val c = card("NICKNAME:" + "a".repeat(3_980) + ",Bo ${"\uD83D\uDC4B".repeat(20)}", "EMAIL:bo@example.org")!!
        for (n in listOf(c.name!!) + c.aliases) assertFalse(Regex("\\p{Cs}").containsMatchIn(n), n)
        assertEquals("Ada Berg", card("FN:Ada\u2028\u2029Berg")!!.name)
    }

    @Test
    fun `one vast card is read only so far`() {
        val text = "BEGIN:VCARD\nFN:Ada\nEMAIL:ada@example.org\n" + "EMAIL:x\n".repeat(2_000_000) + "EMAIL:last@example.org\nEND:VCARD"
        assertEquals(Card("Ada", emails = listOf("ada@example.org")), VCards.parse(text))
    }

    @Test
    fun `addresses Mail can't send to are left out, the rest of the card kept`() {
        assertEquals(listOf("ok@example.org"), card("FN:A", "EMAIL:", "EMAIL:not one", "EMAIL:a@b", "EMAIL:ok@example.org", "EMAIL:OK@example.org", "EMAIL:hid\u200Bden@example.org")!!.emails)
        assertEquals(50, card(*(1..500).map { "EMAIL:a$it@example.org" }.toTypedArray())!!.emails.size)
    }

    @Test
    fun `a group is no person, in either way of saying so`() {
        assertNull(card("VERSION:3.0", "FN:Choir", "X-ADDRESSBOOKSERVER-KIND:group", "X-ADDRESSBOOKSERVER-MEMBER:urn:uuid:1"))
        assertNull(card("VERSION:4.0", "KIND:group", "FN:Choir", "EMAIL:choir@example.org"))
        assertEquals("Ada", card("VERSION:4.0", "KIND:individual", "FN:Ada")?.name)
    }

    @Test
    fun `a contact list of Evolution's is no person, so none in it goes by its name`() {
        assertNull(card("VERSION:3.0", "FN:Choir", "X-EVOLUTION-LIST:TRUE", "EMAIL;X-EVOLUTION-DEST-HTML-MAIL=FALSE:ada@example.org", "EMAIL:Bo <bo@example.org>"))
        assertEquals(listOf("ada@example.org"), card("VERSION:3.0", "FN:Ada", "X-EVOLUTION-LIST:FALSE", "EMAIL:ada@example.org")?.emails)
    }

    @Test
    fun `a card in a card is not read, nor a second one after it`() {
        assertEquals(Card("Ada", emptyList(), emptyList()), card("FN:Ada", "AGENT:", "BEGIN:VCARD", "FN:Bo", "EMAIL:bo@example.org", "END:VCARD"))
        assertEquals("Ada", VCards.parse("BEGIN:VCARD\nFN:Ada\nEND:VCARD\nBEGIN:VCARD\nFN:Bo\nEND:VCARD")?.name)
    }

    @Test
    fun `what is no card, or is cut off, gives none and throws nothing`() {
        val whole = "BEGIN:VCARD\r\nVERSION:3.0\r\nitem1.EMAIL;TYPE=\"a;b\":ada@example.org\r\nFN;ENCODING=QUOTED-PRINTABLE:Zo=C3=\r\n=AB \\, \uD83D\uDC4B=\r\nN:a\\\r\nEND:VCARD"
        assertEquals(listOf("ada@example.org"), VCards.parse(whole)!!.emails)
        for (n in 0 until whole.length) assertNull(VCards.parse(whole.take(n)), "cut at $n")
        for (bad in listOf("", "\r", "END:VCARD", "<html>", ":::", "BEGIN:VCARD", "\"", "BEGIN:VCARD\n;;;\n=\n \n\"\n:\nFN\n\\\nEND", "END:VCARD\nBEGIN:VCARD\nEND:VCARD")) assertNull(VCards.parse(bad), bad)
        val random = java.util.Random(7)
        repeat(3_000) {
            val s = StringBuilder(whole)
            repeat(1 + random.nextInt(6)) { s.setCharAt(random.nextInt(s.length), "=\\;:,\"\r\n \t\u0000.AÅ\uD83D"[random.nextInt(15)]) }
            VCards.parse(s.toString())
        }
    }

    private fun photo(vararg lines: String) = VCards.withPhoto((listOf("BEGIN:VCARD", "VERSION:3.0", "FN:Ada", "EMAIL:ada@example.org") + lines + "END:VCARD").joinToString("\r\n", postfix = "\r\n"))!!.second

    @Test
    fun `a photo is given apart from the card - inline in each version's way, or where it is`() {
        val bytes = ByteArray(5000) { (it * 7).toByte() }
        val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val folded = b64.chunked(74).joinToString("\r\n ")
        for (line in listOf("PHOTO;ENCODING=b;TYPE=JPEG:$folded", "item1.PHOTO;ENCODING=BASE64;TYPE=JPEG:$folded", "PHOTO;JPEG;ENCODING=BASE64:$b64", "PHOTO:data:image/jpeg;base64,$folded", "PHOTO;MEDIATYPE=image/png:data:image/png;base64,$b64")) {
            val got = photo(line)
            assertTrue(got is CardPhoto.Inline && got.bytes.contentEquals(bytes), line)
        }
        assertEquals(CardPhoto.At("https://p42-contacts.icloud.com/1234567/photo/1"), photo("PHOTO;VALUE=uri:https://p42-contacts.icloud.com/1234567/photo/1"))
        assertEquals(CardPhoto.At("file:///home/ada/.local/share/evolution/addressbook/system/photos/pas-id-1"), photo("PHOTO;VALUE=uri:file:///home/ada/.local/share/evolution/addressbook/system/photos/pas-id-1"))
        assertEquals(CardPhoto.At("https://example.org/ada.jpg"), photo("PHOTO:https://example.org/ada.jpg"))
        // The first that is one.
        assertEquals(CardPhoto.At("https://example.org/b.jpg"), photo("PHOTO;ENCODING=b:", "PHOTO;VALUE=uri:https://example.org/b.jpg"))
        // None, or none Mail reads: no photo, and the card as ever.
        for (line in listOf("NOTE:no photo", "PHOTO:", "PHOTO:data:image/jpeg,%FF%D8", "PHOTO;ENCODING=b:!!!")) assertNull(photo(line), line)
        assertEquals("Ada", VCards.withPhoto("BEGIN:VCARD\r\nFN:Ada\r\nEMAIL:ada@example.org\r\nPHOTO:data:image/jpeg;base64,$b64\r\nEND:VCARD\r\n")!!.first.name)
    }

    @Test
    fun `a photo too large isn't read, and the card around it is`() {
        val huge = "QUJD".repeat(org.liberationdata.mail.store.Thumbnailer.PHOTO_BYTES / 3 + 1000)
        val read = VCards.withPhoto("BEGIN:VCARD\r\nFN:Ada\r\nPHOTO;ENCODING=b:$huge\r\nEMAIL:ada@example.org\r\nEND:VCARD\r\n")!!
        assertNull(read.second)
        assertEquals(Card("Ada", emptyList(), listOf("ada@example.org")), read.first)
    }
}
