package org.liberationdata.mail.contacts

import org.liberationdata.mail.imap.ImapRequest
import org.liberationdata.mail.imap.ImapSettings
import org.liberationdata.mail.imap.Presets
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Reading address books, against a made-up server in iCloud's shape and Zoho's: never a real one. */
class CardDavTest {
    private val open = ArrayList<FakeCardDav>()
    private fun fake(icloud: Boolean = true) = FakeCardDav(icloud).also { open += it }

    @AfterTest
    fun stop() = open.forEach { it.close() }

    private fun place(service: String, region: String? = null): CardDavPlace = CardDavPlace.of(settings(service, region))!!
    private val iCloud = place(Presets.ICLOUD)
    private val zoho = place(Presets.ZOHO, "eu")

    private fun read(s: FakeCardDav, kept: Map<String, KeptBook> = emptyMap(), at: CardDavPlace = iCloud, password: String = s.password, http: DavHttp = s.http()): Map<String, KeptBook> =
        CardDav(at, s.user, password, http).read(kept) {}

    private fun names(books: Map<String, KeptBook>) = books.values.flatMap { it.cards.values }.mapNotNull { it.card?.name }.sorted()
    private fun FakeCardDav.kinds() = asked.map { a -> "${a.method} ${if (a.method == "PROPFIND") a.depth else Regex("<[DC]:(\\S+)").find(a.body)!!.groupValues[1]}" }.also { asked.clear() }
    private fun fails(kind: ContactsException.Kind, block: () -> Unit) = assertFailsWith<ContactsException> { block() }.also { assertEquals(kind, it.kind, it.message) }

    @Test
    fun `iCloud's shape - from its root to the account's own host, and the cards`() {
        val s = fake()
        s.put("1.vcf", "Ada Lindqvist", "ada@example.org", "ada@work.example")
        s.put("2.vcf", "BEGIN:VCARD\r\nFN:Choir\r\nX-ADDRESSBOOKSERVER-KIND:group\r\nEND:VCARD\r\n")
        s.put("3.vcf", "not a card")
        val books = read(s)
        assertEquals(setOf(s.book), books.keys)
        assertEquals(listOf(Card("Ada Lindqvist", emptyList(), listOf("ada@example.org", "ada@work.example")), null, null), books.getValue(s.book).cards.values.map { it.card })
        assertEquals(setOf("contacts.icloud.com", "p42-contacts.icloud.com"), s.asked.map { it.host }.toSet())
        assertEquals(listOf("PROPFIND 0", "PROPFIND 0", "PROPFIND 1", "PROPFIND 1", "REPORT addressbook-multiget"), s.kinds())
    }

    @Test
    fun `Zoho's shape - at the account's data centre, the address in its places`() {
        val s = fake(icloud = false)
        s.put("1.vcf", "Bo & Co <Åkesson>", "bo@example.org")
        assertEquals(listOf("Bo & Co <Åkesson>"), names(read(s, at = zoho)))
        assertEquals(setOf("contacts.zoho.eu"), s.asked.map { it.host }.toSet())
        // Its own address first; the well-known one when that gives nothing, through its redirect.
        s.answer = { a -> if (a.path == "/carddav" && s.asked.size == 1) FakeCardDav.Reply(404) else null }
        s.asked.clear()
        assertEquals(1, names(read(s, at = zoho)).size)
        assertEquals(listOf("/carddav", "/.well-known/carddav", "/carddav"), s.asked.take(3).map { it.path })
    }

    @Test
    fun `nothing changed is three small questions, and then only what did is read`() {
        val s = fake()
        (1..120).forEach { s.put("$it.vcf", "Person $it", "p$it@example.org") }
        val first = read(s)
        assertEquals(120, names(first).size)
        s.kinds()
        assertEquals(first, read(s, first))
        assertEquals(listOf("PROPFIND 0", "PROPFIND 0", "PROPFIND 1"), s.kinds())
        s.put("7.vcf", "Person Seven", "seven@example.org")
        s.put("new.vcf", "Someone New", "new@example.org")
        s.remove("8.vcf")
        val next = read(s, first)
        assertEquals(listOf("PROPFIND 0", "PROPFIND 0", "PROPFIND 1", "REPORT sync-collection", "REPORT addressbook-multiget"), s.asked.also { assertEquals(2, Regex("<D:href>").findAll(it.last().body).count()) }.let { s.kinds() })
        assertEquals(120, names(next).size)
        assertTrue("Person Seven" in names(next) && "Someone New" in names(next) && "Person 8" !in names(next) && "Person 7" !in names(next))
    }

    @Test
    fun `changes come a page at a time, and a token no longer good means the list again`() {
        val s = fake()
        s.put("1.vcf", "Ada", "ada@example.org")
        val first = read(s)
        (2..6).forEach { s.put("$it.vcf", "Person $it", "p$it@example.org") }
        s.page = 2
        assertEquals(6, names(read(s, first)).size)
        s.page = Int.MAX_VALUE
        s.forgottenBefore = 100
        s.kinds()
        assertEquals(6, names(read(s, first)).size)
        // Only those not known are read, by their etags.
        assertEquals(5, Regex("<D:href>").findAll(s.asked.last().body).count())
    }

