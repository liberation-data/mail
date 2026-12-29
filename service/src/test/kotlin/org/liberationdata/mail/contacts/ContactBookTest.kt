package org.liberationdata.mail.contacts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Who is suggested for what is typed, best first, from sources of made-up people. */
class ContactBookTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L
    private val all = setOf("gmail:me@example.com")
    private val me = setOf("me@example.com")

    private fun source(vararg people: Contact) = object : ContactSource {
        val held = people.toList()
        override fun people(accounts: Set<String>) = held
    }

    private fun who(name: String?, email: String, written: Int = 1, heard: Int = 0, days: Int = 1) =
        Contact(listOfNotNull(name), listOf(email), written, heard, now - days * day)

    private fun ContactBook.emails(typed: String, not: Set<String> = emptySet()) = suggest(typed, all, me, not, now = now).map { it.email }

    @Test
    fun `what is typed starts a word of the name, the address or its domain, with no case or accents`() {
        val book = ContactBook(listOf(source(who("Zoë Ångström-O'Brien", "zoe.work@mail.northwind.example"))))
        val found = listOf("zoe.work@mail.northwind.example")
        for (typed in listOf("z", "zoe", "ZOË", "zoe\u0308", "ang", "Ång", "brien", "o'b", "angstrom-o", "work", "zoe.w", "mail.n", "north", "@mail", "zoe.work@mail.northwind.example", "ang zoe", "zoe north")) {
            assertEquals(found, book.emails(typed), typed)
        }
        // Not the middle of a word, not the ending everyone's address has, nor nothing at all.
        for (typed in listOf("oe", "rien", "wind", "example", "", "  ", ".", "@", "zoe bob")) assertEquals(emptyList(), book.suggest(typed, all, own = emptySet(), now = now), typed)
    }

    @Test
    fun `an ending of two parts starts no word either, and letters Unicode doesn't take apart are folded`() {
        val book = ContactBook(listOf(source(who("Søren Łuk Groß", "s@harbour.co.uk"), who("김민준", "k@example.org"))))
        assertEquals(emptyList(), book.emails("co"))
        assertEquals(listOf("s@harbour.co.uk"), book.emails("harbour.co"))
        for (typed in listOf("soren", "luk", "gross", "SØR")) assertEquals(listOf("s@harbour.co.uk"), book.emails(typed), typed)
        assertEquals(listOf("k@example.org"), book.emails("김"))
    }

    @Test
    fun `those written to first, then often and lately before rarely and long ago, six at most`() {
        val book = ContactBook(listOf(source(
            who("Ann Heard", "heard@example.org", written = 0, heard = 900, days = 0),
            who("Ann Long", "long@example.org", written = 200, days = 1800),
            who("Ann Often", "often@example.org", written = 40, days = 3),
            who("Ann Once", "once@example.org", written = 1, days = 3),
            who("Ann Year", "year@example.org", written = 1, days = 400),
        )))
        assertEquals(listOf("often", "once", "long", "year", "heard").map { "$it@example.org" }, book.emails("ann"))
        val many = ContactBook(listOf(source(*(1..20).map { who("Ann $it", "a$it@example.org", written = it) }.toTypedArray())))
        assertEquals((20 downTo 15).map { "a$it@example.org" }, many.emails("ann"))
    }

    @Test
    fun `an address whose domain is written with its letters and as DNS has it is one person's (#603)`() {
        val card = Contact(listOf("Zoë"), listOf("zoe@exämple.org", "zoe@xn--exmple-cua.org"), saved = true)
        val book = ContactBook(listOf(source(who("Info", "info@xn--exmple-cua.org", written = 3), who("Kim", "kim@xn--exmple-cua.org")), source(who("The office", "info@exämple.org", written = 2), card)))
        assertEquals(listOf("info@exämple.org"), book.emails("info"))
        assertEquals(listOf("info@exämple.org"), book.emails("office"))
        assertEquals(listOf("zoe@exämple.org"), book.emails("zoe"))
        // One never seen with its letters is shown as it is written.
        assertEquals(listOf("kim@xn--exmple-cua.org"), book.emails("kim"))
        // In the field already, or one's own, whichever way.
        for (a in listOf("info@exämple.org", "info@xn--exmple-cua.org")) {
            assertEquals(emptyList(), book.emails("info", not = setOf(a)))
            assertEquals(listOf("kim@xn--exmple-cua.org"), book.suggest("exmple", all, own = setOf(a), now = now).map { it.email })
        }
    }

    @Test
    fun `oneself, when no one else matches, once however one's domain is written, and not when in the field either way (#603)`() {
        val both = listOf("me@exämple.org", "me@xn--exmple-cua.org")
        for (book in listOf(ContactBook(listOf(source())), ContactBook(listOf(source(who("Me", both[1]), who("Me", both[0])))))) {
            assertEquals(listOf(both[0]), book.suggest("me", all, own = both.toSet(), now = now).map { it.email })
            for (mine in both) for (there in both) assertEquals(emptyList(), book.suggest("me", all, own = setOf(mine), not = setOf(there), now = now))
        }
        // Known only as DNS has it, by a card or mail another app sent: oneself is still shown, and found, by the letters of one's own account.
        val known = ContactBook(listOf(source(who("Me", both[1]))))
        for (typed in listOf("me", "exäm")) assertEquals(listOf("Me" to both[0]), known.suggest(typed, all, own = setOf(both[0]), now = now).map { it.name to it.email })
    }

    @Test
    fun `not who is in the field already, and oneself only when no one else matches`() {
        val book = ContactBook(listOf(source(who("Mel", "mel@example.org"), who("Me", "me@example.com", written = 50))))
        assertEquals(listOf("mel@example.org"), book.emails("me"))
        assertEquals(listOf("me@example.com"), book.emails("me", not = setOf("mel@example.org")))
        assertEquals(emptyList(), book.emails("me", not = setOf("mel@example.org", "me@example.com")))
        // One's own address is known though nothing was ever sent to it.
        assertEquals(listOf(Suggestion(null, "me@example.com")), ContactBook(listOf(source())).suggest("me", all, me, now = now))
    }

    @Test
    fun `places are merged by address - the first's name, what each knows added up, and every address of a person`() {
        val mail = source(who("ada l", "ada@example.org", written = 2), who("Ada at work", "ada@work.example", written = 1), who("Adam", "adam@example.org", written = 4))
        val kept = source(Contact(listOf("Ada Lindqvist"), listOf("ada@example.org", "ada@home.example")))
        val found = ContactBook(listOf(kept, mail)).suggest("ada", all, me, now = now)
        assertEquals(
            listOf(Suggestion("Adam", "adam@example.org"), Suggestion("Ada Lindqvist", "ada@example.org"), Suggestion("Ada at work", "ada@work.example"), Suggestion("Ada Lindqvist", "ada@home.example")),
            found,
        )
        // Two accounts' mail with one person: counted together, the latest name first.
        val two = source(who("Bo", "bo@example.org", written = 3, days = 9), who("Bo Berg", "bo@example.org", written = 3, days = 2), who("Bob", "bob@example.org", written = 5, days = 2))
        assertEquals(listOf(Suggestion("Bo Berg", "bo@example.org"), Suggestion("Bob", "bob@example.org")), ContactBook(listOf(two)).suggest("bo", all, me, now = now))
    }

    @Test
    fun `someone found by an older name is shown by it`() {
        val book = ContactBook(listOf(source(Contact(listOf("Ada Berg", "Ada Lindqvist"), listOf("ada@example.org"), 1, 1, now))))
        assertEquals(listOf(Suggestion("Ada Berg", "ada@example.org")), book.suggest("ada", all, me, now = now))
        assertEquals(listOf(Suggestion("Ada Lindqvist", "ada@example.org")), book.suggest("lind", all, me, now = now))
    }

    private fun saved(name: String?, vararg emails: String, aliases: List<String> = emptyList()) = Contact(listOfNotNull(name), emails.toList(), aliases = aliases, saved = true)

    @Test
    fun `someone in an address book comes after those written to often and lately, and before those only heard from`() {
        val book = ContactBook(listOf(
            source(saved("Ann Saved", "saved@example.org"), saved("Ann Both", "both@example.org"), saved("Ann Writes", "writes@example.org")),
            source(
                who("Ann Heard", "heard@example.org", written = 0, heard = 900, days = 0), who("Ann Often", "often@example.org", written = 40, days = 3), who("Ann Old", "old@example.org", written = 1, days = 200),
                who("Ann Both", "both@example.org", written = 90, days = 1), who("Ann Writes", "writes@example.org", written = 0, heard = 900, days = 0),
            ),
        ))
        assertEquals(listOf("both", "often", "writes", "saved", "old", "heard").map { "$it@example.org" }, book.emails("ann"))
    }

    @Test
    fun `the name in the address book is the one shown, whichever of theirs was typed`() {
        val book = ContactBook(listOf(
            source(saved("Mum", "anna@example.org", aliases = listOf("Annie", "Harbour Choir")), saved(null, "bo@example.org")),
            source(who("Anna Berg", "anna@example.org", written = 1, heard = 3), who("Bo Berg", "bo@example.org")),
        ))
        fun found(typed: String) = book.suggest(typed, all, me, now = now).filter { it.email == "anna@example.org" }
        val mum = Suggestion("Mum", "anna@example.org", saved = true)
        assertEquals(listOf(mum), found("mum"))
        assertEquals(listOf(mum), found("anna@"))
        // Their mail's own name for them is said to be that: the page trusts it less.
        assertEquals(listOf(mum.copy(foundBy = "Anna Berg")), found("anna ber"))
        assertEquals(listOf(mum.copy(foundBy = "Harbour Choir", foundBySaved = true)), found("choir"))
        assertEquals(emptyList(), found("mum choir"))
        // An address kept with no name there goes by the one it signs its mail with, as anyone's does.
        assertEquals(listOf(Suggestion("Bo Berg", "bo@example.org")), book.suggest("bo", all, me, now = now))
    }

    @Test
    fun `two in the address book with one address are each shown by their own name`() {
        val book = ContactBook(listOf(
            source(saved("Ada Berg", "family@example.org"), saved("Bo Berg", "family@example.org", aliases = listOf("Bosse"))),
            source(who("The Bergs", "family@example.org")),
        ))
        fun found(typed: String) = book.suggest(typed, all, me, now = now)
        val ada = Suggestion("Ada Berg", "family@example.org", saved = true)
        val bo = ada.copy(name = "Bo Berg")
        assertEquals(listOf(ada), found("ada"))
        assertEquals(listOf(bo), found("bo"))
        assertEquals(listOf(bo.copy(foundBy = "Bosse", foundBySaved = true)), found("bosse"))
        assertEquals(listOf(ada.copy(foundBy = "The Bergs")), found("bergs"))
        assertEquals(listOf(ada), found("family@"))
    }

    @Test
    fun `a source's new list is seen at once`() {
        var held = listOf(who("Ada", "ada@example.org"))
        val book = ContactBook(listOf(object : ContactSource { override fun people(accounts: Set<String>) = held }))
        assertEquals(emptyList(), book.emails("bo"))
        held = held + who("Bo", "bo@example.org")
        assertEquals(listOf("bo@example.org"), book.emails("bo"))
    }

    @Test
    fun `an answer just after new mail comes at once among 10,000 people`() {
        var held = (1..10_000).map { who("Zoë Ångström $it", "person$it@example.org", written = it % 50) }
        val book = ContactBook(listOf(object : ContactSource { override fun people(accounts: Set<String>) = held }))
        book.emails("a")
        val took = (1..21).map { i ->
            held = held + who("Ada $i", "ada$i@example.net", written = 500)
            val start = System.nanoTime()
            assertEquals("ada$i@example.net", book.emails("ada $i").single())
            (System.nanoTime() - start) / 1_000_000
        }.sorted()
        // The middle one: a busy machine may hold up a few.
        assertTrue(took[10] < 50, "took $took ms")
    }

    @Test
    fun `what the app puts in the field (people_test_ts) is read back as it was meant, a comma left at its end too`() {
        val read = org.liberationdata.mail.gmail.Addresses.parse("""Dr. Ada O'Brien-Lee <a@example.org>, "Lindqvist, Ada \"Ace\"" <b@example.org>, "Zoë" <z@example.org>, c@example.org, "Ada, \"x\" <L>; (=:" <d@example.org>, """)
        assertEquals(listOf("Dr. Ada O'Brien-Lee" to "a@example.org", "Lindqvist, Ada \"Ace\"" to "b@example.org", "Zoë" to "z@example.org", null to "c@example.org", "Ada, \"x\" <L>, (=:" to "d@example.org"), read.map { it.name to it.email })
    }

    @Test
    fun `everyone in an address book, by their name there and all their addresses, once - not who is only in the mail`() {
        val grace = Contact(listOf("Grace Hopper", "Amazing Grace"), listOf("grace@example.net", "grace@navy.example"), aliases = listOf("Gran", "Navy"), saved = true)
        val book = ContactBook(listOf(
            source(grace, Contact(emptyList(), listOf("no.name@example.org"), saved = true), Contact(listOf("No Address"), emptyList(), saved = true)),
            source(grace),
            source(who("Grace H", "grace@example.net"), who("Ann", "ann@example.org")),
        ))
        assertEquals(listOf(SavedPerson("Grace Hopper", listOf("Amazing Grace", "Gran", "Navy"), listOf("grace@example.net", "grace@navy.example"))), book.saved(all))
    }
}
