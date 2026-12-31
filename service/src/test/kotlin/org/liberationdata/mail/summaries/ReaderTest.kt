package org.liberationdata.mail.summaries

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The names the mail calls its reader by (#783), from a made-up store: everyone in it is invented, at example.org. */
class ReaderTest {
    private val dir = Files.createTempDirectory("reader")
    private val store = MailStore(dir.resolve("mail.db"))
    private val alex = Ids.account("alex@example.org")
    private val mine = setOf("alex@example.org", "alex.blake@example.org")
    private var n = 0

    init {
        store.saveAccount(AccountNode(id = alex, provider = "gmail", email = "alex@example.org"))
    }

    @AfterTest
    fun stop() {
        store.close()
        dir.toFile().deleteRecursively()
    }

    private fun put(from: String, to: String, text: String, cc: String? = null, labels: List<String> = listOf("INBOX")) {
        n++
        val headers = mapOf("from" to from, "to" to to, "message-id" to "<$n@x>") + (cc?.let { mapOf("cc" to it) } ?: emptyMap())
        store.saveFetched(alex, listOf(Mapping.parse(alex, GmailMessage("m$n", "t$n", labels, text.take(100), n * 60_000L, 100, "text/plain", headers))))
        val id = Ids.message(alex, "m$n")
        store.saveContent(listOf(MailStore.Content(id, Ids.thread(alex, "t$n"), BodyNode(id = id, threadId = Ids.thread(alex, "t$n"), account = alex, text = text, plain = true), emptyList())))
    }

    private fun learn() = Reader.learn(store, setOf(alex), mine) { if (it == "alex@example.org") "Alex Blake" else null }

    @Test
    fun `an account's name, its first word, and the surname with a title`() {
        val reader = learn()
        for (name in listOf("Alex Blake", "Alex", "Mr Blake", "Ms Blake", "Mrs Blake", "Dr Blake")) assertTrue(name in reader.names, "$name in ${reader.names}")
    }

    @Test
    fun `a title before an account's name isn't a name of its own`() {
        val reader = Reader.of(mine, emptyList(), listOf("Dr Alex Blake"))
        assertFalse("Dr" in reader.names, "${reader.names}")
        assertTrue("Alex" in reader.names, "${reader.names}")
        assertTrue("Dr Blake" in reader.names, "${reader.names}")
    }

    @Test
    fun `the name on the reader's own sent mail`() {
        put("\"Alex J. Blake\" <alex.blake@example.org>", "sam@example.org", "Hi Sam,\n\nSee you there.", labels = listOf("SENT"))
        assertTrue("Alex J. Blake" in learn().names)
    }

    @Test
    fun `a child's greeting in mail to the reader alone, seen twice, is one of their names`() {
        put("Robin <robin@example.org>", "alex@example.org", "Hi Papa,\n\nCan you pick me up at four?")
        assertFalse("Papa" in learn().names, "seen once")
        put("Robin <robin@example.org>", "Alex <alex@example.org>", "Papa!\n\nI forgot my keys.")
        assertTrue("Papa" in learn().names)
    }

    @Test
    fun `a client's Mr and the surname, from greetings`() {
        repeat(2) { put("Client <client@example.org>", "alex@example.org", "Dear Mr Blake,\n\nThe invoice is attached.") }
        assertTrue("Mr Blake" in learn().names)
    }

    @Test
    fun `a greeting in mail to a group, or with the reader in copy, isn't learned`() {
        repeat(3) { put("Robin <robin@example.org>", "alex@example.org, sam@example.org", "Hi Captain,\n\nSee you both on Monday.") }
        repeat(3) { put("Robin <robin@example.org>", "sam@example.org", "Hi Skipper,\n\nSee you on Monday.", cc = "alex@example.org") }
        val names = learn().names
        assertFalse("Captain" in names, "$names")
        assertFalse("Skipper" in names, "$names")
    }

    @Test
    fun `the name the reader signs with, seen twice`() {
        repeat(2) { put("alex@example.org", "sam@example.org", "Sam,\n\nThe keys are under the mat.\n\nCheers,\nAJ\n\nOn Monday Sam wrote:\n> Where are the keys?", labels = listOf("SENT")) }
        assertTrue("AJ" in learn().names, "${learn().names}")
    }

    @Test
    fun `someone else writing from the reader's address, under their own name, isn't the reader`() {
        repeat(2) { put("Jordan Blake <alex.blake@example.org>", "sam@example.org", "Sam,\n\nThe car is booked.\n\nThanks,\nJordan", labels = listOf("SENT")) }
        put("Alex Blake <alex.blake@example.org>", "sam@example.org", "Sam,\n\nSee you then.", labels = listOf("SENT"))
        val names = learn().names
        assertTrue("Alex Blake" in names, "$names")
        for (n in listOf("Jordan Blake", "Jordan")) assertFalse(n in names, "$n in $names")
        val sentOnly = Reader.of(mine, listOf("Alex Blake", "Jordan Blake", "A. Blake"))
        assertEquals(listOf("Alex Blake", "Alex"), sentOnly.names, "no account name: the one most used on sent mail says whose first name it is")
    }

    /** The names learned when the main address goes out under [main], and the other one under [other]. */
    private fun learnAs(main: String?, other: String? = null) = Reader.learn(store, setOf(alex), mine) { if (it == "alex@example.org") main else other }.names

    /** Mail as a team's address has it: two colleagues write from it and are greeted in it, one under the team's name. */
    private fun teamMail(address: String, team: String) {
        repeat(3) { put("Sam at Acme <$address>", "client@example.org", "Hello,\n\nIt is fixed.\n\nThanks,\nSam", labels = listOf("SENT")) }
        repeat(2) { put("$team <$address>", "client@example.org", "Hello,\n\nIt is sent.\n\nThanks,\nKim", labels = listOf("SENT")) }
        repeat(2) { put(address, "client@example.org", "Hello,\n\nIt is here.\n\nThanks,\nJules", labels = listOf("SENT")) }
        repeat(2) { put("Client <client@example.org>", address, "Hi Robin,\n\nIt is broken again.") }
    }

    @Test
    fun `an account named for a company or a team has its whole name alone, and no colleague's (#792)`() {
        teamMail("alex@example.org", "Acme Support")
        // "Alex Sales" could be a person: read as a team's, as a colleague told as "you" is worse than a name not known.
        for (team in listOf("Acme Support", "Alex Sales", "Acme GmbH")) assertEquals(listOf(team), learnAs(team), team)
    }

    @Test
    fun `with no account name, a team's name most used on sent mail is no first name either (#792)`() {
        repeat(4) { put("Acme Support <alex@example.org>", "client@example.org", "Hello,\n\nIt is sent.\n\nThanks,\nKim", labels = listOf("SENT")) }
        teamMail("alex@example.org", "Acme Support")
        assertEquals(listOf("Acme Support"), learnAs(null))
    }

    @Test
    fun `a person with a team's address too is learned from their own, and on the team's by their name (#792)`() {
        teamMail("alex.blake@example.org", "Acme Support")
        put("Alex at Acme <alex.blake@example.org>", "client@example.org", "Hello,\n\nOn my way.", labels = listOf("SENT"))
        repeat(2) { put("Robin <robin@example.org>", "alex@example.org", "Hi Papa,\n\nCan you pick me up at four?") }
        val names = learnAs("Alex Blake", "Acme Support")
        for (n in listOf("Alex Blake", "Alex", "Mr Blake", "Papa", "Alex at Acme", "Acme Support")) assertTrue(n in names, "$n in $names")
        for (n in listOf("Sam at Acme", "Sam", "Kim", "Jules", "Robin", "Acme", "Mr Support")) assertFalse(n in names, "$n in $names")
    }

    @Test
    fun `a team's address with no account name is known by its sent mail, and greetings to it aren't learned (#792)`() {
        repeat(4) { put("Acme Support <alex.blake@example.org>", "client@example.org", "Hello,\n\nIt is sent.", labels = listOf("SENT")) }
        teamMail("alex.blake@example.org", "Acme Support")
        val names = learnAs("Alex Blake", null)
        assertTrue("Alex" in names, "$names")
        for (n in listOf("Robin", "Jules", "Kim", "Sam", "Acme")) assertFalse(n in names, "$n in $names")
    }

    @Test
    fun `a person whose own account has no name is still learned from beside a team's (#792)`() {
        teamMail("alex.blake@example.org", "Acme Support")
        put("Alex Blake <alex@example.org>", "sam@example.org", "Sam,\n\nSee you there.", labels = listOf("SENT"))
        repeat(2) { put("Robin <robin@example.org>", "alex@example.org", "Hi Papa,\n\nCan you pick me up at four?") }
        val names = learnAs(null, "Acme Support")
        for (n in listOf("Alex Blake", "Alex", "Papa", "Acme Support")) assertTrue(n in names, "$n in $names")
        for (n in listOf("Sam at Acme", "Sam", "Kim", "Jules", "Robin", "Acme")) assertFalse(n in names, "$n in $names")
    }

    @Test
    fun `a company's name before the reader's on sent mail isn't their first name (#792)`() {
        val names = Reader.of(mine, listOf("Acme - Alex"), listOf("Alex Blake", "Acme Support")).names
        assertTrue("Acme - Alex" in names && "Alex" in names, "$names")
        assertFalse("Acme" in names, "$names")
    }

    @Test
    fun `with no company named, the first word of each name of theirs is one, as a longer form of it (#792)`() {
        val names = Reader.of(mine, listOf("Elizabeth (Liz) Blake"), listOf("Liz Blake")).names
        for (n in listOf("Elizabeth", "Liz")) assertTrue(n in names, "$n in $names")
    }

    @Test
    fun `each address's account name is asked for once, however much was sent (#792)`() {
        teamMail("alex@example.org", "Acme Support")
        val asked = mutableListOf<String>()
        Reader.learn(store, setOf(alex), mine) { asked += it; if (it == "alex@example.org") "Acme Support" else null }
        assertEquals(mine.toList(), asked)
    }

    @Test
    fun `only a team's names, and an address used as one, leave colleagues out without the store too (#792)`() {
        assertEquals(listOf("Acme Support"), Reader.of(mine, listOf("alex@example.org", "Acme Support", "Sam at Acme")).names)
    }

    @Test
    fun `a joined word names a team too, and an address is no team's name (#792)`() {
        for (n in listOf("Acme Support-Team", "L'Équipe Acme", "L’Équipe Acme", "Blake-Stiftung")) assertTrue(Reader.isOrganisation(n), n)
        for (n in listOf("info@example.org", "Anne-Marie O'Brien")) assertFalse(Reader.isOrganisation(n), n)
    }

    @Test
    fun `Dice's user is named as the person, and as the company only when no one else is named (#792)`() {
        val both = Reader.of(mine, emptyList(), listOf("Alex Blake", "Acme Customer Support")).asCurrentUser()
        assertEquals("Alex Blake", both.name)
        assertTrue("Acme Customer Support" in both.aliases, "${both.aliases}")
        val oneWord = Reader.of(mine, emptyList(), listOf("Alex", "Acme Support")).asCurrentUser()
        assertEquals("Alex", oneWord.name, "a person's one word before a company's two")
        val company = Reader.of(mine, listOf("Sam at Acme"), listOf("Acme Support")).asCurrentUser()
        assertEquals("Acme Support", company.name)
        assertEquals(emptyList(), company.aliases.toList())
    }

    @Test
    fun `a person's account is learned from as before (#792)`() {
        repeat(2) { put("Alex Blake <alex@example.org>", "sam@example.org", "Sam,\n\nThe keys are under the mat.\n\nCheers,\nAJ", labels = listOf("SENT")) }
        put("Alex J. Blake <alex@example.org>", "sam@example.org", "Sam,\n\nSee you there.", labels = listOf("SENT"))
        repeat(2) { put("Robin <robin@example.org>", "alex@example.org", "Hi Papa,\n\nCan you pick me up at four?") }
        val names = learnAs("Alex Blake")
        for (n in listOf("Alex Blake", "Alex J. Blake", "Alex", "Mr Blake", "AJ", "Papa")) assertTrue(n in names, "$n in $names")
        for (n in listOf("Morgan Church", "Robin Price", "Alex")) assertFalse(Reader.isOrganisation(n), n)
    }

    @Test
    fun `none of one letter, an address or 'you'`() {
        val reader = Reader.of(mine, listOf("A", "you", "alex@example.org", "  Alex   Blake "), learned = listOf("J", "J", "You", "You"))
        assertEquals(listOf("Alex Blake", "Alex"), reader.names)
    }

    @Test
    fun `greetings and sign-offs`() {
        assertEquals("Alex", Reader.greeting("Hi Alex,\nthanks"))
        assertEquals("Herr Blake", Reader.greeting("Sehr geehrter Herr Blake,\n\nanbei"))
        assertEquals("Alex", Reader.greeting("Bonjour Alex !"))
        assertEquals("Alex", Reader.greeting("Alex,\n\nthe plumber comes at nine."))
        assertNull(Reader.greeting("Hi all,"))
        assertNull(Reader.greeting("Hi there, quick one"))
        assertNull(Reader.greeting("Yes, that works."))
        assertNull(Reader.greeting("Hi Alex and Sam,"))
        assertEquals("Alex", Reader.signOff("See you.\n\nThanks, Alex"))
        assertEquals("Alex Blake", Reader.signOff("See you.\n\nViele Grüße\nAlex Blake"))
        assertNull(Reader.signOff("See you.\n\nSent from my phone"))
    }

    @Test
    fun `a name someone else in the conversation has too is left to the model`() {
        val reader = Reader.of(mine, listOf("Alex Blake"), accountNames = listOf("Alex Blake"))
        assertEquals(listOf("Alex Blake", "Mrs Blake", "Mr Blake", "Ms Blake", "Dr Blake", "Alex"), reader.names)
        assertEquals(listOf("Alex Blake", "Mrs Blake", "Mr Blake", "Ms Blake", "Dr Blake"), reader.namesIn(listOf("Alex Morgan", "Sam")))
        assertEquals(emptyList(), reader.namesIn(listOf("Alex Blake")), "the same name: none of its forms")
    }

    @Test
    fun `either apostrophe is the same name, learning as checking`() {
        val reader = Reader.of(mine, listOf("D’Arcy Blake"), accountNames = listOf("D'Arcy O'Brien"))
        assertTrue("D’Arcy Blake" in reader.names, "the sent name has the reader's first name: ${reader.names}")
        assertEquals(listOf("D'Arcy O'Brien", "D’Arcy Blake", "D'Arcy"), reader.namesIn(listOf("Sam O’Brien")), "a Sam O’Brien leaves Mr O'Brien to the model")
    }

    @Test
    fun `the same reader, as Dice's extraction is told of its user`() {
        val known = Reader.of(mine, listOf("Alex Blake"), learned = listOf("Papa", "Papa")).asCurrentUser()
        assertEquals("The user in the conversation", known.role)
        assertEquals("Alex Blake", known.name)
        assertEquals(listOf("Alex", "Papa"), known.aliases.sorted())
        assertEquals("reader:alex.blake@example.org", known.id)
    }

    @Test
    fun `a first line that only greets or thanks, or a word in lower case, isn't a name`() {
        assertNull(Reader.greeting("Hi,\n\nquick one"))
        assertNull(Reader.greeting("Thanks!\n\nGot it."))
        assertNull(Reader.greeting("Great!"))
        assertNull(Reader.greeting("Hello again,\n\nany news?"))
        assertNull(Reader.greeting("Dear sirs,"))
        repeat(2) { put("Robin <robin@example.org>", "alex@example.org", "Hi,\n\nquick one") }
        repeat(2) { put("Robin <robin@example.org>", "alex@example.org", "Hello again,\n\nany news?") }
        val names = learn().names
        assertFalse("Hi" in names || "again" in names, "$names")
    }

    @Test
    fun `spam, and mail that only claims the reader's address, names no one`() {
        for (labels in listOf(listOf("SPAM"), listOf("INBOX"))) repeat(2) {
            put("Bank Notice <alex@example.org>", "alex@example.org", "Your account is locked.\n\nRegards,\nBank Team", labels = labels)
        }
        repeat(2) { put("Prize Desk <prize@example.org>", "alex@example.org", "Dear Beneficiary,\n\nClaim now.", labels = listOf("SPAM")) }
        val names = learn().names
        for (n in listOf("Bank Notice", "Bank", "Bank Team", "Beneficiary")) assertFalse(n in names, "$n in $names")
    }
    @Test
    fun `a greeting or sign-off with the name of someone else who writes from the reader's address isn't the reader's`() {
        put("Jordan Blake <alex@example.org>", "sam@example.org", "Sam,\n\nThe car is booked.", labels = listOf("SENT"))
        repeat(2) { put("Robin <robin@example.org>", "alex@example.org", "Hi Jordan,\n\nIs the car free on Friday?") }
        repeat(2) { put("alex@example.org", "sam@example.org", "Sam,\n\nSee you then.\n\nThanks,\nJordan", labels = listOf("SENT")) }
        repeat(2) { put("Client <client@example.org>", "alex@example.org", "Dear Mr Blake,\n\nThe invoice is attached.") }
        val names = learn().names
        assertFalse("Jordan" in names, "$names")
        assertTrue("Mr Blake" in names, "$names")
    }

    @Test
    fun `with no account name, the name most used on sent mail is counted over every label it was sent with`() {
        for (labels in listOf(listOf("SENT"), listOf("SENT", "INBOX"), listOf("SENT", "IMPORTANT"))) put("Jordan Blake <alex@example.org>", "sam@example.org", "Sam,\n\nBooked.", labels = labels)
        repeat(2) { put("Alex Blake <alex@example.org>", "sam@example.org", "Sam,\n\nSee you.", labels = listOf("SENT")) }
        val names = Reader.learn(store, setOf(alex), mine) { null }.names
        assertEquals(listOf("Jordan Blake", "Jordan"), names)
    }

    @Test
    fun `an account name that is only an address leaves the sent mail to say whose first name it is`() {
        repeat(2) { put("Alex Blake <alex@example.org>", "sam@example.org", "Sam,\n\nSee you.", labels = listOf("SENT")) }
        val names = Reader.learn(store, setOf(alex), mine) { "alex@example.org" }.names
        assertEquals(listOf("Alex Blake", "Alex"), names)
    }
}