    @Test
    fun `a server with no tokens is asked by its ctag, then its etags`() {
        val s = fake(icloud = false)
        s.tokens = false
        s.put("1.vcf", "Ada", "ada@example.org")
        s.put("2.vcf", "Bo", "bo@example.org")
        val first = read(s, at = zoho)
        s.kinds()
        assertEquals(first, read(s, first, zoho))
        assertEquals(3, s.kinds().size)
        s.remove("2.vcf")
        s.put("1.vcf", "Ada Berg", "ada@example.org")
        assertEquals(listOf("Ada Berg"), names(read(s, first, zoho)))
        assertFalse(s.asked.any { "sync-collection" in it.body })
    }

    @Test
    fun `only a card's names, addresses and photo are asked for, and the whole of it where a server can't give that`() {
        val s = fake()
        s.put("1.vcf", "Ada", "ada@example.org")
        read(s)
        val body = s.asked.last().body
        assertTrue("""<C:prop name="EMAIL"/>""" in body && """<C:prop name="PHOTO"/>""" in body && "TEL" !in body && "NOTE" !in body)
        s.lines = false
        assertEquals(listOf("Ada"), names(read(s)))
        s.answer = { a -> if ("<C:prop name" in a.body) FakeCardDav.Reply(400) else null }
        assertEquals(listOf("Ada"), names(read(s)))
    }

    @Test
    fun `a first reading cut off goes on from what it had`() {
        val s = fake()
        (1..120).forEach { s.put("$it.vcf", "Person $it", "p$it@example.org") }
        var saved = emptyMap<String, KeptBook>()
        var gets = 0
        fails(ContactsException.Kind.TROUBLE) {
            // Asked for whole too, and that fails as well.
            s.answer = { a -> if ("multiget" in a.body && ++gets >= 2) FakeCardDav.Reply(500, "x") else null }
            CardDav(iCloud, s.user, s.password, s.http()).read(emptyMap()) { saved = it }
        }
        assertEquals(CardDav.BATCH, names(saved).size)
        s.answer = null
        s.asked.clear()
        assertEquals(120, names(read(s, saved)).size)
        assertEquals(70, s.asked.sumOf { a -> Regex("<D:href>").findAll(a.body).count() })
    }

    @Test
    fun `one card too large, or that breaks its answer, is left out alone`() {
        val s = fake()
        (1..60).forEach { s.put("$it.vcf", "Person $it", "p$it@example.org") }
        s.put("7.vcf", "Person\u0001 7", "p7@example.org")
        s.put("55.vcf", "BEGIN:VCARD\nFN:Vast\nNOTE:${"x".repeat(33 * 1024 * 1024)}\nEND:VCARD")
        val first = read(s)
        assertEquals((1..60).filter { it != 7 && it != 55 }.map { "Person $it" }.toSet(), names(first).toSet())
        // Nor are they asked for again until they change; one that breaks later holds up no other change.
        s.kinds()
        assertEquals(first, read(s, first))
        assertEquals(3, s.kinds().size)
        s.put("8.vcf", "Person\u0001 8", "p8@example.org")
        assertEquals(58, names(read(s, first)).size, "8 stays as it was read before")
        // Beside a card that is no person's, too.
        s.put("8.vcf", "BEGIN:VCARD\nFN:Choir\nKIND:group\nEND:VCARD")
        s.put("9.vcf", "Person\u0001 9", "p9@example.org")
        assertEquals(57, names(read(s, first)).size)
        // Nothing at all that can be read is the server's trouble, and forgets no one.
        s.put("1.vcf", "Person One", "p1@example.org")
        s.put("2.vcf", "Person Two", "p2@example.org")
        s.answer = { a -> if ("multiget" in a.body) FakeCardDav.Reply(207, "<html>") else null }
        fails(ContactsException.Kind.TROUBLE) { read(s, first) }
    }

    @Test
    fun `marks and places of any length, and any number of them, are not kept`() {
        val s = fake()
        s.put("1.vcf", "Ada", "ada@example.org")
        val long = "x".repeat(100_000)
        s.answer = { a ->
            when {
                a.path == s.homePath -> FakeCardDav.multi(FakeCardDav.item(s.book, "<D:resourcetype><C:addressbook/></D:resourcetype><S:getctag>$long</S:getctag><D:sync-token>$long</D:sync-token>"))
                a.path == s.book && a.method == "PROPFIND" -> FakeCardDav.multi(FakeCardDav.item(s.book, "") + FakeCardDav.item("${s.book}1.vcf", "<D:getetag>$long</D:getetag>") + FakeCardDav.item(s.book + long, "<D:getetag>1</D:getetag>"))
                "multiget" in a.body -> FakeCardDav.multi(FakeCardDav.item("${s.book}1.vcf", "<D:getetag>$long</D:getetag><C:address-data>BEGIN:VCARD\nFN:Ada\nEMAIL:ada@example.org\nEND:VCARD</C:address-data>"))
                else -> null
            }
        }
        assertEquals(mapOf(s.book to KeptBook(cards = mapOf("${s.book}1.vcf" to KeptCard(card = Card("Ada", emails = listOf("ada@example.org")))), asked = CardDav.ASKED)), read(s))
        s.answer = { FakeCardDav.multi("<D:response>" + "<D:href>/a</D:href>".repeat(1_000_000) + "</D:response>") }
        assertEquals("an answer that isn't what was asked for", fails(ContactsException.Kind.TROUBLE) { read(s) }.message)
    }

