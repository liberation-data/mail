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

    @Test
    fun `none of one letter, an address or "you"`() {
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
