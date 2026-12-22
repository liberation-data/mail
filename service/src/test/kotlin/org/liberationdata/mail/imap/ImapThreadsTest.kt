package org.liberationdata.mail.imap

import com.icegreen.greenmail.user.GreenMailUser
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.conversationOf
import org.liberationdata.mail.sync.SyncStoppedException
import java.nio.file.Files
import java.util.Date
import java.util.Properties
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/** Threads from headers on an IMAP account (#286): GreenMail, made-up mail only. */
class ImapThreadsTest {
    private val green = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort()).apply { start() }
    private val email = "ada@example.org"
    private val password = "made-up-app-password"
    private val user: GreenMailUser = green.setUser(email, email, password)
    private val dir = Files.createTempDirectory("imap-threads-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account(email, "imap")
    private val settings = ImapSettings(Presets.OTHER, null, "127.0.0.1", green.imap.port, Security.NONE, username = email)
    private val connection = ImapConnection(settings, { password })
    private val session = Session.getInstance(Properties())
    private val hosts get() = green.managers.imapHostManager

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        connection.close()
        green.stop()
        store.close()
        dir.deleteRecursively()
    }

    private fun sync(log: (String) -> Unit = {}, stop: () -> Boolean = { false }) = ImapSync(connection, store, email, batchSize = 2, log = log, stop = stop).run()

    private fun message(subject: String, id: String, from: String = "Tess <tess@example.com>", to: String = email, headers: Map<String, String> = emptyMap(), at: Long = 1_700_000_000_000): MimeMessage =
        MimeMessage(session).apply {
            setFrom(InternetAddress(from))
            setRecipients(Message.RecipientType.TO, to)
            setSubject(subject)
            sentDate = Date(at)
            setText("The words of $subject.")
            saveChanges()
            setHeader("Message-ID", "<$id>")
            for ((k, v) in headers) setHeader(k, v)
        }

    private fun folder(name: String) = if (name == "INBOX") hosts.getInbox(user) else (hosts.getFolder(user, name) ?: hosts.createMailbox(user, name))

    private fun append(name: String, m: MimeMessage, vararg flags: Flags.Flag, at: Long = 1_700_000_000_000): Long =
        folder(name).appendMessage(m, Flags().apply { flags.forEach(::add) }, Date(at))

    /** The conversation of each stored message, by its Message-ID. */
    private fun conversations(): Map<String, String> =
        store.messages(store.held(acct).map { it.id }).associate { it.messageId!! to store.thread(it.threadId)!!.conversationOf }

    private fun assertOneConversation(vararg ids: String) {
        val c = conversations()
        assertEquals(1, ids.map { c.getValue(it) }.distinct().size, "one conversation: $c")
    }

    @Test
    fun `a reply in the Inbox to a message in Sent joins it, the reply read first`() {
        append("Sent", message("Picnic", "picnic@example.org", from = email, to = "tess@example.com"), Flags.Flag.SEEN)
        append("INBOX", message("Answer about Picnic", "re1@example.com", headers = mapOf("In-Reply-To" to "<picnic@example.org>", "References" to "<picnic@example.org>")), at = 1_700_000_100_000)
        append("INBOX", message("Answer about Picnic", "re2@example.com", from = "Ben <ben@example.net>", headers = mapOf("In-Reply-To" to "<picnic@example.org>", "References" to "<picnic@example.org>")), at = 1_700_000_200_000)
        sync()
        assertOneConversation("picnic@example.org", "re1@example.com", "re2@example.com")
    }

    @Test
    fun `a reply stored before the message it answers joins it when that arrives`() {
        append("INBOX", message("Answer about Boats", "re@example.com", headers = mapOf("In-Reply-To" to "<boats@example.org>", "References" to "<start@example.com> <boats@example.org>")), at = 1_700_000_100_000)
        sync()
        append("Sent", message("Answer about Boats", "boats@example.org", from = email, to = "tess@example.com", headers = mapOf("In-Reply-To" to "<start@example.com>", "References" to "<start@example.com>")), Flags.Flag.SEEN)
        sync()
        assertOneConversation("boats@example.org", "re@example.com")
        append("INBOX", message("Boats", "start@example.com"), at = 1_699_000_000_000)
        sync()
        assertOneConversation("start@example.com", "boats@example.org", "re@example.com")
    }

    @Test
    fun `a reply with a long folded References joins the message it names`() {
        val earlier = (1..60).map { "earlier-$it-0123456789abcdef0123456789abcdef@mail.example.com" }
        append("Sent", message("Long one", "long@example.org", from = email, to = "tess@example.com"), Flags.Flag.SEEN)
        val refs = (listOf("long@example.org") + earlier).joinToString("\r\n ") { "<$it>" }
        append("INBOX", message("Answer about Long one", "re-long@example.com", headers = mapOf("References" to refs, "In-Reply-To" to "<${earlier.last()}>")), at = 1_700_000_100_000)
        sync()
        assertOneConversation("long@example.org", "re-long@example.com")
    }

    @Test
    fun `a chain read out of order is one conversation`() {
        append("INBOX", message("Answer about Tea", "c@example.com", headers = mapOf("In-Reply-To" to "<b@example.org>", "References" to "<a@example.com> <b@example.org>")), at = 1_700_000_300_000)
        append("INBOX", message("Tea", "a@example.com"), at = 1_700_000_000_000)
        sync()
        append("Sent", message("Answer about Tea", "b@example.org", from = email, to = "tess@example.com", headers = mapOf("In-Reply-To" to "<a@example.com>", "References" to "<a@example.com>")), Flags.Flag.SEEN)
        sync()
        assertOneConversation("a@example.com", "b@example.org", "c@example.com")
    }

    @Test
    fun `a message moved to another folder elsewhere keeps its conversation`() {
        append("Sent", message("Bikes", "bikes@example.org", from = email, to = "tess@example.com"), Flags.Flag.SEEN)
        val uid = append("INBOX", message("Answer about Bikes", "re-bikes@example.com", headers = mapOf("In-Reply-To" to "<bikes@example.org>")), at = 1_700_000_100_000)
        sync()
        assertOneConversation("bikes@example.org", "re-bikes@example.com")
        append("Archive", message("Answer about Bikes", "re-bikes@example.com", headers = mapOf("In-Reply-To" to "<bikes@example.org>")), Flags.Flag.SEEN, at = 1_700_000_100_000)
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false)
        folder("INBOX").expunge()
        sync()
        assertOneConversation("bikes@example.org", "re-bikes@example.com")
        // And the one it answers moved too.
        append("Archive", message("Bikes", "bikes@example.org", from = email, to = "tess@example.com"), Flags.Flag.SEEN)
        val sentUid = folder("Sent").messageUids.max()
        folder("Sent").setFlags(Flags(Flags.Flag.DELETED), true, sentUid, null, false)
        folder("Sent").expunge()
        sync()
        assertOneConversation("bikes@example.org", "re-bikes@example.com")
    }

    @Test
    fun `replies to a message Mail doesn't hold are one conversation, and it joins them when it comes`() {
        // Sent from elsewhere, kept in a folder Mail doesn't sync: no copy here for the replies to join.
        append("Projects", message("Kayaks", "kayaks@example.org", from = email, to = "tess@example.com, ben@example.net"), Flags.Flag.SEEN)
        append("INBOX", message("Answer about Kayaks", "k1@example.com", headers = mapOf("In-Reply-To" to "<kayaks@example.org>", "References" to "<kayaks@example.org>")), at = 1_700_000_100_000)
        append("INBOX", message("Answer about Kayaks", "k2@example.net", from = "Ben <ben@example.net>", headers = mapOf("In-Reply-To" to "<kayaks@example.org>", "References" to "<kayaks@example.org>")), at = 1_700_000_200_000)
        sync()
        assertOneConversation("k1@example.com", "k2@example.net")
        // A third, read in a later round, joins them too; so does the message itself, once it is somewhere Mail syncs.
        append("INBOX", message("Answer about Kayaks", "k3@example.com", headers = mapOf("In-Reply-To" to "<kayaks@example.org>", "References" to "<kayaks@example.org>")), at = 1_700_000_300_000)
        sync()
        assertOneConversation("k1@example.com", "k2@example.net", "k3@example.com")
        append("Sent", message("Kayaks", "kayaks@example.org", from = email, to = "tess@example.com, ben@example.net"), Flags.Flag.SEEN)
        sync()
        assertOneConversation("kayaks@example.org", "k1@example.com", "k2@example.net", "k3@example.com")
    }

    @Test
    fun `a reply joins another that names the same message only in its References`() {
        append("INBOX", message("Answer about Paint", "p1@example.com", headers = mapOf("In-Reply-To" to "<paint@example.org>", "References" to "<paint@example.org>")), at = 1_700_000_100_000)
        sync()
        // An answer to an answer Mail doesn't hold either: the one message both name is the first.
        append("INBOX", message("More on Paint", "p3@example.net", from = "Ben <ben@example.net>", headers = mapOf("In-Reply-To" to "<p2@example.org>", "References" to "<paint@example.org> <p2@example.org>")), at = 1_700_000_300_000)
        sync()
        assertOneConversation("p1@example.com", "p3@example.net")
    }

    @Test
    fun `mail stored before replies to a message not held were joined is joined once, nothing moved or lost`() {
        append("INBOX", message("Answer about Rope", "r1@example.com", headers = mapOf("In-Reply-To" to "<rope@example.org>")), at = 1_700_000_100_000)
        append("INBOX", message("Answer about Rope", "r2@example.net", from = "Ben <ben@example.net>", headers = mapOf("In-Reply-To" to "<rope@example.org>")), at = 1_700_000_200_000)
        append("INBOX", message("Something else", "else@example.com"), at = 1_700_000_300_000)
        sync()
        // As a store kept before: each reply its own conversation, and the account not yet joined again.
        store.clearConversationsForTest()
        store.saveAccount(store.account(acct)!!.copy(siblingsJoined = null))
        val before = store.held(acct).map { it.id to store.messages(listOf(it.id)).single().threadId }.toSet()
        assertEquals(3, conversations().values.distinct().size)
        sync()
        assertOneConversation("r1@example.com", "r2@example.net")
        assertEquals(2, conversations().values.distinct().size)
        // Every message still there, once, in the thread it was in: only conversations changed.
        assertEquals(before, store.held(acct).map { it.id to store.messages(listOf(it.id)).single().threadId }.toSet())
        assertEquals(true, store.account(acct)!!.siblingsJoined)
        // Once: a later round doesn't do it again.
        store.clearConversationsForTest()
        sync()
        assertEquals(3, conversations().values.distinct().size)
    }

    @Test
    fun `replies to a message not held are joined by a stored pass stopped after one batch, and one run again`() {
        for (i in 1..4) append("INBOX", message("Answer about Sails", "s$i@example.com", headers = mapOf("In-Reply-To" to "<sails@example.org>")), at = 1_700_000_000_000 + i * 100_000)
        sync()
        store.clearConversationsForTest()
        // Stopped after its first batch of one: that one finds every other reply through the message they answer.
        var batches = 0
        assertEquals(1, store.joinStoredConversations(acct, batch = 1, stop = { batches++ >= 1 }))
        assertOneConversation("s1@example.com", "s2@example.com", "s3@example.com", "s4@example.com")
        // Run again whole, as the next round does while the account isn't marked: nothing comes apart.
        assertEquals(4, store.joinStoredConversations(acct, batch = 1))
        assertOneConversation("s1@example.com", "s2@example.com", "s3@example.com", "s4@example.com")
    }

    @Test
    fun `a stored pass leaves out a message deleted after its ids were read`() {
        for (i in 1..4) append("INBOX", message("Answer about Sails", "s$i@example.com", headers = mapOf("In-Reply-To" to "<sails@example.org>")), at = 1_700_000_000_000 + i * 100_000)
        sync()
        store.clearConversationsForTest()
        val last = store.held(acct).map { it.id }.max()
        var asked = false
        val stop = { if (!asked) { asked = true; store.deleteMessages(listOf(last)) }; false }
        assertEquals(3, store.joinStoredConversations(acct, batch = 1, stop = stop))
        assertEquals(3, conversations().size)
        assertEquals(1, conversations().values.distinct().size)
    }

    @Test
    fun `a reply to a message not held, moved to a new conversation, stays out of its siblings' until Undo`() {
        append("INBOX", message("Answer about Oars", "o1@example.com", headers = mapOf("In-Reply-To" to "<oars@example.org>")), at = 1_700_000_100_000)
        append("INBOX", message("Answer about Oars", "o2@example.net", from = "Ben <ben@example.net>", headers = mapOf("In-Reply-To" to "<oars@example.org>")), at = 1_700_000_200_000)
        sync()
        assertOneConversation("o1@example.com", "o2@example.net")
        val o2 = store.held(acct).map { it.id }.let { store.messages(it) }.single { it.messageId == "o2@example.net" }.id
        val split = assertIs<MailStore.SplitResult.Done>(store.splitOff(o2)).split
        assertNotEquals(conversations().getValue("o1@example.com"), conversations().getValue("o2@example.net"))
        // A third reply to the same message joins the first, not the one moved; nor does a pass over stored mail.
        append("INBOX", message("Answer about Oars", "o3@example.com", headers = mapOf("In-Reply-To" to "<oars@example.org>")), at = 1_700_000_300_000)
        sync()
        store.joinStoredConversations(acct)
        assertOneConversation("o1@example.com", "o3@example.com")
        assertNotEquals(conversations().getValue("o1@example.com"), conversations().getValue("o2@example.net"))
        store.rejoin(split)
        assertOneConversation("o1@example.com", "o2@example.net", "o3@example.com")
    }

    @Test
    fun `a new account is marked joined from the start, so the stored pass never runs for it`() {
        append("INBOX", message("Answer about Nets", "n1@example.com", headers = mapOf("In-Reply-To" to "<nets@example.org>")), at = 1_700_000_100_000)
        val logged = ArrayList<String>()
        sync(log = { logged += it })
        assertEquals(true, store.account(acct)!!.siblingsJoined)
        assertEquals(emptyList(), logged.filter { "conversations of" in it })
    }

    @Test
    fun `a round stopped before the stored pass is marked done leaves the account to be joined next round`() {
        append("INBOX", message("Answer about Masts", "m1@example.com", headers = mapOf("In-Reply-To" to "<masts@example.org>")), at = 1_700_000_100_000)
        append("INBOX", message("Answer about Masts", "m2@example.net", from = "Ben <ben@example.net>", headers = mapOf("In-Reply-To" to "<masts@example.org>")), at = 1_700_000_200_000)
        sync()
        store.clearConversationsForTest()
        store.saveAccount(store.account(acct)!!.copy(subjectsJoined = null, siblingsJoined = null))
        // Stopped (quitting, signing out) once the subjects' pass is done: the next writes are the siblings' pass and its mark.
        var stopping = false
        assertFailsWith<SyncStoppedException> { sync(log = { if ("by their subjects" in it) stopping = true }, stop = { stopping }) }
        assertEquals(null, store.account(acct)!!.siblingsJoined)
        sync()
        assertEquals(true, store.account(acct)!!.siblingsJoined)
        assertOneConversation("m1@example.com", "m2@example.net")
    }
}