    @Test
    fun `a server's date to ask again after is kept to, as its seconds are`() {
        val s = fake()
        val at = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusHours(2)
        s.answer = { FakeCardDav.Reply(429, headers = mapOf("Retry-After" to java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(at))) }
        assertTrue(fails(ContactsException.Kind.TROUBLE) { read(s) }.retryAfterMillis!! in 7_100_000..7_200_000)
        s.answer = { FakeCardDav.Reply(429, headers = mapOf("Retry-After" to "soon")) }
        assertEquals(0, fails(ContactsException.Kind.TROUBLE) { read(s) }.retryAfterMillis)
    }

    @Test
    fun `a password turned down is told at once, and offered once`() {
        val s = fake()
        fails(ContactsException.Kind.REFUSED) { read(s, password = "wrong") }
        assertEquals(1, s.asked.size)
        s.answer = { FakeCardDav.Reply(403) }
        fails(ContactsException.Kind.REFUSED) { read(s) }
        assertEquals(2, s.asked.size)
    }

    @Test
    fun `the password goes to no other host, port or scheme, wherever the server points`() {
        val elsewhere = listOf(
            "https://evil.example/", "http://contacts.icloud.com/", "https://contacts.icloud.com.evil.example/", "https://contacts.icloud.com@evil.example/", "https://contacts.zoho.com/",
            "https://contacts.icloud.com:8443/", "https://evilcontacts.icloud.com/", "https://www.icloud.com/", "//evil.example/x", "https://p1-contacts.icloud.com.cn.evil/", "file:///etc/passwd", "ht tp://x", "",
        )
        for (to in elsewhere) {
            val s = fake()
            s.answer = { if (it.path == "/") FakeCardDav.Reply(302, headers = mapOf("Location" to to)) else null }
            fails(ContactsException.Kind.TROUBLE) { read(s) }
            assertEquals(setOf("contacts.icloud.com"), s.asked.map { it.host }.toSet(), to)
            val h = fake()
            h.answer = { if (it.path == h.principal) FakeCardDav.multi(FakeCardDav.item(h.principal, "<C:addressbook-home-set><D:href>$to</D:href></C:addressbook-home-set>")) else null }
            fails(ContactsException.Kind.TROUBLE) { read(h) }
            assertEquals(setOf("contacts.icloud.com"), h.asked.map { it.host }.toSet(), to)
        }
        val round = fake()
        round.answer = { FakeCardDav.Reply(301, headers = mapOf("Location" to "/again")) }
        fails(ContactsException.Kind.TROUBLE) { read(round) }
        assertTrue(round.asked.size <= 12)
        fun ok(p: CardDavPlace, url: String) = p.allowed(URI.create(url))
        for (url in listOf("https://contacts.icloud.com/", "https://p42-contacts.icloud.com:443/1/", "https://P7-Contacts.iCloud.com/", "https://p201-contacts.icloud.com.cn/")) assertTrue(ok(iCloud, url), url)
        for (url in listOf("https://contacts.zoho.eu/x", "https://contacts.zoho.in/", "https://contacts.zohocloud.ca/")) assertTrue(ok(zoho, url), url)
        for (url in listOf("https://contacts.icloud.com/", "https://mail.zoho.eu/", "https://contacts.zoho.eu.example/")) assertFalse(ok(zoho, url), url)
    }

    @Test
    fun `a redirect to a host of the provider's is followed`() {
        val s = fake()
        s.put("1.vcf", "Ada", "ada@example.org")
        s.answer = { a -> if (a.host == s.home && a.path == "/moved/") FakeCardDav.multi(FakeCardDav.item("/moved/", "<C:addressbook-home-set><D:href>${s.homePath}</D:href></C:addressbook-home-set>")) else if (a.path == "/") FakeCardDav.Reply(308, headers = mapOf("Location" to "https://p42-contacts.icloud.com/moved/")) else null }
        assertEquals(listOf("Ada"), names(read(s)))
    }

    @Test
    fun `nonsense, entities, and lists that miss their address book are trouble, not an empty address book`() {
        val dir = Files.createTempFile("not-for-mail", ".txt").also { Files.writeString(it, "secret") }
        val inside = FakeCardDav.item("/", "<D:displayname>&x;</D:displayname>")
        val bad = listOf(
            "", "{}", "<html><body>Sign in</body></html>", "<D:multistatus xmlns:D=\"DAV:\">", "<multistatus/>", "\u0000\u0001",
            "<!DOCTYPE m [<!ENTITY x SYSTEM \"${dir.toUri()}\">]>" + FakeCardDav.multi(inside).body.substringAfter("?>"),
            "<!DOCTYPE m [<!ENTITY a \"aaaaaaaaaa\"><!ENTITY x \"&a;&a;&a;&a;&a;\">]>" + FakeCardDav.multi(inside).body.substringAfter("?>"),
            "<!DOCTYPE m>" + FakeCardDav.multi("").body.substringAfter("?>"),
            FakeCardDav.multi(inside).body, FakeCardDav.multi("").body, FakeCardDav.multi("<a>".repeat(100) + "</a>".repeat(100)).body,
        )
        for (b in bad) {
            val s = fake()
            s.answer = { FakeCardDav.Reply(207, b) }
            fails(ContactsException.Kind.TROUBLE) { read(s) }
        }
        Files.delete(dir)
        val s = fake()
        s.put("1.vcf", "Ada", "ada@example.org")
        val first = read(s)
        s.put("2.vcf", "Bo", "bo@example.org")
        s.forgottenBefore = 100
        s.answer = { a -> if (a.method == "PROPFIND" && a.path == s.book) FakeCardDav.multi("") else null }
        fails(ContactsException.Kind.TROUBLE) { read(s, first) }
        s.answer = { a -> if (a.path == s.homePath) FakeCardDav.multi("") else null }
        fails(ContactsException.Kind.TROUBLE) { read(s, first) }
        // An address book truly emptied is empty.
        s.answer = null
        s.remove("1.vcf")
        s.remove("2.vcf")
        assertEquals(emptyList(), names(read(s, first)))
    }

