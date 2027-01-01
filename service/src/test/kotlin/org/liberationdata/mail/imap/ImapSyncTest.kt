package org.liberationdata.mail.imap

import com.icegreen.greenmail.user.GreenMailUser
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.activation.DataHandler
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import jakarta.mail.util.ByteArrayDataSource
import org.eclipse.angus.mail.imap.IMAPFolder
import org.liberationdata.mail.accounts.KeyringNotOpenException
import org.liberationdata.mail.accounts.KeyringState
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.sync.NamesAgain
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.conversationOf
import org.liberationdata.mail.sync.ContentFetcher
import org.liberationdata.mail.sync.SyncStoppedException
import java.nio.file.Files
import java.util.Date
import java.util.Properties
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** An IMAP account synced from GreenMail, an IMAP server inside the test: never a real mailbox. */
class ImapSyncTest {
    private val green = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort()).apply { start() }
    private val email = "ada@example.org"
    private val password = "made-up-app-password"
    private val user: GreenMailUser = green.setUser(email, email, password)
    private val dir = Files.createTempDirectory("imap-sync-test")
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

    private fun sync() = ImapSync(connection, store, email, batchSize = 2, log = {}, forget = org.liberationdata.mail.sync.ForgetsBeside(store)).run()

    private fun message(subject: String, from: String = "Tess <tess@example.com>", to: String = email, id: String? = null, inReplyTo: String? = null, at: Long = 1_700_000_000_000): MimeMessage =
        MimeMessage(session).apply {
            setFrom(InternetAddress(from))
            setRecipients(Message.RecipientType.TO, to)
            setSubject(subject)
            sentDate = Date(at)
            setText("The words of $subject.\nMore of them.")
            if (inReplyTo != null) setHeader("In-Reply-To", "<$inReplyTo>")
            saveChanges()
            if (id != null) setHeader("Message-ID", "<$id>")
        }

    private fun folder(name: String) = if (name == "INBOX") hosts.getInbox(user) else (hosts.getFolder(user, name) ?: hosts.createMailbox(user, name))

    private fun append(name: String, m: MimeMessage, vararg flags: Flags.Flag, at: Long = 1_700_000_000_000): Long =
        folder(name).appendMessage(m, Flags().apply { flags.forEach(::add) }, Date(at))

    private fun inbox(place: Place = Place.INBOX) = store.threads(acct, place, 100, null)

    @Test
    fun `a first sync stores every folder's mail as Gmail's is, flags as labels, replies joined by Message-ID`() {
        append("INBOX", message("Lunch", id = "lunch@example.com"), at = 1_700_000_000_000)
        append("INBOX", message("Seen and flagged", id = "flag@example.com"), Flags.Flag.SEEN, Flags.Flag.FLAGGED, at = 1_700_000_100_000)
        append("INBOX", message("Third", id = "third@example.com"), at = 1_700_000_200_000)
        append("Sent", message("Re: Lunch", from = email, to = "tess@example.com", id = "reply@example.org", inReplyTo = "lunch@example.com"), Flags.Flag.SEEN, at = 1_700_000_300_000)
        append("Trash", message("Old"), Flags.Flag.SEEN)
        append("Junk", message("Buy now"))
        sync()

        val threads = inbox()
        assertEquals(listOf("Third", "Seen and flagged", "Lunch"), threads.map { it.subject })
        assertEquals(listOf(true, false, true), threads.map { it.unread })
        assertEquals(listOf(false, true, false), threads.map { it.flagged })
        assertEquals("tess@example.com", threads.first().latestFromEmail)
        assertEquals(1, inbox(Place.SENT).size)
        assertEquals(1, inbox(Place.TRASH).size)
        assertEquals(1, inbox(Place.FLAGGED).size)
        // Junk is kept, as Gmail's Spam is, and listed in Junk alone (#850).
        assertEquals(listOf("Buy now"), inbox(Place.JUNK).map { it.subject })
        assertEquals(1, store.held(acct).count { it.providerId.startsWith("junk.") })
        assertTrue(threads.none { it.subject == "Buy now" })
        // The reply in Sent and the message it answers are one conversation.
        val lunch = threads.first { it.subject == "Lunch" }
        val reply = inbox(Place.SENT).single()
        assertEquals(store.thread(lunch.id)!!.conversation ?: lunch.id, store.thread(reply.id)!!.conversation ?: reply.id)
        // Each folder's place is kept: its UIDVALIDITY and the highest UID stored.
        val folders = store.folders(acct).associateBy { it.role }
        assertEquals(setOf("inbox", "sent", "trash", "junk"), folders.keys)
        assertEquals(3L, folders["inbox"]!!.messages)
        assertEquals(folder("INBOX").uidValidity, folders["inbox"]!!.uidValidity)
        assertEquals(folder("INBOX").messageUids.max(), folders["inbox"]!!.lastUid)
        assertEquals("ready", store.account(acct)!!.phase)
        assertEquals(6L, store.account(acct)!!.messagesTotal)
        // Read-only: nothing on the server was marked read.
        assertEquals(2, folder("INBOX").unseenCount)
    }

    @Test
    fun `a message's Reply-To is read with its headers, names, groups and encoded words and all (#272)`() {
        append("INBOX", message("Rides", id = "rides@example.com").apply {
            setHeader("Reply-To", "\"Ferri, Bikes\" <Bikes@Ferri.example>, =?UTF-8?Q?J=C3=BCrgen?= <j@example.org>, Team: t@example.net;")
            saveChanges()
            setHeader("Message-ID", "<rides@example.com>")
        })
        append("INBOX", message("Plain", id = "plain@example.com"), at = 1_700_000_100_000)
        sync()
        val nodes = store.messages(store.held(acct).map { it.id }).associateBy { it.subject }
        assertEquals(listOf("bikes@ferri.example", "j@example.org", "t@example.net"), nodes["Rides"]!!.replyToEmails)
        assertNull(nodes["Plain"]!!.replyToEmails)
    }

    @Test
    fun `a reply with References only, and one from a mail app that sends no threading headers, join what they answer`() {
        append("INBOX", message("Plans for the lake", id = "lake@example.com"), at = 1_700_000_000_000)
        append("INBOX", MimeMessage(session).apply {
            setFrom(InternetAddress("Tess <tess@example.com>"))
            setRecipients(Message.RecipientType.TO, email)
            setSubject("Boat hire")
            setText("Which boat?")
            saveChanges()
            setHeader("Message-ID", "<boat@example.com>")
            setHeader("References", "<lake@example.com>")
        }, at = 1_700_000_100_000)
        // An old mail app's reply: a Re: subject and no In-Reply-To or References.
        append("Sent", message("Re: Plans for the lake", from = email, to = "tess@example.com", id = "old-app@example.org"), Flags.Flag.SEEN, at = 1_700_000_200_000)
        append("INBOX", message("Re: Plans for the lake", from = "Stranger <someone@example.net>", to = "list@example.net", id = "stranger@example.net"), at = 1_700_000_300_000)
        sync()

        fun conv(subject: String, place: Place = Place.INBOX) = inbox(place).first { it.subject == subject }.let { store.thread(it.id)!!.conversationOf }
        val lake = conv("Plans for the lake")
        assertEquals(lake, conv("Boat hire"))
        assertEquals(lake, conv("Re: Plans for the lake", Place.SENT))
        assertTrue(inbox().filter { it.subject == "Re: Plans for the lake" }.all { store.thread(it.id)!!.conversationOf != lake }, "a stranger's isn't joined")
        assertEquals(true, store.account(acct)!!.subjectsJoined)
    }

    @Test
    fun `an incremental sync brings new mail, flag changes and removals`() {
        val first = append("INBOX", message("One"))
        append("INBOX", message("Two"), at = 1_700_000_100_000)
        sync()
        assertEquals(2, inbox().size)

        append("INBOX", message("Three"), at = 1_700_000_200_000)
        folder("INBOX").setFlags(Flags(Flags.Flag.SEEN), true, first, null, false)
        folder("INBOX").setFlags(Flags(Flags.Flag.FLAGGED), true, first, null, false)
        sync()
        val threads = inbox().associateBy { it.subject }
        assertEquals(setOf("One", "Two", "Three"), threads.keys)
        assertFalse(threads["One"]!!.unread!!)
        assertTrue(threads["One"]!!.flagged!!)
        assertTrue(threads["Three"]!!.unread!!)

        // Marked \Deleted (on its way out), then expunged: gone either way.
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, first, null, false)
        sync()
        assertEquals(setOf("Two", "Three"), inbox().map { it.subject }.toSet())
        folder("INBOX").expunge()
        sync()
        assertEquals(setOf("Two", "Three"), inbox().map { it.subject }.toSet())
        assertEquals(2, store.held(acct).size)
    }

    @Test
    fun `a folder whose UIDVALIDITY changed has its mail dropped and read again`() {
        append("Sent", message("Before", from = email, to = "tess@example.com", id = "before@example.org"), Flags.Flag.SEEN)
        sync()
        val before = store.folders(acct).single { it.role == "sent" }.uidValidity
        assertEquals(listOf("Before"), inbox(Place.SENT).map { it.subject })

        hosts.deleteMailbox(user, "Sent")
        // GreenMail's UIDVALIDITY is the time in seconds: the folder made again a second later has a new one.
        Thread.sleep(1100)
        append("Sent", message("After", from = email, to = "tess@example.com", id = "after@example.org"), Flags.Flag.SEEN)
        assertNotEquals(before, folder("Sent").uidValidity)
        sync()
        assertEquals(listOf("After"), inbox(Place.SENT).map { it.subject })
        assertEquals(folder("Sent").uidValidity, store.folders(acct).single { it.role == "sent" }.uidValidity)
        // The Message-ID of the message gone is gone too.
        assertTrue(store.copiesOf("before@example.org").isEmpty())
    }

    @Test
    fun `a message moved is in its new folder only, and a folder gone from the server takes its mail with it`() {
        val uid = append("INBOX", message("Moving", id = "moving@example.com"))
        append("Archive", message("Kept", id = "kept@example.com"), Flags.Flag.SEEN)
        sync()
        assertEquals(listOf("Moving"), inbox().map { it.subject })
        assertEquals(listOf("Kept"), inbox(Place.ARCHIVE).map { it.subject })

        // Moved as a server does it: a copy in Archive (a new UID there), the one in INBOX expunged.
        append("Archive", message("Moving", id = "moving@example.com"), Flags.Flag.SEEN, at = 1_700_000_100_000)
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false)
        folder("INBOX").expunge()
        sync()
        assertTrue(inbox().isEmpty())
        assertEquals(setOf("Moving", "Kept"), inbox(Place.ARCHIVE).map { it.subject }.toSet())
        assertEquals(1, store.copiesOf("moving@example.com").size)

        hosts.deleteMailbox(user, "Archive")
        sync()
        assertTrue(inbox(Place.ARCHIVE).isEmpty())
        assertTrue(store.held(acct).none { it.providerId.startsWith("archive.") })
        assertEquals(setOf("inbox"), store.folders(acct).map { it.role }.toSet())
    }

    /** A plan, a reply to it, and a reply to that, in INBOX; the first reply is moved to a new conversation. Gives its UID. */
    private fun splitPlan(): Long {
        append("INBOX", message("Plan", id = "plan@example.com"), at = 1_700_000_000_000)
        val uid = append("INBOX", message("Re: Plan", id = "one@example.com", inReplyTo = "plan@example.com"), at = 1_700_000_001_000)
        append("INBOX", message("Re: Plan", id = "two@example.com", inReplyTo = "one@example.com"), at = 1_700_000_002_000)
        append("Archive", message("Kept", id = "kept@example.com"), Flags.Flag.SEEN)
        sync()
        assertEquals(1, setOf(conv("plan"), conv("one"), conv("two")).size)
        assertIs<MailStore.SplitResult.Done>(store.splitOff(held("one").id))
        assertSplit()
        return uid
    }

    private fun held(name: String) = store.messages(store.copiesOf("$name@example.com")).single()
    private fun conv(name: String) = store.thread(held(name).threadId)!!.conversationOf

    private fun assertSplit() {
        assertEquals(conv("one"), conv("two"), "the reply is with what it answers")
        assertNotEquals(conv("plan"), conv("one"), "and both apart from the plan")
        assertEquals(listOf(held("one").id), store.splitsOf(listOf(acct)).map { it.id }, "one split, by the id its message has now")
        assertEquals(setOf(held("one").id), setOf("one", "two").mapNotNull { store.thread(held(it).threadId)!!.split }.toSet(), "which its threads name")
    }

    private fun expunge(uid: Long) {
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false)
        folder("INBOX").expunge()
    }

    @Test
    fun `a split stays when another app moves its message, and can still be undone (#35)`() {
        val uid = splitPlan()
        val before = held("one").id
        append("Archive", message("Re: Plan", id = "one@example.com", inReplyTo = "plan@example.com"), at = 1_700_000_001_000)
        expunge(uid)
        sync()
        assertNotEquals(before, held("one").id)
        assertSplit()
        sync()
        assertSplit()
        store.rejoin(held("one").id)
        assertEquals(1, setOf(conv("plan"), conv("one"), conv("two")).size)
    }

    @Test
    fun `a Message-ID outside ASCII is kept as mail stored before has it, so replies still join it, and the rest is read as UTF-8 (#595)`() {
        fun raw(subject: String, id: String, inReplyTo: String? = null) = MimeMessage(
            session,
            ("From: Zoë <zoë@example.org>\r\nTo: $email\r\nSubject: $subject\r\nMessage-ID: <$id>\r\n" + inReplyTo?.let { "In-Reply-To: <$it>\r\n" }.orEmpty() +
                "MIME-Version: 1.0\r\nContent-Type: text/plain\r\n\r\nHi\r\n").byteInputStream(),
        )
        append("INBOX", raw("Grüße", "plan@exämple.org"))
        append("INBOX", raw("Antwort", "answer@example.com", inReplyTo = "plan@exämple.org"), at = 1_700_000_001_000)
        sync()
        val (plan, answer) = store.messages(store.held(acct).map { it.id }).sortedBy { it.at }
        assertEquals(listOf("Grüße", "Zoë", "zoë@example.org"), listOf(plan.subject, plan.fromName, plan.fromEmail))
        val before = String("plan@exämple.org".toByteArray(), Charsets.ISO_8859_1)
        assertEquals(listOf(before, before), listOf(plan.messageId, answer.inReplyTo))
        assertEquals(store.thread(plan.threadId)!!.conversationOf, store.thread(answer.threadId)!!.conversationOf)
    }

    @Test
    fun `a split stays when its message is found only a round after it left (#35)`() {
        val uid = splitPlan()
        expunge(uid)
        sync()
        assertNotEquals(conv("plan"), conv("two"), "its reply waits apart")
        append("Archive", message("Re: Plan", id = "one@example.com", inReplyTo = "plan@example.com"), at = 1_700_000_001_000)
        sync()
        assertSplit()
        assertEquals(null, store.splitsOf(listOf(acct)).single().missing)
    }

    @Test
    fun `a split stays when its folder's UIDVALIDITY changes and it is read again (#35)`() {
        splitPlan()
        store.saveFolder(store.folders(acct).single { it.role == "inbox" }.copy(uidValidity = 1))
        sync()
        assertSplit()
    }

    @Test
    fun `replies read before the split's message is back are still put with it (#35)`() {
        splitPlan()
        // With two to a batch, newest first, this and the reply before it are read again a batch before their message.
        append("INBOX", message("Re: Plan", id = "three@example.com", inReplyTo = "one@example.com").apply { setHeader("References", "<plan@example.com> <one@example.com>") }, at = 1_700_000_003_000)
        sync()
        assertEquals(conv("one"), conv("three"))
        store.saveFolder(store.folders(acct).single { it.role == "inbox" }.copy(uidValidity = 1))
        sync()
        assertSplit()
        assertEquals(conv("one"), conv("three"))
    }

    @Test
    fun `a reply that comes while the split's message is away waits with the split (#35)`() {
        val uid = splitPlan()
        expunge(uid)
        append("INBOX", message("Re: Plan", id = "three@example.com", inReplyTo = "one@example.com").apply { setHeader("References", "<plan@example.com> <one@example.com>") }, at = 1_700_000_003_000)
        append("Archive", message("Re: Plan", id = "one@example.com", inReplyTo = "plan@example.com"), at = 1_700_000_001_000)
        sync()
        assertSplit()
        assertEquals(conv("one"), conv("three"))
    }

    @Test
    fun `a split's message back under the id it had is its message again, and may leave again (#35)`() {
        val uid = splitPlan()
        val before = held("one").id
        fun linked() = store.rowsForTest("MATCH (s:Split)-[:SPLITS]->(m:Message) RETURN {m: m.id}").map { it["m"] }
        // Marked \Deleted by another app, and then not.
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false)
        sync()
        assertEquals(true, store.splitsOf(listOf(acct)).single().missing)
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), false, uid, null, false)
        sync()
        assertEquals(before, held("one").id)
        assertSplit()
        assertEquals(null, store.splitsOf(listOf(acct)).single().missing)
        assertEquals(listOf<Any?>(before), linked())
        expunge(uid)
        sync()
        assertEquals(1, store.splitsOf(listOf(acct)).size, "one round without it is not two")
    }

    @Test
    fun `a split undone while its message is away stays undone when it is back (#35)`() {
        val uid = splitPlan()
        val split = held("one").id
        expunge(uid)
        sync()
        assertNotNull(store.rejoin(split))
        append("Archive", message("Re: Plan", id = "one@example.com", inReplyTo = "plan@example.com"), at = 1_700_000_001_000)
        sync()
        assertTrue(store.splitsOf(listOf(acct)).isEmpty())
        assertEquals(1, setOf(conv("plan"), conv("one"), conv("two")).size)
    }

    @Test
    fun `a split goes on by a copy of its message in another folder when its own is deleted (#35)`() {
        val uid = splitPlan()
        append("Archive", message("Re: Plan", id = "one@example.com", inReplyTo = "plan@example.com"), at = 1_700_000_001_000)
        sync()
        assertEquals(2, store.copiesOf("one@example.com").size)
        expunge(uid)
        sync()
        assertSplit()
    }

    @Test
    fun `rounds that end early don't count towards forgetting a split (#35)`() {
        val uid = splitPlan()
        expunge(uid)
        repeat(2) {
            assertFailsWith<SyncStoppedException> { ImapSync(connection, store, email, batchSize = 2, log = {}, stop = { store.copiesOf("one@example.com").isEmpty() }).run() }
        }
        assertEquals(null, store.splitsOf(listOf(acct)).single().missing)
        append("Archive", message("Re: Plan", id = "one@example.com", inReplyTo = "plan@example.com"), at = 1_700_000_001_000)
        sync()
        assertSplit()
    }

    @Test
    fun `a split whose message is deleted for good is forgotten once two rounds don't find it, its reply back with the rest (#35)`() {
        val uid = splitPlan()
        // Another account's copy is not this one's message come back.
        val other = Ids.account("ben@example.org", "imap")
        store.saveFetched(other, listOf(Mapping.parse(other, GmailMessage("inbox.1.1", "inbox.1.1", listOf("INBOX"), null, 1_700_000_001_000, 10, "text/plain",
            mapOf("from" to "Tess <tess@example.com>", "to" to email, "subject" to "Re: Plan", "message-id" to "<one@example.com>", "in-reply-to" to "<plan@example.com>")))))
        expunge(uid)
        // Comes while the message is away, naming the plan too.
        append("INBOX", message("Re: Plan", id = "three@example.com", inReplyTo = "one@example.com").apply { setHeader("References", "<plan@example.com> <one@example.com>") }, at = 1_700_000_003_000)
        sync()
        assertEquals(1, store.splitsOf(listOf(acct)).size)
        assertNotEquals(conv("plan"), conv("three"))
        sync()
        assertTrue(store.splitsOf(listOf(acct)).isEmpty())
        assertEquals(null, store.thread(held("two").threadId)!!.split)
        assertEquals(conv("plan"), conv("three"), "the reply that waited is back too")
        assertEquals(null, store.thread(held("three").threadId)!!.split)
    }

    @Test
    fun `two splits, one inside the other, both stay when their folder comes back with new ids, and can be undone (#35)`() {
        fun fill() {
            append("Archive", message("Plan", id = "plan@example.com"), at = 1_700_000_000_000)
            for ((i, m) in listOf("one" to "plan", "two" to "one", "three" to "two").withIndex()) {
                val references = listOf("plan", "one", "two").take(i + 1).joinToString(" ") { "<$it@example.com>" }
                append("Archive", message("Re: Plan", id = "${m.first}@example.com", inReplyTo = "${m.second}@example.com").apply { setHeader("References", references) }, at = 1_700_000_001_000 + i * 1000L)
            }
        }
        fun assertBoth() {
            assertEquals(3, setOf(conv("plan"), conv("one"), conv("two")).size)
            assertEquals(conv("two"), conv("three"))
            assertEquals(setOf(held("one").id, held("two").id), store.splitsOf(listOf(acct)).map { it.id }.toSet())
            assertEquals(listOf(null, held("one").id, held("two").id, held("two").id), listOf("plan", "one", "two", "three").map { store.thread(held(it).threadId)!!.split })
        }
        fill()
        sync()
        for (n in listOf("one", "two")) assertIs<MailStore.SplitResult.Done>(store.splitOff(held(n).id))
        assertBoth()
        val before = held("one").id
        hosts.deleteMailbox(user, "Archive")
        Thread.sleep(1100) // A new UIDVALIDITY, as above.
        fill()
        sync()
        assertNotEquals(before, held("one").id)
        assertBoth()
        for (n in listOf("one", "two")) store.rejoin(held(n).id)
        assertEquals(1, setOf(conv("plan"), conv("one"), conv("two"), conv("three")).size)
    }

    @Test
    fun `a connection dropped mid-round is made again, and the next round carries on`() {
        for (i in 1..5) append("INBOX", message("M$i"), at = 1_700_000_000_000 + i * 1000L)
        // The server drops the connection after the first batch is stored.
        var dropped = false
        val dropping = ImapSync(connection, store, email, batchSize = 2, log = {}, stop = {
            if (!dropped && store.held(acct).isNotEmpty()) {
                dropped = true
                connection.store().close()
            }
            false
        })
        assertTrue(runCatching { dropping.run() }.isFailure)
        assertEquals(2, inbox().size)
        sync()
        assertEquals(5, inbox().size)

        // Bodies too: a folder kept open for them, dropped, is opened again.
        val files = ContentFiles(dir.resolve("data"))
        val content = ImapContent(connection, store, acct)
        val first = store.messages(store.held(acct).map { it.id }).first()
        assertNotNull(content.fetch(first) { false })
        connection.store().close()
        ContentFetcher(content, store, files, null, concurrency = 1, log = {}).use { it.runOnce(acct) }
        assertTrue(store.messages(store.held(acct).map { it.id }).all { it.bodyFetched == true })
    }

    @Test
    fun `a stopped first sync carries on where it was`() {
        for (i in 1..5) append("INBOX", message("M$i"), at = 1_700_000_000_000 + i * 1000L)
        // Stopped once the first batch is stored.
        val stopping = ImapSync(connection, store, email, batchSize = 2, log = {}, stop = { store.held(acct).isNotEmpty() })
        runCatching { stopping.run() }
        val partial = inbox().size
        assertEquals(2, partial)
        // Newest first: what was stored is the newest.
        assertEquals("M5", inbox().first().subject)
        sync()
        assertEquals(5, inbox().size)
    }

    @Test
    fun `signed out of just before any write of a round, the rest of it writes nothing`() {
        for (i in 1..3) append("INBOX", message("M$i", id = "m$i@example.com"), at = 1_700_000_000_000 + i * 1000L)
        append("Sent", message("Re: M1", from = email, id = "r@example.org"), Flags.Flag.SEEN)
        var writes = 0
        while (true) {
            var left = writes++
            var out = false
            store.arriving = { if (!out && left-- == 0) { store.removeAccount(acct); out = true } }
            val round = runCatching { ImapSync(connection, store, email, batchSize = 2, log = {}, stop = { out }).run() }
            store.arriving = null
            if (!out) break
            assertTrue(round.exceptionOrNull() is SyncStoppedException, "at write $writes: $round")
            for (label in listOf("Account", "Message", "MessageId", "Thread", "Label", "ImapFolder")) assertEquals(0, store.count("MATCH (n:$label) RETURN count(n)", emptyMap()), "$label, at write $writes")
        }
        // Every one was come to: the account, each folder and each batch, and the last round went through.
        assertTrue(writes > 8, "$writes")
        assertEquals(4, store.held(acct).size)
    }

    @Test
    fun `bodies and files come from the server as Gmail's do, without marking anything read`() {
        val pdf = ByteArray(3000) { (it % 251).toByte() }
        val logo = byteArrayOf(1, 2, 3, 4)
        val m = MimeMessage(session).apply {
            setFrom(InternetAddress("Tess <tess@example.com>"))
            setRecipients(Message.RecipientType.TO, email)
            subject = "Invoice"
            sentDate = Date(1_700_000_000_000)
            val alternative = MimeMultipart("alternative").apply {
                addBodyPart(MimeBodyPart().apply { setText("Here is the invoice.\n\n> quoted", "UTF-8") })
                addBodyPart(MimeBodyPart().apply { setContent("<p>Here is the <b>invoice</b>.<img src=\"cid:logo@x\"></p>", "text/html; charset=UTF-8") })
            }
            val related = MimeMultipart("related").apply {
                addBodyPart(MimeBodyPart().apply { setContent(alternative) })
                addBodyPart(MimeBodyPart().apply {
                    dataHandler = DataHandler(ByteArrayDataSource(logo, "image/png"))
                    setHeader("Content-ID", "<logo@x>")
                    disposition = "inline"
                })
            }
            setContent(MimeMultipart("mixed").apply {
                addBodyPart(MimeBodyPart().apply { setContent(related) })
                addBodyPart(MimeBodyPart().apply {
                    dataHandler = DataHandler(ByteArrayDataSource(pdf, "application/pdf"))
                    fileName = "Invoice 0412.pdf"
                    disposition = "attachment"
                })
            })
            saveChanges()
        }
        append("INBOX", m)
        sync()
        val files = ContentFiles(dir.resolve("data"))
        val now = 1_700_000_000_000 + 86_400_000L
        ContentFetcher(ImapContent(connection, store, acct), store, files, null, concurrency = 2, log = {}, clock = { now }).use { it.runOnce(acct) }

        val message = store.held(acct).single()
        val body = store.bodies(listOf(message.id)).values.single()
        assertTrue(body.text!!.startsWith("Here is the invoice."))
        assertTrue(files.html(body.htmlFile!!)!!.contains("<b>invoice</b>"))
        val atts = store.attachmentsOf(listOf(message.id)).values.single()
        val file = atts.single { it.name == "Invoice 0412.pdf" }
        assertEquals("application/pdf", file.mimeType)
        assertEquals(true, file.listed)
        // The server gives the encoded size; the decoded one is worked out from it, near enough.
        assertTrue(kotlin.math.abs(pdf.size - file.size!!) < pdf.size / 20, "size ${file.size}")
        val inline = atts.single { it.contentId == "logo@x" }
        assertEquals(true, inline.inline)
        assertEquals(false, inline.listed)
        // Within 14 days: the files were fetched ahead, the same bytes.
        assertTrue(pdf.contentEquals(Files.readAllBytes(files.file(store.attachment(file.id)!!.localPath!!)!!)))
        assertTrue(logo.contentEquals(Files.readAllBytes(files.file(store.attachment(inline.id)!!.localPath!!)!!)))
        // The list's snippet comes from the body, quotes left out; the thread shows it has a file.
        val thread = inbox().single()
        assertEquals("Here is the invoice.", thread.latestSnippet)
        assertEquals(true, thread.hasAttachments)
        // Nothing was marked read on the server.
        assertEquals(1, folder("INBOX").unseenCount)
        assertTrue(thread.unread!!)
    }

    @Test
    fun `a body and a file in a transfer encoding Jakarta Mail doesn't know come from the server as they are (#686)`() {
        val file = ByteArray(3 * org.liberationdata.mail.gmail.MimeParts.PIECE + 500) { ('a' + it % 26).code.toByte() }
        append("INBOX", MimeMessage(
            session,
            ("From: Tess <tess@example.com>\r\nTo: $email\r\nSubject: Odd\r\nDate: Tue, 14 Nov 2023 22:13:20 +0000\r\nMIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=b\r\n\r\n" +
                "--b\r\nContent-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: x-made-up\r\n\r\nThe words, as they came.\r\n" +
                "--b\r\nContent-Type: application/octet-stream; name=odd.bin\r\nContent-Disposition: attachment; filename=odd.bin\r\n" +
                "Content-Transfer-Encoding: X-Made-Up\r\n\r\n" + String(file) + "\r\n--b--\r\n").byteInputStream(),
        ))
        sync()
        val files = ContentFiles(dir.resolve("data"))
        val now = 1_700_000_000_000 + 86_400_000L
        ContentFetcher(ImapContent(connection, store, acct), store, files, null, concurrency = 2, log = {}, clock = { now }).use { it.runOnce(acct) }

        val message = store.held(acct).single()
        assertEquals("The words, as they came.", store.bodies(listOf(message.id)).values.single().text?.trim())
        val odd = store.attachmentsOf(listOf(message.id)).values.single().single()
        assertEquals("odd.bin", odd.name)
        assertTrue(file.contentEquals(Files.readAllBytes(files.file(store.attachment(odd.id)!!.localPath!!)!!)))
    }

    @Test
    fun `a snippet comes from the words, not the markup, of a text-plain part that is HTML or an HTML-only message`() {
        // A sender that labels its HTML text/plain.
        append("INBOX", MimeMessage(session).apply {
            setFrom(InternetAddress("Shop <shop@example.com>"))
            setRecipients(Message.RecipientType.TO, email)
            subject = "Shipped"
            sentDate = Date(1_700_000_000_000)
            setText("""<div class="x-fragment is-locked" data-id="1"><p>Your order&nbsp;has shipped.</p></div>""", "UTF-8")
            saveChanges()
        }, at = 1_700_000_000_000)
        // Only an HTML part, with a preheader hidden by CSS.
        append("INBOX", MimeMessage(session).apply {
            setFrom(InternetAddress("News <news@example.com>"))
            setRecipients(Message.RecipientType.TO, email)
            subject = "Weekly"
            sentDate = Date(1_700_000_100_000)
            setContent(
                """<html><head><style>p{margin:0}</style></head><body><div style="display:none">Preheader&zwnj;&nbsp;</div><p>This week&#39;s news</p></body></html>""",
                "text/html; charset=UTF-8",
            )
            saveChanges()
        }, at = 1_700_000_100_000)
        sync()
        val files = ContentFiles(dir.resolve("data"))
        ContentFetcher(ImapContent(connection, store, acct), store, files, null, concurrency = 1, log = {}).use { it.runOnce(acct) }
        val snippets = inbox().associate { it.subject to it.latestSnippet }
        assertEquals("Your order has shipped.", snippets["Shipped"])
        assertEquals("Preheader This week's news", snippets["Weekly"])
        // The HTML labelled text/plain is kept, searched and read as its words, not its markup.
        val shipped = store.bodies(store.bodyIds()).values.single { it.subject == "Shipped" }
        assertEquals("Your order has shipped.", shipped.text)
        assertEquals(false, shipped.plain)
    }

    @Test
    fun `mail that came after the folder was opened for bodies gets its body, and one marked bodyless is fetched again`() {
        append("INBOX", message("First"))
        sync()
        val files = ContentFiles(dir.resolve("data"))
        val fetcher = ContentFetcher(ImapContent(connection, store, acct), store, files, null, concurrency = 1, log = {})
        // The fetch keeps INBOX open; then a new message comes.
        fetcher.use { it.runOnce(acct) }
        append("INBOX", message("Second"))
        sync()
        ContentFetcher(ImapContent(connection, store, acct), store, files, null, concurrency = 1, log = {}).use { it.runOnce(acct) }
        val second = store.messages(store.held(acct).map { it.id }).single { store.thread(it.threadId)?.subject == "Second" }
        assertEquals(true, second.bodyFetched)

        // One wrongly marked bodyless (as before this fix) is made waiting again, and fetched.
        store.markBodyless(listOf(second.id))
        assertEquals(1L, store.retryBodyless(acct))
        assertNull(store.messages(listOf(second.id)).single().bodyFetched)
        ContentFetcher(ImapContent(connection, store, acct), store, files, null, concurrency = 1, log = {}).use { it.runOnce(acct) }
        assertEquals(true, store.messages(listOf(second.id)).single().bodyFetched)
        assertEquals(0L, store.retryBodyless(acct))
    }

    @Test
    fun `a message gone from the server gives no body, and the next sync drops it`() {
        val uid = append("INBOX", message("Soon gone"))
        sync()
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false)
        folder("INBOX").expunge()
        val files = ContentFiles(dir.resolve("data"))
        ContentFetcher(ImapContent(connection, store, acct), store, files, null, concurrency = 1, log = {}).use { it.runOnce(acct) }
        assertEquals(false, store.messages(store.held(acct).map { it.id }).single().bodyFetched)
        sync()
        assertTrue(store.held(acct).isEmpty())
        assertNull(inbox().firstOrNull())
        assertNotNull(store.account(acct))
    }

    @Test
    fun `a message deleted on the server takes its body and files with it`() {
        val uid = append("INBOX", message("Soon gone"))
        append("INBOX", message("Staying"))
        sync()
        val files = ContentFiles(dir.resolve("data"))
        ContentFetcher(ImapContent(connection, store, acct), store, files, null, concurrency = 1, log = {}).use { it.runOnce(acct) }
        val bodies = store.bodies(store.held(acct).map { it.id })
        assertEquals(2, bodies.size)
        val goneId = bodies.values.single { it.subject == "Soon gone" }.id
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false)
        folder("INBOX").expunge()
        val forgotten = mutableListOf<Collection<String>>()
        ImapSync(connection, store, email, batchSize = 2, log = {}, forget = org.liberationdata.mail.sync.ForgetsBeside(store) { ids, paths -> forgotten += ids; files.delete(paths) }).run()
        assertEquals(listOf<Collection<String>>(listOf(goneId)), forgotten)
        assertTrue(store.bodies(listOf(goneId)).isEmpty())
        assertEquals(listOf("Staying"), store.bodies(store.held(acct).map { it.id }).values.map { it.subject })
    }

    @Test
    fun `what a message calls those it went to is kept, and read again once for mail stored before that, whatever its folder (#104)`() {
        append("INBOX", message("In", to = "Ada at work <$email>, bo@example.com"))
        val gone = append("INBOX", message("Gone", to = "Ada <$email>"))
        append("Sent", message("Out", from = email, to = "\"Kim, of Out\" <kim@example.com>"))
        sync()
        fun names() = store.messages(store.held(acct).map { it.id }).associate { it.subject to it.toNames }
        val given = mapOf<String?, List<String>?>("In" to listOf("Ada at work", ""), "Gone" to listOf("Ada"), "Out" to listOf("Kim, of Out"))
        assertEquals(given, names())
        store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
        sync()
        assertEquals(3, store.unnamed(acct, 10).size, "never in a round")
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, gone, null, true)
        folder("INBOX").expunge()
        NamesAgain(store, acct, ImapNames(connection, store, acct), log = { error(it) }).run({ false }) {}
        assertEquals(given + ("Gone" to listOf("")), names())
        assertTrue(store.unnamed(acct, 10).isEmpty())
    }

    @Test
    fun `addresses stored before a header's UTF-8 was read as that are read again, recent or suggested or opened, and nothing else (#599)`() {
        val now = System.currentTimeMillis()
        val day = 24 * 3600_000L
        // As it comes from elsewhere, its headers in UTF-8.
        fun raw(subject: String, from: String = "Tess <tess@example.com>", to: String = email, replyTo: String? = null, at: Long) = MimeMessage(
            session,
            ("From: $from\r\nTo: $to\r\n" + replyTo?.let { "Reply-To: $it\r\n" }.orEmpty() + "Subject: $subject\r\nMessage-ID: <$at@example.com>\r\n" +
                "MIME-Version: 1.0\r\nContent-Type: text/plain\r\n\r\nHi\r\n").byteInputStream(),
        )
        append("INBOX", raw("Recent", from = "Zoë <Info@Exämple.org>", at = now - day), at = now - day)
        append("INBOX", raw("Reply", replyTo = "田中@example.net", at = now - 2 * day), at = now - 2 * day)
        append("INBOX", raw("Grüße", at = now - 3 * day), at = now - 3 * day)
        append("INBOX", raw("No sender", from = "Al <voilà@example.org>", at = now - 84 * 3600_000L), at = now - 84 * 3600_000L)
        append("INBOX", raw("Fine", from = "Zoë <zoë@example.org>", at = now - 4 * day), at = now - 4 * day)
        append("Sent", raw("Written", from = email, to = "Bo <bo@exämple.org>", at = now - 400 * day), Flags.Flag.SEEN, at = now - 400 * day)
        append("INBOX", raw("Older", to = "$email, Kim <kim@exämple.org>", at = now - 500 * day), at = now - 500 * day)
        sync()
        fun all() = store.messages(store.held(acct).map { it.id }).associateBy { it.providerId }
        val right = all()
        assertEquals(7, right.size)
        assertEquals(emptyList(), right.values.filter { it.misread() }.map { listOf(it.subject, it.fromName, it.fromEmail, it.toEmails, it.toNames, it.replyToEmails) }, "read right by the sync")
        // As a Mail from before stored them.
        fun misread(t: String) = String(t.toByteArray(), Charsets.ISO_8859_1)
        val before = right.values.filter { it.subject != "Fine" }.map { m ->
            fun some(emails: List<String>?, names: List<String>?) = emails.orEmpty().zip(names.orEmpty()) { e, n -> org.liberationdata.mail.gmail.Address(misread(e).lowercase(), misread(n).ifEmpty { null }) }
            // An "à" had a space in it, and its address was taken for none.
            val from = misread(m.fromEmail!!).lowercase().takeIf { "\u00A0" !in it }?.let { org.liberationdata.mail.gmail.Address(it, m.fromName?.let(::misread)) }
            val to = some(m.toEmails, m.toNames)
            org.liberationdata.mail.gmail.ParsedMessage(m.copy(subject = misread(m.subject!!), fromEmail = from?.email, fromName = from?.name, toEmails = to.map { it.email }, toNames = to.map { it.name.orEmpty() }, replyToEmails = m.replyToEmails?.map { misread(it).lowercase() }), from, to, emptyList())
        }
        store.saveFetched(acct, before)
        for (m in before) if (m.from == null) store.execForTest("MATCH (m:Message {id: \$id}) SET m.fromEmail = null, m.fromName = null", mapOf("id" to m.node.id))
        assertEquals(before.map { it.node.id }.toSet(), all().values.filter { it.misread() }.map { it.id }.toSet())
        val asked = mutableListOf<String?>()
        val names = ImapNames(connection, store, acct)
        val source = object : org.liberationdata.mail.sync.NamesSource {
            override fun headers(messages: List<org.liberationdata.mail.store.MailStore.Unnamed>) = messages.forEach { m -> asked += right.getValue(m.providerId).subject }.let { names.headers(messages) }
        }
        val opened = java.util.concurrent.LinkedBlockingQueue<String>()
        val again = ImapAddressesAgain(store, acct, source, opened, log = { error(it) })
        again.run({ false }) {}
        assertEquals(listOf<String?>("Recent", "Reply", "Grüße", "No sender", "Written"), asked, "newest first, none that is right")
        assertEquals(right.filterValues { it.subject != "Older" }, all().filterValues { it.subject != "Older" }, "all as it would be stored now")
        val (heard, written) = store.correspondents(acct)
        assertEquals(listOf("bo@exämple.org"), written.map { it.email })
        assertTrue("info@exämple.org" in heard.map { it.email } && heard.none { org.liberationdata.mail.gmail.Misread.looksSo(it.email) }, "$heard")
        // The rest as it is opened.
        opened += right.values.single { it.subject == "Older" }.id
        val worker = kotlin.concurrent.thread { runCatching { again.whenOpened { false } } }
        try {
            val until = System.nanoTime() + 20_000_000_000
            while (all() != right) { assertTrue(System.nanoTime() < until, "as opened"); Thread.sleep(10) }
        } finally {
            worker.interrupt(); worker.join(20_000)
        }
        again.run({ false }) {}
        assertEquals(6, asked.size, "once each")
        // One whose sender wrote it so: asked for once a run, and not told of as changed. Nor are headers that didn't come taken for none.
        val fine = right.values.single { it.subject == "Fine" }
        append("INBOX", raw(misread("Grüße"), at = now - 5 * day), at = now - 5 * day)
        sync()
        val asWritten = all().values.single { it.misread() }
        var told = 0
        store.changes.listen { _, _ -> told++ }.use {
            var reads = 0
            fun run(headers: Map<String, String>?) = ImapAddressesAgain(store, acct, object : org.liberationdata.mail.sync.NamesSource {
                override fun headers(messages: List<org.liberationdata.mail.store.MailStore.Unnamed>) = (headers?.let { h -> messages.associate { it.providerId to h } } ?: names.headers(messages)).also { reads++ }
            }, opened, log = { error(it) }).run({ false }) {}
            run(null)
            run(emptyMap())
            assertEquals(2, reads)
        }
        assertEquals(0, told)
        assertEquals(listOf(asWritten, fine), store.messages(listOf(asWritten.id, fine.id)))
    }

    @Test
    fun `a name or a Reply-To that read rightly is none doesn't stay as it was misread (#599)`() {
        val now = System.currentTimeMillis()
        // A name that is the address is none; nor can an address have a space in it, whichever of Unicode's.
        val raw = "From: \"INFO@EXÄMPLE.ORG\" <info@exämple.org>\r\nTo: $email\r\nReply-To: kim\u3000lee@example.org\r\nSubject: Hi\r\nMessage-ID: <1@example.com>\r\n" +
            "MIME-Version: 1.0\r\nContent-Type: text/plain\r\n\r\nHi\r\n"
        append("INBOX", MimeMessage(session, raw.byteInputStream()), at = now)
        sync()
        fun held() = store.messages(store.held(acct).map { it.id }).single()
        val right = held()
        assertEquals(listOf("info@exämple.org", null, null), listOf(right.fromEmail, right.fromName, right.replyToEmails))
        fun misread(t: String) = String(t.toByteArray(), Charsets.ISO_8859_1)
        store.execForTest(
            "MATCH (m:Message {id: \$id}) SET m.fromEmail = \$f, m.fromName = \$n, m.replyToEmails = \$r",
            mapOf("id" to right.id, "f" to misread("info@exämple.org").lowercase(), "n" to misread("INFO@EXÄMPLE.ORG"), "r" to listOf(misread("kim\u3000lee@example.org"))),
        )
        assertTrue(held().misread())
        ImapAddressesAgain(store, acct, ImapNames(connection, store, acct), java.util.concurrent.LinkedBlockingQueue(), log = { error(it) }).run({ false }) {}
        assertEquals(right, held())
        assertEquals(null, inbox().single().latestFromName)
    }

    @Test
    fun `mail put right is searched by its sender and subject as they are now, its files too (#601)`() {
        fun misread(t: String) = String(t.toByteArray(), Charsets.ISO_8859_1)
        val raw = "From: Zoë <zoë@example.org>\r\nTo: $email\r\nSubject: Grüße\r\nMessage-ID: <1@example.com>\r\nMIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n" +
            "--b\r\nContent-Type: text/plain\r\n\r\nSee you\r\n--b\r\nContent-Type: application/pdf; name=plan.pdf\r\nContent-Disposition: attachment\r\n\r\nx\r\n--b--\r\n"
        append("INBOX", MimeMessage(session, raw.byteInputStream()), at = System.currentTimeMillis())
        sync()
        fun held() = store.messages(store.held(acct).map { it.id }).single()
        val right = held()
        fun before() = store.execForTest(
            "MATCH (m:Message {id: \$id}) SET m.fromEmail = \$f, m.fromName = \$n, m.subject = \$s",
            mapOf("id" to right.id, "f" to misread("zoë@example.org").lowercase(), "n" to misread("Zoë"), "s" to misread("Grüße")),
        )
        before()
        org.liberationdata.mail.search.SearchIndex(dir.resolve("search.db")).use { index ->
            var meanwhile = {}
            val source = ImapContent(connection, store, acct)
            val slow = object : org.liberationdata.mail.sync.ContentSource by source {
                override fun fetch(m: org.liberationdata.mail.store.MessageNode, urgent: () -> Boolean) = source.fetch(m, urgent).also { meanwhile() }
            }
            org.liberationdata.mail.sync.ContentFetcher(slow, store, org.liberationdata.mail.store.ContentFiles(dir.resolve("data")), index, concurrency = 1, log = {}).use { content ->
                fun again(searched: (List<org.liberationdata.mail.store.BodyNode>) -> Unit, log: (String) -> Unit = { error(it) }) =
                    ImapAddressesAgain(store, acct, ImapNames(connection, store, acct), java.util.concurrent.LinkedBlockingQueue(), log = log, retryMillis = 1, searched = searched).run({ false }) {}
                fun found() = listOf("Zoë", "Grüße").map { index.search(it, 5).size to index.searchFiles(it, 5, null, null).size }
                content.bodiesNow(listOf(right.id))
                assertEquals(listOf(0 to 0, 0 to 0), found())
                // The index can't take it: nothing is stored, so it is read again.
                again({ error("the disk is full") }, log = {})
                assertTrue(held().misread())
                again(content::searchedBy)
                assertEquals(listOf("Grüße", "Zoë", "zoë@example.org"), held().let { listOf(it.subject, it.fromName, it.fromEmail) })
                assertEquals(listOf(1 to 1, 1 to 1), found())
                val body = store.bodies(listOf(right.id)).getValue(right.id)
                assertEquals(listOf("Grüße", "Zoë zoë@example.org", "See you"), listOf(body.subject, body.sender, body.text?.trim()))
                // Put right while its body was on its way.
                before()
                store.execForTest("MATCH (b:Body) DETACH DELETE b", emptyMap())
                store.execForTest("MATCH (m:Message) SET m.bodyFetched = null", emptyMap())
                index.removeMessages(listOf(right.id))
                meanwhile = { again(content::searchedBy) }
                content.bodiesNow(listOf(right.id))
                assertEquals(listOf(1 to 1, 1 to 1), found())
                assertEquals(body.copy(fetchedAt = null), store.bodies(listOf(right.id)).getValue(right.id).copy(fetchedAt = null))
                // Read rightly it has neither: it isn't found by what it had.
                store.saveAddresses(acct, mapOf(right.id to mapOf("to" to email)), content::searchedBy)
                assertEquals(listOf(null, null), store.bodies(listOf(right.id)).getValue(right.id).let { listOf(it.subject, it.sender) })
                assertEquals(listOf(0 to 0, 0 to 0), found())
                // Signed out of as it is read: nothing is stored.
                before()
                content.close()
                assertFailsWith<SyncStoppedException> { again(content::searchedBy) }
                assertTrue(held().misread())
                assertEquals(null, store.bodies(listOf(right.id)).getValue(right.id).subject)
            }
        }
    }

    @Test
    fun `names read for the addresses as they were misread aren't stored over those read again meanwhile (#599)`() {
        append("INBOX", MimeMessage(session, "From: tess@example.com\r\nTo: Zoë <zoë@exämple.org>, Ada <$email>\r\nSubject: Hi\r\nMessage-ID: <1@example.com>\r\n\r\nHi\r\n".byteInputStream()), at = System.currentTimeMillis())
        sync()
        fun held() = store.messages(store.held(acct).map { it.id }).single()
        val right = held()
        assertEquals(listOf("Zoë", "Ada"), right.toNames)
        store.execForTest("MATCH (m:Message) SET m.toEmails = \$t, m.toNames = null, m.ccNames = null", mapOf("t" to listOf(String("zoë@exämple.org".toByteArray(), Charsets.ISO_8859_1).lowercase(), email)))
        val names = ImapNames(connection, store, acct)
        val meanwhile = object : org.liberationdata.mail.sync.NamesSource {
            override fun headers(messages: List<org.liberationdata.mail.store.MailStore.Unnamed>) = names.headers(messages).also {
                ImapAddressesAgain(store, acct, names, java.util.concurrent.LinkedBlockingQueue(), log = { error(it) }).run({ false }) {}
            }
        }
        NamesAgain(store, acct, meanwhile, log = { error(it) }).run({ false }) {}
        assertEquals(right, held())
    }

    @Test
    fun `a message being moved as its names are read isn't taken for one that gives none (#376)`() {
        append("INBOX", message("In", to = "Ada at work <$email>"))
        sync()
        store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
        val before = store.unnamed(acct, 10).single()
        // Moved on the server, and not in the store yet: the change holds this lock until it is.
        folder("INBOX").deleteAllMessages()
        connection.changing.lock()
        val names = ImapNames(connection, store, acct)
        var got: Map<String, Map<String, String>>? = null
        val asking = kotlin.concurrent.thread { got = names.headers(listOf(before)) }
        try {
            asking.join(500)
            assertTrue(asking.isAlive, "waits for the change to be stored")
            assertNull(got)
        } finally {
            connection.changing.unlock()
        }
        asking.join(10_000)
        assertEquals(emptyMap(), got)
    }

    @Test
    fun `a message moved to a folder kept open is read there, not taken for one that gives no names (#376)`() {
        append("INBOX", message("In", to = "Ada at work <$email>"))
        append("Archive", message("Old", to = "Ada <$email>"))
        sync()
        store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
        val names = ImapNames(connection, store, acct)
        val (moved, old) = store.unnamed(acct, 10).partition { it.providerId.startsWith("inbox.") }
        assertEquals(1, names.headers(old).size)
        // The Archive stays open from here on, and its server doesn't say what comes to it.
        val uid = append("Archive", message("In", to = "Ada at work <$email>"))
        val there = moved.single().copy(providerId = ImapFolders.providerId(FolderRole.ARCHIVE, folder("Archive").uidValidity, uid))
        assertEquals("Ada at work <$email>", names.headers(listOf(there)).values.singleOrNull()?.get("to"))
    }

    @Test
    fun `names read in other folders don't keep a round waiting while a long file is read in one kept open (#376)`() {
        for (name in listOf("INBOX", "Sent", "Archive")) append(name, message("In $name"))
        sync()
        val reading = java.util.concurrent.CountDownLatch(1)
        val end = java.util.concurrent.CountDownLatch(1)
        val file = kotlin.concurrent.thread { connection.withFolder("INBOX") { reading.countDown(); end.await() } }
        reading.await()
        // Two are kept open: the Inbox makes way.
        val names = kotlin.concurrent.thread { for (name in listOf("Sent", "Archive")) connection.withFolder(name) { it.uidValidity } }
        try {
            names.join(1_000)
            val round = kotlin.concurrent.thread { sync() }
            round.join(5_000)
            assertFalse(round.isAlive, "the round waits for the file")
        } finally {
            end.countDown()
        }
        file.join(10_000)
        names.join(10_000)
        assertFalse(names.isAlive)
        // The same where a folder is opened afresh as it is read in.
        val again = java.util.concurrent.CountDownLatch(1)
        val over = java.util.concurrent.CountDownLatch(1)
        val other = kotlin.concurrent.thread { connection.withFolder("INBOX") { again.countDown(); over.await() } }
        again.await()
        val afresh = kotlin.concurrent.thread { connection.reopen("INBOX") }
        try {
            afresh.join(1_000)
            val round = kotlin.concurrent.thread { sync() }
            round.join(5_000)
            assertFalse(round.isAlive, "the round waits for the file")
        } finally {
            over.countDown()
        }
        other.join(10_000)
        afresh.join(10_000)
        assertFalse(afresh.isAlive)
    }

    @Test
    fun `names wanted from the folder a long file is read in don't keep a round waiting (#376)`() {
        append("INBOX", message("In"))
        sync()
        val reading = java.util.concurrent.CountDownLatch(1)
        val end = java.util.concurrent.CountDownLatch(1)
        val file = kotlin.concurrent.thread { connection.withFolder("INBOX") { reading.countDown(); end.await() } }
        reading.await()
        val names = kotlin.concurrent.thread { connection.withFolder("INBOX") { it.uidValidity } }
        try {
            names.join(500)
            assertTrue(names.isAlive, "one at a time in a folder")
            val round = kotlin.concurrent.thread { sync() }
            round.join(5_000)
            assertFalse(round.isAlive, "the round waits for the file")
        } finally {
            end.countDown()
        }
        file.join(10_000)
        names.join(10_000)
        assertFalse(names.isAlive)
    }

    @Test
    fun `the server drops the account's connections while a long file is read, and the next round doesn't wait for it (#386)`() {
        append("INBOX", message("In"))
        for (bye in listOf(false, true)) ImapProxy(green.imap.port).use { proxy ->
            val c = ImapConnection(settings.copy(imapPort = proxy.port), { password })
            val reading = java.util.concurrent.CountDownLatch(1)
            val end = java.util.concurrent.CountDownLatch(1)
            val file = kotlin.concurrent.thread { runCatching { c.withFolder("INBOX") { reading.countDown(); end.await() } } }
            try {
                assertTrue(reading.await(20, java.util.concurrent.TimeUnit.SECONDS))
                c.folder("INBOX") { it.messageCount }
                c.store()
                proxy.cut(bye)
                val round = kotlin.concurrent.thread { ImapSync(c, store, email, batchSize = 2, log = {}).run() }
                round.join(10_000)
                assertFalse(round.isAlive, "the round waits for the file (bye: $bye)")
                // The folder kept open went too, and is opened again for what is read next.
                end.countDown()
                file.join(10_000)
                assertEquals(1, c.withFolder("INBOX") { it.messageCount })
            } finally {
                end.countDown()
                c.close()
            }
        }
        assertEquals(1, inbox().size)
    }

    @Test
    fun `folders kept open take a connection each, given back as each makes way, is opened afresh, or all are closed (#386)`() {
        for (name in listOf("INBOX", "Sent", "Archive", "Trash")) append(name, message("In $name"))
        ImapProxy(green.imap.port).use { proxy ->
            val c = ImapConnection(settings.copy(imapPort = proxy.port), { password })
            fun live(n: Int) {
                val until = System.nanoTime() + 10_000_000_000
                while (proxy.live != n && System.nanoTime() < until) Thread.sleep(10)
                assertEquals(n, proxy.live)
            }
            for (name in listOf("INBOX", "Sent", "Archive", "Trash", "INBOX")) c.withFolder(name) { assertEquals(1, it.messageCount) }
            live(2)
            c.reopen("INBOX")
            live(1)
            // One that isn't there leaves nothing open.
            assertTrue(runCatching { c.withFolder("Nowhere") { it.messageCount } }.isFailure)
            live(1)
            c.upload("Sent") { live(2) }
            live(1)
            // Nor does an upload that fails.
            assertTrue(runCatching { c.upload("Nowhere") { } }.isFailure)
            assertTrue(runCatching { c.upload("Sent") { error("cut off") } }.isFailure)
            live(1)
            c.close()
            live(0)
        }
    }

    @Test
    fun `a password turned down for a folder kept open isn't tried again at once, but is later, the account's own connection still working (#386)`() {
        append("INBOX", message("In"))
        fun read(c: ImapConnection) = c.withFolder("INBOX") { it.messageCount }
        for (later in listOf(false, true)) (if (later) ImapConnection(settings, { password }, refusedMillis = 0) else ImapConnection(settings, { password })).use { c ->
            c.store()
            user.password = "another"
            assertTrue(assertFailsWith<ImapSignInException> { read(c) }.refused)
            user.password = password
            if (later) assertEquals(1, read(c)) else assertTrue(assertFailsWith<ImapSignInException> { read(c) }.refused)
            assertFalse(c.refused)
            c.store()
        }
    }

    @Test
    fun `a password the account's own connection was turned down with isn't tried for a folder or an upload (#386)`() {
        ImapProxy(green.imap.port).use { proxy ->
            ImapConnection(settings.copy(imapPort = proxy.port), { "wrong" }, refusedMillis = 0).use { c ->
                assertTrue(assertFailsWith<ImapSignInException> { c.store() }.refused)
                assertTrue(assertFailsWith<ImapSignInException> { c.withFolder("INBOX") { } }.refused)
                assertTrue(assertFailsWith<ImapSignInException> { c.upload("INBOX") { } }.refused)
                assertEquals(1, proxy.accepted.get())
            }
        }
    }

    @Test
    fun `mail is still opened once the keyring is locked again, while the account's own connection is held (#386)`() {
        append("INBOX", message("In"))
        var locked = false
        ImapConnection(settings, { if (locked) throw KeyringNotOpenException(KeyringState.LOCKED) else password }).use { c ->
            c.store()
            locked = true
            assertEquals(1, c.withFolder("INBOX") { it.messageCount })
            // Held no longer than the connection.
            c.close()
            assertFailsWith<KeyringNotOpenException> { c.withFolder("INBOX") { it.messageCount } }
        }
    }

    @Test
    fun `an account signed out of while a file is read makes no connection after (#386)`() {
        append("INBOX", message("In"))
        ImapProxy(green.imap.port).use { proxy ->
            val c = ImapConnection(settings.copy(imapPort = proxy.port), { password })
            c.store()
            val reading = java.util.concurrent.CountDownLatch(1)
            val end = java.util.concurrent.CountDownLatch(1)
            val file = kotlin.concurrent.thread { runCatching { c.withFolder("INBOX") { reading.countDown(); end.await() } } }
            assertTrue(reading.await(20, java.util.concurrent.TimeUnit.SECONDS))
            var next: Result<Int>? = null
            val waiting = kotlin.concurrent.thread { next = runCatching { c.withFolder("INBOX") { it.messageCount } } }
            val ending = kotlin.concurrent.thread { c.end() }
            try {
                val until = System.nanoTime() + 10_000_000_000
                while (!c.ended && System.nanoTime() < until) Thread.sleep(5)
                assertTrue(c.ended)
                for (use in listOf<() -> Unit>({ c.store() }, { c.withFolder("Sent") { } }, { c.upload("Sent") { } })) assertFalse(assertFailsWith<ImapSignInException> { use() }.refused)
            } finally {
                end.countDown()
            }
            for (t in listOf(file, waiting, ending)) t.join(10_000)
            assertFalse(ending.isAlive)
            // It had its turn before the folder closed, or was told it is signed out of: it never connects again.
            next!!.onFailure { assertTrue(it is ImapSignInException, "$it") }
            assertEquals(2, proxy.accepted.get())
            val until = System.nanoTime() + 10_000_000_000
            while (proxy.live != 0 && System.nanoTime() < until) Thread.sleep(10)
            assertEquals(0, proxy.live)
        }
    }

    /** [block]'s answer, within 10 s: far sooner than a dead connection is given up on. */
    private fun <T> soon(block: () -> T): T = java.util.concurrent.CompletableFuture.supplyAsync(block).get(10, java.util.concurrent.TimeUnit.SECONDS)

    /** How many messages [f] has, the server asked: the count alone may be answered from memory. */
    private fun asked(f: IMAPFolder): Int {
        f.doCommand { it.noop() }
        return f.messageCount
    }

    @Test
    fun `once the computer has slept, the connections from before aren't asked or waited for (#399)`() {
        append("INBOX", message("In"))
        append("Sent", message("Out"))
        var slept = 0L
        val end = java.util.concurrent.CountDownLatch(1)
        ImapProxy(green.imap.port).use { proxy ->
            val c = ImapConnection(settings.copy(imapPort = proxy.port), { password }, slept = { slept })
            try {
                c.store()
                assertEquals(1, c.withFolder("INBOX") { asked(it) })
                assertEquals(1, c.withFolder("Sent") { asked(it) })
                // One is being read in as it sleeps.
                val reading = java.util.concurrent.CountDownLatch(1)
                val file = kotlin.concurrent.thread { runCatching { c.withFolder("Sent") { reading.countDown(); end.await() } } }
                assertTrue(reading.await(10, java.util.concurrent.TimeUnit.SECONDS))
                proxy.freezeThese()
                slept += 60 * 60_000
                assertEquals(1, soon { c.withFolder("INBOX") { asked(it) } })
                assertEquals(1, soon { c.withFolder("Sent") { asked(it) } })
                assertEquals(1, soon { c.folder("INBOX") { asked(it) } })
                end.countDown()
                file.join(10_000)
                // A nap: the same connections.
                val made = proxy.accepted.get()
                slept += 5_000
                c.store()
                c.withFolder("INBOX") { asked(it) }
                assertEquals(made, proxy.accepted.get())
            } finally {
                end.countDown()
                c.close()
            }
        }
    }

    /** Waits for what [ImapConnection] closes on threads of its own. */
    private fun closed() = Thread.getAllStackTraces().keys.filter { it.name == "imap close" }.forEach { it.join(10_000) }

    @Test
    fun `once the computer has slept, a folder opened in the place of one from before doesn't wait for it, and both from before go (#399)`() {
        for (name in listOf("INBOX", "Sent", "Archive")) append(name, message("In $name"))
        var slept = 0L
        ImapProxy(green.imap.port).use { proxy ->
            ImapConnection(settings.copy(imapPort = proxy.port), { password }, slept = { slept }).use { c ->
                for (name in listOf("INBOX", "Sent")) c.withFolder(name) { asked(it) }
                proxy.freezeThese()
                slept += 60 * 60_000
                assertEquals(1, soon { c.withFolder("Archive") { asked(it) } })
                closed()
                val until = System.nanoTime() + 10_000_000_000
                while (proxy.live != 1 && System.nanoTime() < until) Thread.sleep(10)
                assertEquals(1, proxy.live)
            }
        }
    }

    @Test
    fun `a change under way as a sleep is noticed isn't cut off, its connection closed after it, or as the account ends (#399)`() {
        append("INBOX", message("In"))
        for (ends in listOf(false, true)) {
            var slept = 0L
            ImapProxy(green.imap.port).use { proxy ->
                val c = ImapConnection(settings.copy(imapPort = proxy.port), { password }, slept = { slept })
                try {
                    c.writable("INBOX") { f ->
                        slept += 60 * 60_000
                        // Asked by another, as a message opened meanwhile would.
                        val other = soon { c.store() }
                        closed()
                        assertNotSame(f.store, other)
                        assertTrue(f.isOpen, "cut off")
                        // Another folder on the new one, done first, takes nothing from it.
                        c.folder("INBOX") { asked(it) }
                        closed()
                        assertTrue(f.isOpen, "cut off")
                        if (ends) {
                            soon { c.end() }
                            assertFalse(f.isOpen)
                        }
                    }
                    closed()
                    val left = if (ends) 0 else 1
                    val until = System.nanoTime() + 10_000_000_000
                    while (proxy.live != left && System.nanoTime() < until) Thread.sleep(10)
                    assertEquals(left, proxy.live)
                } finally {
                    c.close()
                }
            }
        }
    }

    @Test
    fun `the keyring locked as the computer slept, mail still comes in and is opened, also when the network is back late (#399)`() {
        append("INBOX", message("In"))
        var slept = 0L
        var locked = false
        var kept = password
        ImapProxy(green.imap.port).use { proxy ->
            ImapConnection(settings.copy(imapPort = proxy.port), { if (locked) throw KeyringNotOpenException(KeyringState.LOCKED) else kept }, slept = { slept }).use { c ->
                c.store()
                locked = true
                slept += 60 * 60_000
                proxy.refuse = true
                assertFalse(assertFailsWith<ImapSignInException> { c.store() }.refused)
                proxy.refuse = false
                assertEquals(1, c.withFolder("INBOX") { asked(it) })
                assertEquals(1, c.folder("INBOX") { asked(it) })
                // Turned down, it is held no longer: the keyring's is asked for.
                user.password = "another"
                slept += 60 * 60_000
                assertTrue(assertFailsWith<ImapSignInException> { c.store() }.refused)
                locked = false
                kept = "another"
                assertEquals(1, c.folder("INBOX") { asked(it) })
            }
        }
    }

    @Test
    fun `the account's own connection found dropped, a folder kept open that died without a word isn't waited for (#399)`() {
        append("INBOX", message("In"))
        ImapProxy(green.imap.port).use { proxy ->
            val c = ImapConnection(settings.copy(imapPort = proxy.port), { password })
            try {
                c.withFolder("INBOX") { asked(it) }
                proxy.freezeThese()
                c.store()
                // The account's own is the one still answering.
                proxy.cutLast()
                assertEquals(1, soon { c.folder("INBOX") { asked(it) } })
                assertEquals(1, soon { c.withFolder("INBOX") { asked(it) } })
            } finally {
                c.close()
            }
        }
    }

    @Test
    fun `a folder closed by another before what it was opened for is read in it is opened again (#376)`() {
        for (name in listOf("INBOX", "Sent", "Archive")) append(name, message("In $name"))
        val reading = java.util.concurrent.CountDownLatch(1)
        val end = java.util.concurrent.CountDownLatch(1)
        val file = kotlin.concurrent.thread { connection.withFolder("INBOX") { reading.countDown(); end.await() } }
        reading.await()
        connection.withFolder("Sent") { it.uidValidity }
        // The Archive takes the Inbox's place, and is open while its reader waits for the file in the Inbox.
        var got: Result<Int>? = null
        val names = kotlin.concurrent.thread { got = runCatching { connection.withFolder("Archive") { it.messages.size } } }
        try {
            names.join(500)
            assertTrue(names.isAlive)
            connection.reopen("Archive")
        } finally {
            end.countDown()
        }
        file.join(10_000)
        names.join(10_000)
        assertEquals(1, got?.getOrThrow())
    }

    @Test
    fun `a folder kept open for names is opened afresh after as many messages as for bodies, as it holds each one read in it (#376)`() {
        for (i in 1..25) append("INBOX", message("In $i", to = "Ada at work <$email>"))
        sync()
        store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
        val names = ImapNames(connection, store, acct)
        val some = store.unnamed(acct, 25)
        val before = connection.withFolder("INBOX") { it }
        repeat(ImapConnection.REOPEN_AFTER / some.size) { assertEquals(25, names.headers(some).size) }
        assertNotSame(before, connection.withFolder("INBOX") { it })
    }

    @Test
    fun `a large file fetched ahead gives way between its parts to a read someone waits for in the same folder, and comes whole (#672)`() {
        val pdf = ByteArray(400_000) { (it * 31 % 251).toByte() }
        append("INBOX", MimeMessage(session).apply {
            setFrom(InternetAddress("Tess <tess@example.com>"))
            setRecipients(Message.RecipientType.TO, email)
            subject = "Plans"
            sentDate = Date(1_700_000_000_000)
            setContent(MimeMultipart("mixed").apply {
                addBodyPart(MimeBodyPart().apply { setText("The plans.", "UTF-8") })
                addBodyPart(MimeBodyPart().apply {
                    dataHandler = DataHandler(ByteArrayDataSource(pdf, "application/pdf"))
                    fileName = "Plans.pdf"
                    disposition = "attachment"
                })
            })
            saveChanges()
        })
        sync()
        ContentFetcher(ImapContent(connection, store, acct), store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {}).use { it.runOnce(acct) }
        val message = store.messages(store.held(acct).map { it.id }).single()
        val file = store.attachmentsOf(listOf(message.id)).values.single().single { it.name == "Plans.pdf" }

        // The fetch ahead is asked whether it has come to be wanted as it waits and between its parts: at the third,
        // a read someone waits for comes to the same folder.
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val askedThen = java.util.concurrent.atomic.AtomicInteger(-1)
        var urgent: Thread? = null
        val bytes = ImapContent(connection, store, acct).download(message, file) {
            if (asked.incrementAndGet() == 3) {
                urgent = kotlin.concurrent.thread { connection.withFolder("INBOX", what = "body", role = FolderRole.INBOX, urgent = { true }) { askedThen.set(asked.get()) } }
                val end = System.nanoTime() + 10_000_000_000
                while (urgent!!.state != Thread.State.TIMED_WAITING) {
                    check(System.nanoTime() < end) { "the urgent read never waited" }
                    Thread.sleep(2)
                }
            }
            false
        }
        urgent!!.join(10_000)
        assertTrue(pdf.contentEquals(bytes), "the file comes whole")
        // It went at once, not once the file was read: the fetch ahead, having given way, is asked again as it waits its turn back.
        assertTrue(askedThen.get() in 3..10, "went at ask ${askedThen.get()}")
        assertTrue(asked.get() - askedThen.get() > 10, "most of the file read after it: asked ${asked.get()} times")
    }

    @Test
    fun `a folder reopened for a read someone waits for closes between a fetch ahead's parts, and that file is read again whole in the folder opened afresh (#672)`() {
        val pdf = ByteArray(400_000) { (it * 31 % 251).toByte() }
        append("INBOX", MimeMessage(session).apply {
            setFrom(InternetAddress("Tess <tess@example.com>"))
            setRecipients(Message.RecipientType.TO, email)
            subject = "Plans"
            sentDate = Date(1_700_000_000_000)
            setContent(MimeMultipart("mixed").apply {
                addBodyPart(MimeBodyPart().apply { setText("The plans.", "UTF-8") })
                addBodyPart(MimeBodyPart().apply {
                    dataHandler = DataHandler(ByteArrayDataSource(pdf, "application/pdf"))
                    fileName = "Plans.pdf"
                    disposition = "attachment"
                })
            })
            saveChanges()
        })
        sync()
        ContentFetcher(ImapContent(connection, store, acct), store, ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {}).use { it.runOnce(acct) }
        val message = store.messages(store.held(acct).map { it.id }).single()
        val file = store.attachmentsOf(listOf(message.id)).values.single().single { it.name == "Plans.pdf" }
        val before = connection.withFolder("INBOX") { it }

        // At the fetch ahead's third ask, between its parts, a read someone waits for has the folder opened afresh
        // (as ImapContent does for a message the folder kept open doesn't know yet).
        val asked = java.util.concurrent.atomic.AtomicInteger()
        // The first ask to find the old folder closed: seen on the fetch's own thread, so however late the urgent one runs on.
        val closedAt = java.util.concurrent.atomic.AtomicInteger(-1)
        var urgent: Thread? = null
        val bytes = ImapContent(connection, store, acct).download(message, file) {
            val n = asked.incrementAndGet()
            if (n == 3) {
                urgent = kotlin.concurrent.thread { connection.reopen("INBOX") { true } }
                val end = System.nanoTime() + 10_000_000_000
                while (urgent!!.state != Thread.State.TIMED_WAITING) {
                    check(System.nanoTime() < end) { "the urgent close never waited" }
                    Thread.sleep(2)
                }
            } else if (n > 3 && closedAt.get() < 0 && !before.isOpen) closedAt.set(n)
            false
        }
        urgent!!.join(10_000)
        assertTrue(pdf.contentEquals(bytes), "the file comes whole")
        // Closed while the file was read, not once it was; the file then read again from its start (an ask between each part).
        assertTrue(closedAt.get() > 3, "closed at ask ${closedAt.get()}")
        assertTrue(asked.get() - closedAt.get() >= pdf.size / org.liberationdata.mail.gmail.MimeParts.PIECE, "read again whole: asked ${asked.get()} times")
        assertTrue(!before.isOpen)
        assertNotSame(before, connection.withFolder("INBOX") { it })
    }

    @Test
    fun `a read someone waits for that closes the folder after its last read there doesn't wait for a fetch ahead to end (#672)`() {
        append("INBOX", message("Hello"))
        connection.withFolder("INBOX", messages = ImapConnection.REOPEN_AFTER - 1) { }
        val reading = java.util.concurrent.CountDownLatch(1)
        val let = java.util.concurrent.CountDownLatch(1)
        // A fetch ahead that gives way between its parts until let go (read again in the folder opened afresh).
        val ahead = kotlin.concurrent.thread {
            connection.withFolder("INBOX") { f ->
                reading.countDown()
                while (let.count > 0) {
                    connection.giveWay(f)
                    Thread.sleep(5)
                }
            }
        }
        reading.await()
        val urgent = kotlin.concurrent.thread { connection.withFolder("INBOX", urgent = { true }) { } }
        urgent.join(10_000)
        val wentFirst = !urgent.isAlive
        let.countDown()
        listOf(ahead, urgent).forEach { it.join(10_000) }
        assertTrue(wentFirst, "the urgent read waited for the fetch ahead to end before its folder was closed")
    }

    @Test
    fun `a folder's close interrupted as it waits its turn leaves its thread interrupted, so a stopped fetch stops (#672)`() {
        append("INBOX", message("Hello"))
        val reading = java.util.concurrent.CountDownLatch(1)
        val let = java.util.concurrent.CountDownLatch(1)
        val holder = kotlin.concurrent.thread { connection.withFolder("INBOX") { reading.countDown(); let.await() } }
        reading.await()
        var stillTold: Boolean? = null
        val closer = kotlin.concurrent.thread {
            connection.reopen("INBOX")
            stillTold = Thread.currentThread().isInterrupted
        }
        val end = System.nanoTime() + 10_000_000_000
        while (closer.state != Thread.State.TIMED_WAITING) {
            check(System.nanoTime() < end) { "the close never waited" }
            Thread.sleep(2)
        }
        closer.interrupt()
        closer.join(10_000)
        let.countDown()
        holder.join(10_000)
        assertEquals(true, stillTold)
    }

    @Test
    fun `a read someone waits for that waited long for its folder is logged by kind and role, never by name (#672)`() {
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        append("INBOX", message("Hello"))
        ImapConnection(settings, { password }, log = { said += it }).use { c ->
            // Each holds the folder until the urgent read waits, then over a second more, however slow the machine.
            val urgent = Thread.currentThread()
            fun holdLong() {
                val end = System.nanoTime() + 10_000_000_000
                while (urgent.state != Thread.State.TIMED_WAITING) {
                    check(System.nanoTime() < end) { "the urgent read never waited" }
                    Thread.sleep(2)
                }
                Thread.sleep(1_100)
            }
            val reading = java.util.concurrent.CountDownLatch(1)
            val file = kotlin.concurrent.thread { c.withFolder("INBOX", what = "file", role = FolderRole.INBOX) { reading.countDown(); holdLong() } }
            reading.await()
            c.withFolder("INBOX", what = "file", role = FolderRole.INBOX, urgent = { true }) { }
            file.join(10_000)
            // One that went at once, and one in a folder of no known role: as nothing, and as "a folder".
            c.withFolder("INBOX", what = "body", role = FolderRole.INBOX, urgent = { true }) { }
            val again = java.util.concurrent.CountDownLatch(1)
            val other = kotlin.concurrent.thread { c.withFolder("INBOX", what = "names") { again.countDown(); holdLong() } }
            again.await()
            c.withFolder("INBOX", urgent = { true }) { }
            other.join(10_000)
        }
        assertEquals(2, said.size, "$said")
        assertTrue(Regex("""IMAP: an urgent file waited \d+ ms for its turn in Inbox, behind background file ×1""").matches(said[0]), said[0])
        assertTrue(Regex("""IMAP: an urgent read waited \d+ ms for its turn in a folder, behind background names ×1""").matches(said[1]), said[1])
        assertTrue(said.none { "INBOX" in it || email in it })
    }

    @Test
    fun `signing out that stopped partway, wherever, and signed in to again, ends with exactly the server's mail (#678)`() {
        val uids = (1..6).map { append("INBOX", message("In $it", id = "in$it@example.com"), at = 1_700_000_000_000 + it * 100_000) }
        append("Sent", message("Re: In 1", from = email, to = "tess@example.com", id = "re1@example.org", inReplyTo = "in1@example.com"), Flags.Flag.SEEN, at = 1_700_000_900_000)
        for ((round, parts) in listOf(0, 1, 3).withIndex()) {
            sync()
            var n = 0
            assertFailsWith<IllegalStateException> {
                store.removeMessages(acct, batch = 2, named = { if (parts == 0) error("stopped") }) { _, _ -> if (++n == parts) error("stopped") }
            }
            // Meanwhile one is read, one deleted, one come.
            folder("INBOX").setFlags(Flags(Flags.Flag.SEEN), true, uids[round], null, false)
            folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, uids[5 - round], null, false)
            append("INBOX", message("New $round", id = "new$round@example.com"), at = 1_700_001_000_000 + round)
            sync()
            assertEquals(((1..5 - round).map { "In $it" } + (0..round).map { "New $it" }).sorted(), inbox().map { it.subject!! }.sorted(), "$parts")
            assertEquals((0..round).map { "In ${it + 1}" }, inbox().filter { !it.unread!! }.map { it.subject!! }.sorted(), "$parts")
            assertEquals(1, inbox(Place.SENT).size)
            assertEquals(inbox().first { it.subject == "In 1" }.conversationOf, inbox(Place.SENT).single().conversationOf)
            store.keepListings()
            assertEquals(inbox().size.toLong(), store.placeCount(acct, Place.INBOX))
        }
    }
}