    @Test
    fun `a list of cards alone, as Zoho's are, is read, and an empty one only once the address book says it is there`() {
        val s = fake(icloud = false)
        s.tokens = false
        assertEquals(emptyList(), names(read(s, at = zoho)))
        assertEquals("PROPFIND 0", s.kinds().last())
        s.put("1.vcf", "Ada", "ada@example.org")
        val first = read(s, at = zoho)
        assertEquals(listOf("Ada"), names(first))
        assertEquals(listOf("PROPFIND 1", "REPORT addressbook-multiget"), s.kinds().takeLast(2))
        // The last one removed, and a server that then says nothing at all.
        s.remove("1.vcf")
        s.answer = { a -> if (a.path == s.book) FakeCardDav.multi("") else null }
        fails(ContactsException.Kind.TROUBLE) { read(s, first, at = zoho) }
        s.answer = null
        assertEquals(emptyList(), names(read(s, first, at = zoho)))
    }

    /** Reads as Mail does: what was saved of a reading that failed is what the next one starts from. Gives what is kept after [times]. */
    private fun readings(s: FakeCardDav, kept: Map<String, KeptBook>, times: Int, at: CardDavPlace = zoho, http: DavHttp = s.http()): Map<String, KeptBook> {
        var now = kept
        repeat(times) { runCatching { now = CardDav(at, s.user, s.password, http).read(now) { now = it } }.onFailure { if (it !is ContactsException) throw it } }
        return now
    }

    private fun three(tokens: Boolean = false) = fake(icloud = false).also { s ->
        s.tokens = tokens
        for ((i, n) in listOf("Ada", "Bo", "Cy").withIndex()) s.put("${i + 1}.vcf", n, "$n@example.org")
    }
    private fun FakeCardDav.listed(name: String) = FakeCardDav.item(book + name, "<D:getetag>&quot;$name-1&quot;</D:getetag><D:resourcetype/>")
    private val all = listOf("Ada", "Bo", "Cy")

    @Test
    fun `a list cut short forgets no one, and is made again`() {
        for (said in listOf("", "<D:response><D:href>BOOK</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response>")) {
            val s = three()
            val first = read(s, at = zoho)
            s.put("4.vcf", "Di", "di@example.org")
            s.answer = { a -> if (a.method == "PROPFIND" && a.depth == "1" && a.path == s.book) FakeCardDav.multi(s.listed("1.vcf") + said.replace("BOOK", s.book)) else null }
            val cut = read(s, first, zoho)
            assertEquals(all, names(cut))
            s.answer = null
            assertEquals(all + "Di", names(read(s, cut, zoho)))
        }
    }

    @Test
    fun `someone removed is gone, whether or not the server says so when asked for them`() {
        for (says in listOf(null, FakeCardDav.multi(""), FakeCardDav.Reply(404))) {
            val s = three()
            val first = read(s, at = zoho)
            s.remove("2.vcf")
            s.answer = { a -> if ("multiget" in a.body && "2.vcf" in a.body) says else null }
            val next = read(s, first, zoho)
            assertEquals(listOf("Ada", "Cy"), names(next))
            s.kinds()
            read(s, next, zoho)
            assertEquals(3, s.kinds().size)
        }
        // It won't say: they stay, and nothing else is held up.
        val s = three()
        val first = read(s, at = zoho)
        s.remove("2.vcf")
        s.put("4.vcf", "Di", "di@example.org")
        s.answer = { a -> if ("multiget" in a.body && "2.vcf" in a.body) FakeCardDav.Reply(500) else null }
        assertEquals(all + "Di", names(read(s, first, zoho)))
    }

    @Test
    fun `a list of another address book's cards, or that refuses this one, is trouble`() {
        for (list in listOf(FakeCardDav.item("/carddav/else/1.vcf", "<D:getetag>1</D:getetag>"), "<D:response><D:href>BOOK</D:href><D:status>HTTP/1.1 403 Forbidden</D:status></D:response>")) {
            val s = three()
            val first = read(s, at = zoho)
            s.put("4.vcf", "Di", "di@example.org")
            s.answer = { a -> if (a.method == "PROPFIND" && a.depth == "1" && a.path == s.book) FakeCardDav.multi(list.replace("BOOK", s.book)) else null }
            fails(ContactsException.Kind.TROUBLE) { read(s, first, zoho) }
        }
    }

    @Test
    fun `a card the server fails to give stays as it was, and is asked for again`() {
        for (tokens in listOf(true, false)) for (given in listOf("", "<D:status>HTTP/1.1 500 Oops</D:status>", "<D:propstat><D:prop><D:getetag>2</D:getetag><C:address-data></C:address-data></D:prop></D:propstat>")) {
            val s = three(tokens)
            val first = read(s, at = zoho)
            s.put("1.vcf", "Ada Berg", "ada@example.org")
            s.put("4.vcf", "Di", "di@example.org")
            s.answer = { a ->
                if ("multiget" !in a.body) null
                else FakeCardDav.multi(Regex("\\d\\.vcf").findAll(a.body).joinToString("") { m -> if (given.isEmpty()) "" else "<D:response><D:href>${s.book}${m.value}</D:href>$given</D:response>" })
            }
            val next = readings(s, first, 2)
            assertEquals(all, names(next), "$tokens $given")
            s.answer = null
            // One that was given without its text is as it is until it changes.
            if ("address-data" !in given) assertEquals(listOf("Ada Berg", "Bo", "Cy", "Di"), names(readings(s, next, 1)), "$tokens $given")
        }
        // None of them, at first: trouble, not an address book with no one in it.
        val s = three()
        s.answer = { a -> if ("multiget" in a.body) FakeCardDav.multi("") else null }
        fails(ContactsException.Kind.TROUBLE) { read(s, at = zoho) }
    }

    @Test
    fun `an address book left out of the list of them is gone only when it isn't there`() {
        val s = three()
        val first = read(s, at = zoho)
        val other = FakeCardDav.item("/carddav/other/", "<D:resourcetype><C:addressbook/></D:resourcetype>")
        var there: FakeCardDav.Reply? = null
        s.answer = { a -> if (a.path == s.homePath || a.path == "/carddav/other/") FakeCardDav.multi(other) else if (a.path == s.book) there else null }
        assertEquals(all, names(read(s, first, zoho)))
        there = FakeCardDav.Reply(500)
        assertEquals(all, names(read(s, first, zoho)))
        there = FakeCardDav.Reply(404)
        assertEquals(emptyList(), names(read(s, first, zoho)))
        // One kept from elsewhere on the server is asked for at its own address.
        val old = "/old/ada å@example.org/contacts/"
        s.answer = { a -> if (java.net.URI(a.path).path == old && a.depth == "0") FakeCardDav.multi(FakeCardDav.item(a.path, "<D:resourcetype><C:addressbook/></D:resourcetype><D:sync-token>t</D:sync-token>")) else null }
        assertEquals((all + "Old").sorted(), names(read(s, mapOf(old to KeptBook(token = "t", cards = mapOf("${old}1.vcf" to KeptCard("1", Card("Old", emails = listOf("old@example.org")))), asked = CardDav.ASKED)), zoho)))
    }

    @Test
    fun `whatever sync answers, the list says who there is, by the next reading at the latest`() {
        val s = three(tokens = true)
        val first = read(s, at = zoho)
        s.put("1.vcf", "Ada Berg", "ada@example.org")
        s.remove("2.vcf")
        s.put("4.vcf", "Di", "di@example.org")
        fun sync(inside: String) = FakeCardDav.multi("$inside<D:sync-token>t9</D:sync-token>")
        val odd = mapOf(
            "refused" to FakeCardDav.Reply(401), "forbidden" to FakeCardDav.Reply(403), "not there" to FakeCardDav.Reply(404), "not done" to FakeCardDav.Reply(501),
            "busy" to FakeCardDav.Reply(503), "broken" to FakeCardDav.Reply(500), "200" to FakeCardDav.Reply(200, "{}"), "no body" to FakeCardDav.Reply(207), "a page" to FakeCardDav.Reply(207, "<html>"),
            "moved away" to FakeCardDav.Reply(302, headers = mapOf("Location" to "https://evil.example/")), "too slow" to FakeCardDav.Reply(207, "x", delay = 1_500),
            "nothing" to FakeCardDav.multi(""), "no token" to FakeCardDav.multi(s.listed("4.vcf")), "no change" to sync(""), "only itself" to sync(FakeCardDav.item(s.book, "<D:getetag>1</D:getetag>")),
            "everyone, and no word of who went" to sync(s.listed("3.vcf") + s.listed("4.vcf")), "another's" to sync(FakeCardDav.item("/carddav/else/4.vcf", "<D:getetag>1</D:getetag>")),
            "more, always" to FakeCardDav.multi("${s.listed("4.vcf")}<D:response><D:href>${s.book}</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response><D:sync-token>t3</D:sync-token>"),
        )
        for ((what, r) in odd) {
            s.answer = { a -> if ("sync-collection" in a.body) r else null }
            val next = readings(s, first, 2, http = s.http(Duration.ofMillis(700)))
            assertEquals(listOf("Ada Berg", "Cy", "Di"), names(next), what)
            // And then it is done: nothing more is asked while nothing changes.
            s.kinds()
            readings(s, next, 1)
            assertEquals(3, s.kinds().size, what)
        }
    }

    @Test
    fun `sync that failed isn't asked again while a card the server fails to give is asked for`() {
        for (sync in listOf(FakeCardDav.Reply(401), FakeCardDav.Reply(403), null)) {
            val s = three(tokens = true)
            val first = read(s, at = zoho)
            s.put("1.vcf", "Ada Berg", "ada@example.org")
            s.answer = { a ->
                if ("sync-collection" in a.body) sync
                else if ("multiget" in a.body) FakeCardDav.multi("<D:response><D:href>${s.book}1.vcf</D:href><D:status>HTTP/1.1 500 Oops</D:status></D:response>") else null
            }
            s.kinds()
            val next = readings(s, first, 4)
            assertEquals(all, names(next))
            assertEquals(1, s.kinds().count { "sync-collection" in it }, "${sync?.status}")
            s.answer = null
            assertEquals(listOf("Ada Berg", "Bo", "Cy"), names(readings(s, next, 1)))
        }
    }

    @Test
    fun `sync with no changes and the same token, as both providers answer, is nothing changed, and asked again`() {
        val s = three(tokens = true)
        val first = read(s, at = zoho)
        s.put("4.vcf", "Di", "di@example.org")
        s.answer = { a -> if ("sync-collection" in a.body) FakeCardDav.multi("<D:sync-token>${first.values.single().token}</D:sync-token>") else null }
        s.kinds()
        val same = read(s, first, zoho)
        assertEquals(first.values.single().copy(ctag = null), same.values.single().copy(ctag = null))
        assertEquals(listOf("PROPFIND 1", "REPORT sync-collection"), s.kinds().takeLast(2))
        s.answer = null
        assertEquals(all + "Di", names(read(s, same, zoho)))
    }

    @Test
    fun `cards side by side that can't be read hold up no other`() {
        val s = fake()
        (1..60).forEach { s.put("%02d.vcf".format(it), if (it <= 6) "Person\u0001 $it" else "Person $it", "p$it@example.org") }
        assertEquals(54, names(read(s)).size)
    }

    @Test
    fun `however a server answers, it is asked only so often`() {
        val s = fake()
        (1..500).forEach { s.put("$it.vcf", "Person $it", "p$it@example.org") }
        val first = read(s)
        (1..500).forEach { s.put("$it.vcf", "Person $it Berg", "p$it@example.org") }
        s.kinds()
        s.answer = { a -> if ("multiget" in a.body) FakeCardDav.Reply(207, "<html>") else null }
        fails(ContactsException.Kind.TROUBLE) { read(s, first) }
        assertTrue(s.asked.size <= 410, "${s.asked.size}")
        // All but one of each fifty: what is read is kept, and the next reading goes on from there.
        s.kinds()
        s.answer = { a -> if ("multiget" in a.body && Regex("<D:href>").findAll(a.body).count().let { it > 1 || "0.vcf" !in a.body }) FakeCardDav.Reply(207, "<html>") else null }
        val some = readings(s, emptyMap(), 1, iCloud)
        assertTrue(names(some).isNotEmpty())
        assertTrue(s.asked.size <= 1_000, "${s.asked.size}")
        assertTrue(names(readings(s, some, 1, iCloud)).size > names(some).size)
        // Changes without end, each a card of no one's.
        s.kinds()
        var page = 0
        s.answer = { a ->
            if ("sync-collection" in a.body) FakeCardDav.multi("${FakeCardDav.item("${s.book}x${++page}.vcf", "<D:getetag>1</D:getetag>")}<D:response><D:href>${s.book}</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response><D:sync-token>x$page</D:sync-token>")
            else if ("multiget" in a.body) FakeCardDav.multi(Regex("x\\d+\\.vcf").findAll(a.body).joinToString("") { FakeCardDav.item(s.book + it.value, "<C:address-data>BEGIN:VCARD\nFN:X\nEND:VCARD</C:address-data>") }) else null
        }
        fails(ContactsException.Kind.TROUBLE) { read(s, first) }
        assertTrue(s.asked.size <= 2_500, "${s.asked.size}")
    }

    @Test
    fun `too large, too slow and no answer at all`() {
        val s = fake()
        val large = "<a>" + "x".repeat(33 * 1024 * 1024)
        s.answer = { FakeCardDav.Reply(207, large) }
        fails(ContactsException.Kind.TROUBLE) { read(s) }
        s.answer = { FakeCardDav.Reply(207, "x", delay = 3_000) }
        val began = System.nanoTime()
        fails(ContactsException.Kind.UNREACHABLE) { read(s, http = s.http(Duration.ofMillis(300))) }
        assertTrue(Duration.ofNanos(System.nanoTime() - began) < Duration.ofSeconds(2))
        s.answer = { FakeCardDav.Reply(503, headers = mapOf("Retry-After" to "120")) }
        assertEquals(120_000, fails(ContactsException.Kind.TROUBLE) { read(s) }.retryAfterMillis)
        val http = s.http()
        s.close()
        fails(ContactsException.Kind.UNREACHABLE) { read(s, http = http) }
    }

    @Test
    fun `a big address book is read whole`() {
        val s = fake()
        val people = 8_000
        s.answer = { a ->
            when {
                a.method == "PROPFIND" && a.path == s.book -> FakeCardDav.multi(FakeCardDav.item(s.book, "") + (1..people).joinToString("") { FakeCardDav.item("${s.book}$it.vcf", "<D:getetag>&quot;$it&quot;</D:getetag><D:resourcetype/>") })
                "multiget" in a.body -> FakeCardDav.multi(Regex("([0-9]+)\\.vcf").findAll(a.body).joinToString("") { m -> FakeCardDav.item(s.book + m.value, "<C:address-data>BEGIN:VCARD&#13;\nFN:P ${m.groupValues[1]} &amp; Co&#13;\nEMAIL:p${m.groupValues[1]}@example.org&#13;\nEND:VCARD&#13;\n</C:address-data>") })
                else -> null
            }
        }
        assertEquals(people, names(read(s)).size)
    }

    @Test
    fun `what went wrong says no name, address, place or password`() {
        val s = fake()
        val said = ArrayList<String>()
        for (r in listOf(FakeCardDav.Reply(500, s.user), FakeCardDav.Reply(401), FakeCardDav.Reply(302, headers = mapOf("Location" to "https://evil.example/1234567/${s.user}")), FakeCardDav.Reply(207, "<${s.user}"))) {
            s.answer = { r }
            said += assertFailsWith<ContactsException> { read(s) }.toString()
        }
        for (secret in listOf(s.user, "ada", "1234567", s.password, "evil", "https")) assertFalse(said.any { secret in it }, "$secret in $said")
    }

    @Test
    fun `only iCloud's and Zoho's accounts have address books Mail reads`() {
        assertNull(CardDavPlace.of(null))
        assertNull(CardDavPlace.of(settings(Presets.OTHER)))
        assertNull(CardDavPlace.of(settings(Presets.ZOHO, "evil.example/")))
        for ((region, domain) in Presets.ZOHO_REGIONS) {
            val s = Presets.candidates(ImapRequest("ada@example.org", Presets.ZOHO, region)).first()
            assertEquals("https://contacts.$domain/carddav", CardDavPlace.of(s)!!.starts.first().toString())
        }
    }

    @Test
    fun `nothing in the code can write to an address book`() {
        assertEquals(listOf("PROPFIND", "REPORT"), DavHttp.Method.entries.map { it.name })
        val sources = Path.of("src/main/kotlin/org/liberationdata/mail/contacts")
        val files = Files.list(sources).use { l -> l.filter { it.extension == "kt" }.toList() }
        assertTrue(files.size >= 5)
        val writes = Regex("""\b(PUT|POST|DELETE|PROPPATCH|PATCH|MKCOL|MOVE|COPY|LOCK|ACL)\b|HttpRequest\.BodyPublishers\.ofFile""")
        for (f in files) assertNull(writes.find(f.readText())?.value, f.fileName.toString())
        // The one place a method is given to the JDK's client takes it from those two; the other requests there are GETs:
        // Google's list, and a photo from Google's photo host or from the address book's own server.
        assertEquals(1, files.sumOf { f -> Regex("""\.method\(""").findAll(f.readText()).count() })
        assertEquals(3, files.sumOf { f -> Regex("""\.GET\(\)""").findAll(f.readText()).count() })
        assertEquals(4, files.sumOf { f -> Regex("""HttpRequest\.newBuilder""").findAll(f.readText()).count() })
    }

    /** Photos kept as a reading keeps them: by the hash of what was given, as if made safe. */
    private class Keeper : PhotoKeeper {
        val kept = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        @Volatile var later = false
        override fun keep(bytes: ByteArray): PhotoKept = if (later) PhotoKept.Later else PhotoKept.As(photoHash(bytes)).also { kept += bytes }
    }

    private fun photoCard(name: String, email: String, photo: String) = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:$name\r\nEMAIL:$email\r\n$photo\r\nEND:VCARD\r\n"
    private fun photos(books: Map<String, KeptBook>) = books.values.flatMap { it.cards.values }.mapNotNull { it.card }.associate { it.name to it.photo }

    @Test
    fun `a card's photo is kept as it is read - in the card, or from the address book's own server with the account's password`() {
        val s = fake()
        val inline = org.liberationdata.mail.store.Samples.picture(60, 60)
        val there = org.liberationdata.mail.store.Samples.picture(80, 80)
        s.put("1.vcf", photoCard("Ada", "ada@example.org", "PHOTO;ENCODING=b;TYPE=JPEG:" + java.util.Base64.getEncoder().encodeToString(inline).chunked(70).joinToString("\r\n ")))
        s.photos["/1234567/photos/2"] = there
        s.put("2.vcf", photoCard("Bo", "bo@example.org", "PHOTO;VALUE=uri:https://p42-contacts.icloud.com:443/1234567/photos/2"))
        s.put("3.vcf", photoCard("Cy", "cy@example.org", "NOTE:none"))
        val keeper = Keeper()
        val books = CardDav(iCloud, s.user, s.password, s.http(), photos = keeper).read(emptyMap()) {}
        assertEquals(mapOf<String?, String?>("Ada" to photoHash(inline), "Bo" to photoHash(there), "Cy" to null), photos(books))
        assertEquals(2, keeper.kept.size)
        // The lines asked for name the photo; the one GET is to the card's own host, signed in as the cards are.
        assertTrue(s.asked.filter { it.method == "REPORT" }.all { "<C:prop name=\"PHOTO\"/>" in it.body })
        val get = s.asked.single { it.method == "GET" }
        assertEquals("p42-contacts.icloud.com" to "/1234567/photos/2", get.host to get.path)
        assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("${s.user}:${s.password}".toByteArray()), get.authorization)
        assertEquals(CardDav.ASKED, books.values.single().asked)
    }

    @Test
    fun `a photo anywhere but the card's own server is never fetched, and the password never goes there`() {
        val s = fake()
        for ((i, at) in listOf("https://evil.example/ada.jpg", "http://p42-contacts.icloud.com/1234567/photos/1", "https://contacts.icloud.com/1234567/photos/1", "https://p43-contacts.icloud.com/1234567/photos/1", "https://ada@p42-contacts.icloud.com/x", "https://p42-contacts.icloud.com:8443/x", "file:///etc/passwd").withIndex()) {
            s.put("$i.vcf", photoCard("P$i", "p$i@example.org", "PHOTO;VALUE=uri:$at"))
        }
        // One that sends Mail on, elsewhere.
        s.put("r.vcf", photoCard("R", "r@example.org", "PHOTO;VALUE=uri:https://p42-contacts.icloud.com/1234567/photos/away"))
        s.answer = { a -> if (a.method == "GET") FakeCardDav.Reply(302, headers = mapOf("Location" to "https://evil.example/r.jpg")) else null }
        val books = CardDav(iCloud, s.user, s.password, s.http(), photos = Keeper()).read(emptyMap()) {}
        assertTrue(photos(books).values.all { it == null })
        assertEquals(listOf("p42-contacts.icloud.com /1234567/photos/away"), s.asked.filter { it.method == "GET" }.map { "${it.host} ${it.path}" })
        assertTrue(s.asked.none { it.host == "evil.example" })
    }

    @Test
    fun `a photo that can't be had now is asked for again at the next reading, though nothing changed`() {
        val s = fake()
        s.photos["/1234567/photos/1"] = org.liberationdata.mail.store.Samples.picture(50, 50)
        s.put("1.vcf", photoCard("Ada", "ada@example.org", "PHOTO;VALUE=uri:https://p42-contacts.icloud.com/1234567/photos/1"))
        s.answer = { a -> if (a.method == "GET") FakeCardDav.Reply(503) else null }
        val keeper = Keeper()
        val first = CardDav(iCloud, s.user, s.password, s.http(), photos = keeper).read(emptyMap()) {}
        assertEquals(mapOf<String?, String?>("Ada" to null), photos(first))
        assertTrue(first.values.single().cards.values.single().photoLater)
        s.answer = null
        s.asked.clear()
        val next = CardDav(iCloud, s.user, s.password, s.http(), photos = keeper).read(first) {}
        assertEquals(mapOf<String?, String?>("Ada" to photoHash(s.photos.getValue("/1234567/photos/1"))), photos(next))
        assertFalse(next.values.single().cards.values.single().photoLater)
        // The card itself asked for again (it holds where the photo is), and the photo.
        assertEquals(listOf("PROPFIND", "PROPFIND", "PROPFIND", "REPORT", "GET"), s.asked.map { it.method })
        // So with one in the card that couldn't be made safe for want of room.
        s.put("2.vcf", photoCard("Bo", "bo@example.org", "PHOTO;ENCODING=b:" + java.util.Base64.getEncoder().encodeToString(org.liberationdata.mail.store.Samples.picture(20, 20))))
        keeper.later = true
        val busy = CardDav(iCloud, s.user, s.password, s.http(), photos = keeper).read(next) {}
        assertNull(photos(busy)["Bo"])
        keeper.later = false
        assertEquals(setOf("Ada", "Bo"), photos(CardDav(iCloud, s.user, s.password, s.http(), photos = keeper).read(busy) {}).filterValues { it != null }.keys)
    }

    @Test
    fun `address books kept before photos were read are read again once, their people staying meanwhile`() {
        val s = fake()
        val face = org.liberationdata.mail.store.Samples.picture(50, 50)
        s.put("1.vcf", photoCard("Ada", "ada@example.org", "PHOTO;ENCODING=b:" + java.util.Base64.getEncoder().encodeToString(face)))
        val before = read(s).mapValues { (_, b) -> b.copy(asked = 0, cards = b.cards.mapValues { (_, c) -> c.copy(card = c.card!!.copy(photo = null)) }) }
        s.asked.clear()
        val again = CardDav(iCloud, s.user, s.password, s.http(), photos = Keeper()).read(before) {}
        assertEquals(mapOf<String?, String?>("Ada" to photoHash(face)), photos(again))
        assertEquals(1, s.asked.count { it.method == "REPORT" && "addressbook-multiget" in it.body })
        s.asked.clear()
        // Once: then nothing changed is three small questions again.
        assertEquals(again, CardDav(iCloud, s.user, s.password, s.http(), photos = Keeper()).read(again) {})
        assertEquals(3, s.asked.size)
    }

    companion object {
        fun settings(service: String, region: String? = null) = ImapSettings(service, region, "imap.example.org", 993, username = "ada")
    }

    @Test
    fun `told to wait for photos, no more are asked for in that reading`() {
        val s = fake()
        for (i in 1..5) {
            s.photos["/1234567/photos/$i"] = org.liberationdata.mail.store.Samples.picture(20 + i, 20)
            s.put("$i.vcf", photoCard("P$i", "p$i@example.org", "PHOTO;VALUE=uri:https://p42-contacts.icloud.com/1234567/photos/$i"))
        }
        s.answer = { a -> if (a.method == "GET") FakeCardDav.Reply(429, headers = mapOf("Retry-After" to "60")) else null }
        val first = CardDav(iCloud, s.user, s.password, s.http(), photos = Keeper()).read(emptyMap()) {}
        assertEquals(1, s.asked.count { it.method == "GET" })
        assertTrue(first.values.single().cards.values.all { it.photoLater })
        s.answer = null
        assertTrue(photos(CardDav(iCloud, s.user, s.password, s.http(), photos = Keeper()).read(first) {}).values.all { it != null })
    }
}

