package org.liberationdata.mail.imap

import org.liberationdata.mail.store.FolderRole
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.icegreen.greenmail.user.GreenMailUser
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Did
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.ThreadNode
import org.liberationdata.mail.sync.ContentFetcher
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.Date
import java.util.Properties
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Read, flag, Archive, Trash and Undo made on GreenMail, an IMAP server inside the test: never a real mailbox. */
class ImapChangesTest {
    private val green = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort()).apply { start() }
    private val email = "ada@example.org"
    private val password = "made-up-app-password"
    private val user: GreenMailUser = green.setUser(email, email, password)
    private val dir = Files.createTempDirectory("imap-changes-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account(email, "imap")
    private val settings = ImapSettings(Presets.ZOHO, "com", "127.0.0.1", green.imap.port, Security.NONE, username = email)
    private val connection = ImapConnection(settings, { password })
    private val session = Session.getInstance(Properties())
    private val hosts get() = green.managers.imapHostManager
    private var syncAsked = 0
    private val logged = mutableListOf<String>()

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        connection.close()
        green.stop()
        store.close()
        dir.deleteRecursively()
    }

    private fun sync() = ImapSync(connection, store, email, log = {}, forget = org.liberationdata.mail.sync.ForgetsBeside(store)).run()

    private fun changes(lacking: Set<String> = emptySet()) =
        ImapChanges(connection, store, acct, log = { logged += it }, syncSoon = { syncAsked++ }, lacking = lacking)

    private fun message(subject: String, from: String = "Tess <tess@example.com>", to: String = email, id: String? = "$subject@example.com".replace(' ', '-')): MimeMessage =
        MimeMessage(session).apply {
            setFrom(InternetAddress(from))
            setRecipients(Message.RecipientType.TO, to)
            setSubject(subject)
            sentDate = Date(1_700_000_000_000)
            setText("The words of $subject.")
            saveChanges()
            if (id != null) setHeader("Message-ID", "<$id>") else removeHeader("Message-ID")
        }

    private fun folder(name: String) = if (name == "INBOX") hosts.getInbox(user) else (hosts.getFolder(user, name) ?: hosts.createMailbox(user, name))

    private fun append(name: String, m: MimeMessage, vararg flags: Flags.Flag, at: Long = 1_700_000_000_000): Long =
        folder(name).appendMessage(m, Flags().apply { flags.forEach(::add) }, Date(at))

    /** On the server: the subjects in [name], not marked \Deleted. */
    private fun subjects(name: String) = folder(name).messages.filter { !it.isSet(Flags.Flag.DELETED) }.map { it.mimeMessage.subject }.toSet()

    private fun byUid(name: String, uid: Long) = folder(name).messages.single { it.uid == uid }

    private fun thread(subject: String): ThreadNode =
        Place.entries.flatMap { store.threads(acct, it, 100, null) }.first { it.subject == subject }

    private fun only(): ThreadNode = Place.entries.flatMap { store.threads(acct, it, 100, null) }.distinctBy { it.id }.single()

    private fun providerIdOf(t: ThreadNode) = store.messagesOf(listOf(t.id)).single().providerId

    @Test
    fun `read and unread, flag and unflag are STOREd on the server and in the store`() {
        val uid = append("INBOX", message("Lunch"))
        sync()
        val t = thread("Lunch")
        assertTrue(t.unread!!)

        changes().apply(t.id, ThreadChange(unread = false))
        assertTrue(byUid("INBOX", uid).isSet(Flags.Flag.SEEN))
        assertFalse(store.thread(t.id)!!.unread!!)

        changes().apply(t.id, ThreadChange(unread = true, flagged = true))
        val m = byUid("INBOX", uid)
        assertFalse(m.isSet(Flags.Flag.SEEN))
        assertTrue(m.isSet(Flags.Flag.FLAGGED))
        assertTrue(store.thread(t.id)!!.unread!!)
        assertTrue(store.thread(t.id)!!.flagged!!)

        changes().apply(t.id, ThreadChange(flagged = false))
        assertFalse(byUid("INBOX", uid).isSet(Flags.Flag.FLAGGED))
        assertFalse(store.thread(t.id)!!.flagged!!)
        // The next sync agrees: nothing to relabel, nothing dropped.
        sync()
        assertEquals(t.id, only().id)
        assertEquals(0, syncAsked)
    }

    @Test
    fun `a flag another app set since the last sync is kept when Mail marks the message read, and when it archives it (#300)`() {
        folder("Archive")
        val uid = append("INBOX", message("Picnic"))
        sync()
        val t = thread("Picnic")
        // Flagged in another app; Mail hasn't synced since. The change reads the message's flags again as it makes it.
        folder("INBOX").setFlags(Flags(Flags.Flag.FLAGGED), true, uid, null, false)
        changes().apply(t.id, ThreadChange(unread = false))
        assertEquals(setOf(Gmail.INBOX, Gmail.STARRED), store.messagesOf(listOf(t.id)).single().labelIds.orEmpty().toSet())
        folder("INBOX").setFlags(Flags(Flags.Flag.SEEN), false, uid, null, false)
        changes().apply(t.id, ThreadChange(mailbox = "archive"))
        assertEquals(setOf(Gmail.UNREAD, Gmail.STARRED), store.messagesOf(listOf(t.id)).single().labelIds.orEmpty().toSet())
    }

    @Test
    fun `what another app did to a message since the last sync doesn't keep Mail from changing it (#324)`() {
        val uid = append("INBOX", message("Picnic"))
        sync()
        val t = thread("Picnic")
        fun elsewhere(flag: Flags.Flag, set: Boolean) = folder("INBOX").setFlags(Flags(flag), set, uid, null, false)
        fun onServer(flag: Flags.Flag) = byUid("INBOX", uid).isSet(flag)
        fun labels() = store.messagesOf(listOf(t.id)).single().labelIds.orEmpty().toSet()

        // The store has it unread and not flagged; the other app has read it.
        elsewhere(Flags.Flag.SEEN, true)
        changes().apply(t.id, ThreadChange(unread = true))
        assertFalse(onServer(Flags.Flag.SEEN))
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels())
        elsewhere(Flags.Flag.FLAGGED, true)
        changes().apply(t.id, ThreadChange(flagged = false))
        assertFalse(onServer(Flags.Flag.FLAGGED))

        // And the other way about: read and flagged by Mail, then neither by the other app.
        changes().apply(t.id, ThreadChange(unread = false, flagged = true))
        elsewhere(Flags.Flag.SEEN, false)
        changes().apply(t.id, ThreadChange(unread = false))
        assertTrue(onServer(Flags.Flag.SEEN))
        assertEquals(setOf(Gmail.INBOX, Gmail.STARRED), labels())
        // Only now: the change above would have told the store.
        elsewhere(Flags.Flag.FLAGGED, false)
        changes().apply(t.id, ThreadChange(flagged = true))
        assertTrue(onServer(Flags.Flag.FLAGGED))
        assertEquals(setOf(Gmail.INBOX, Gmail.STARRED), labels())
        assertEquals(0, syncAsked)
    }

    @Test
    fun `what another app did already is stored when Mail is asked for the same (#324)`() {
        val uid = append("INBOX", message("Picnic"))
        sync()
        val t = thread("Picnic")
        folder("INBOX").setFlags(Flags(Flags.Flag.SEEN), true, uid, null, false)
        changes().apply(t.id, ThreadChange(unread = false))
        assertTrue(byUid("INBOX", uid).isSet(Flags.Flag.SEEN))
        assertEquals(setOf(Gmail.INBOX), store.messagesOf(listOf(t.id)).single().labelIds.orEmpty().toSet())
        assertEquals(0, syncAsked)
    }

    @Test
    fun `a sent message marked unread is marked read again on the server, though the store never has it unread (#324)`() {
        val uid = append("Sent", message("Reply", from = email, to = "tess@example.com"), Flags.Flag.SEEN)
        sync()
        val t = thread("Reply")
        changes().apply(t.id, ThreadChange(unread = true))
        assertFalse(byUid("Sent", uid).isSet(Flags.Flag.SEEN))
        assertEquals(setOf(Gmail.SENT), store.messagesOf(listOf(t.id)).single().labelIds.orEmpty().toSet())
        // Undo, pressed while the change was being made.
        changes().apply(t.id, ThreadChange(unread = false))
        assertTrue(byUid("Sent", uid).isSet(Flags.Flag.SEEN))
    }

    @Test
    fun `a message gone from the server that needed no change isn't said to be missing (#324)`() {
        val uid = append("INBOX", message("Picnic"), Flags.Flag.SEEN)
        sync()
        val t = thread("Picnic")
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false)
        changes().apply(t.id, ThreadChange(unread = false))
        assertFailsWith<ChangeFailedException> { changes().apply(t.id, ThreadChange(unread = true)) }
    }

    @Test
    fun `Archive moves the message to the Archive folder, and the thread keeps its id through the next sync`() {
        folder("Archive")
        append("INBOX", message("Receipt"))
        sync()
        val t = thread("Receipt")
        val before = store.messagesOf(listOf(t.id)).single()

        changes().apply(t.id, ThreadChange(mailbox = "archive", unread = false))
        assertEquals(emptySet(), subjects("INBOX"))
        assertEquals(setOf("Receipt"), subjects("Archive"))
        assertTrue(folder("Archive").messages.single().isSet(Flags.Flag.SEEN), "flags are set before the move, and go with it")
        // In place: the same message and thread, its provider id the Archive folder's UID (from MOVEUID or Message-ID).
        val after = store.messagesOf(listOf(t.id)).single()
        assertEquals(before.id, after.id)
        val (role, validity, uid) = ImapFolders.parse(after.providerId)!!
        assertEquals(FolderRole.ARCHIVE, role)
        assertEquals(folder("Archive").uidValidity, validity)
        assertEquals(folder("Archive").messageUids.single(), uid)
        assertEquals("archive", store.thread(t.id)!!.mailbox)
        assertEquals(0, syncAsked, "the new UID was known: no sync needed")

        sync()
        assertEquals(t.id, only().id)
        assertEquals("archive", only().mailbox)
        assertEquals(1, store.held(acct).size)

        // Its body still comes, from its new folder.
        ContentFiles(dir).let { files ->
            ContentFetcher(ImapContent(connection, store, acct), store, files, null, concurrency = 1, log = {}).use { it.runOnce(acct) }
        }
        assertContains(store.bodies(listOf(after.id)).values.single().text.orEmpty(), "The words of Receipt.")
    }

    @Test
    fun `Trash, then Undo back to the Inbox, keeps one thread under one id`() {
        folder("Trash")
        append("INBOX", message("Party"))
        sync()
        val t = thread("Party")

        changes().apply(t.id, ThreadChange(mailbox = "trash"))
        assertEquals(setOf("Party"), subjects("Trash"))
        assertEquals(emptySet(), subjects("INBOX"))
        assertEquals("trash", store.thread(t.id)!!.mailbox)
        sync()
        assertEquals(t.id, only().id)

        changes().apply(t.id, ThreadChange(mailbox = "inbox"))
        assertEquals(setOf("Party"), subjects("INBOX"))
        assertEquals(emptySet(), subjects("Trash"))
        assertEquals("inbox", store.thread(t.id)!!.mailbox)
        assertEquals(FolderRole.INBOX, ImapFolders.parse(providerIdOf(t))!!.first)
        sync()
        assertEquals(t.id, only().id)
        assertEquals("inbox", only().mailbox)
    }

    @Test
    fun `junk moves to the Junk folder, and not junk (its Undo) back to the Inbox`() {
        folder("Junk")
        append("INBOX", message("Offer"))
        sync()
        val t = thread("Offer")
        changes().apply(t.id, ThreadChange(mailbox = "spam"))
        assertEquals(setOf("Offer"), subjects("Junk"))
        assertEquals("spam", store.thread(t.id)!!.mailbox)
        changes().apply(t.id, ThreadChange(mailbox = "inbox"))
        assertEquals(setOf("Offer"), subjects("INBOX"))
        assertEquals("inbox", store.thread(t.id)!!.mailbox)
        sync()
        assertEquals(t.id, only().id)
    }

    @Test
    fun `a sent message out of the Trash (Undo asks for archive) goes back to Sent`() {
        folder("Trash")
        folder("Archive")
        append("Sent", message("Re: Lunch", from = email, to = "tess@example.com"), Flags.Flag.SEEN)
        sync()
        val t = thread("Re: Lunch")
        changes().apply(t.id, ThreadChange(mailbox = "trash"))
        assertEquals(setOf("Re: Lunch"), subjects("Trash"))
        changes().apply(t.id, ThreadChange(mailbox = "archive"))
        assertEquals(setOf("Re: Lunch"), subjects("Sent"))
        assertEquals(emptySet(), subjects("Archive"))
        assertEquals("sent", store.thread(t.id)!!.mailbox)
    }

    @Test
    fun `a draft out of the Trash (Undo asks for archive) goes back to Drafts, not Sent`() {
        folder("Trash")
        folder("Sent")
        folder("Archive")
        append("Drafts", message("Half written", from = email, to = "tess@example.com"), Flags.Flag.SEEN, Flags.Flag.DRAFT)
        sync()
        val t = thread("Half written")
        changes().apply(t.id, ThreadChange(mailbox = "trash"))
        assertEquals(setOf("Half written"), subjects("Trash"))
        changes().apply(t.id, ThreadChange(mailbox = "archive"))
        assertEquals(setOf("Half written"), subjects("Drafts"))
        assertEquals(emptySet(), subjects("Sent"))
        assertEquals(emptySet(), subjects("Archive"))
        assertEquals(FolderRole.DRAFTS, ImapFolders.parse(providerIdOf(t))!!.first)
        assertContains(store.messagesOf(listOf(t.id)).single().labelIds.orEmpty(), Gmail.DRAFT)
        sync()
        assertEquals(t.id, only().id)
    }

    @Test
    fun `a body asked for under the provider id from before a move still comes, from the new folder`() {
        folder("Archive")
        append("INBOX", message("Fresh"))
        sync()
        val t = thread("Fresh")
        // The content fetcher read the message (its Inbox UID) from the store just before the change moved it.
        val before = store.messagesOf(listOf(t.id)).single()
        changes().apply(t.id, ThreadChange(mailbox = "archive"))
        val content = ImapContent(connection, store, acct).fetch(before) { false }
        assertContains(assertNotNull(content, "not marked bodyless for good").text.orEmpty(), "The words of Fresh.")
    }

    @Test
    fun `without MOVE, a move is COPY, delete and UID EXPUNGE of just that message`() {
        folder("Archive")
        append("INBOX", message("Bill"))
        append("INBOX", message("Other"), Flags.Flag.DELETED)
        sync()
        val t = thread("Bill")
        changes(lacking = setOf("MOVE")).apply(t.id, ThreadChange(mailbox = "archive"))
        assertEquals(setOf("Bill"), subjects("Archive"))
        // Only Bill was expunged: the other message marked \Deleted (another app's) is still there, still marked.
        assertEquals(listOf("Other"), folder("INBOX").messages.map { it.mimeMessage.subject })
        assertEquals(FolderRole.ARCHIVE, ImapFolders.parse(providerIdOf(t))!!.first)
        sync()
        assertEquals(t.id, only().id)
    }

    @Test
    fun `without MOVE or UIDPLUS, EXPUNGE is sent only when nothing else is marked deleted`() {
        folder("Archive")
        append("INBOX", message("Bill"))
        append("INBOX", message("Note"))
        sync()
        changes(lacking = setOf("MOVE", "UIDPLUS")).apply(thread("Bill").id, ThreadChange(mailbox = "archive"))
        assertEquals(listOf("Note"), folder("INBOX").messages.map { it.mimeMessage.subject }, "expunged: nothing else was marked")

        // Now another app's message is marked deleted: Mail leaves its own marked too, rather than expunge both.
        append("INBOX", message("Theirs"), Flags.Flag.DELETED)
        val note = thread("Note")
        changes(lacking = setOf("MOVE", "UIDPLUS")).apply(note.id, ThreadChange(mailbox = "archive"))
        assertEquals(setOf("Note", "Theirs"), folder("INBOX").messages.map { it.mimeMessage.subject }.toSet())
        assertTrue(folder("INBOX").messages.all { it.isSet(Flags.Flag.DELETED) })
        assertEquals(setOf("Bill", "Note"), subjects("Archive"))
        assertTrue(logged.any { "left marked deleted" in it })
        // The new UID was found by Message-ID: in place, no sync needed.
        assertEquals(FolderRole.ARCHIVE, ImapFolders.parse(providerIdOf(note))!!.first)
        assertEquals(0, syncAsked)
        sync()
        assertEquals(setOf(note.id, thread("Bill").id), store.threads(acct, Place.ARCHIVE, 10, null).map { it.id }.toSet())
    }

    @Test
    fun `a message with no Message-ID moved without UIDPLUS is found by its place in the new folder`() {
        folder("Archive")
        append("INBOX", message("Plain", id = null))
        sync()
        val t = thread("Plain")
        changes(lacking = setOf("MOVE", "UIDPLUS")).apply(t.id, ThreadChange(mailbox = "archive"))
        assertEquals(FolderRole.ARCHIVE, ImapFolders.parse(providerIdOf(t))!!.first)
        assertEquals(0, syncAsked)
        sync()
        assertEquals(t.id, only().id)
    }

    @Test
    fun `a move whose new UID wasn't found leaves a copy marked deleted, which a second change before the sync skips`() {
        folder("Archive")
        folder("Trash")
        append("INBOX", message("Plain", id = null))
        append("INBOX", message("Theirs"), Flags.Flag.DELETED)
        sync()
        val t = thread("Plain")
        // Another message lands in the Archive mid-move (no Message-IDs, and one more there than was moved): not found.
        // The Inbox copy stays marked \Deleted (another app's message is marked too), and the store still points at it.
        ImapChanges(connection, store, acct, log = { append("Archive", message("Arrived", id = null)) }, syncSoon = { syncAsked++ }, lacking = setOf("MOVE", "UIDPLUS"))
            .apply(t.id, ThreadChange(mailbox = "archive"))
        assertEquals(1, syncAsked)
        assertEquals(FolderRole.INBOX, ImapFolders.parse(providerIdOf(t))!!.first)
        assertTrue(folder("INBOX").messages.all { it.isSet(Flags.Flag.DELETED) })

        // Before that sync: Trash and Read act on nothing, say so, and ask for the sync again.
        val e = assertFailsWith<ChangeFailedException> { changes(lacking = setOf("MOVE", "UIDPLUS")).apply(t.id, ThreadChange(mailbox = "trash", unread = false)) }
        assertContains(e.message!!, "isn't where Mail last saw it in Zoho Mail")
        assertEquals(emptySet(), subjects("Trash"), "the copy marked deleted was not copied again")
        assertEquals(0, folder("Trash").messages.size)
        assertFalse(folder("INBOX").messages.any { it.isSet(Flags.Flag.SEEN) })
        assertEquals(setOf("Plain", "Arrived"), subjects("Archive"))
        assertEquals(2, syncAsked)

        sync()
        assertEquals(setOf("Plain", "Arrived"), store.threads(acct, Place.ARCHIVE, 10, null).map { it.subject }.toSet())
        assertEquals(FolderRole.ARCHIVE, ImapFolders.parse(providerIdOf(thread("Plain")))!!.first)
    }

    @Test
    fun `a move finds the new UID by a Message-ID with letters outside ASCII too (#604)`() {
        folder("Archive")
        append("INBOX", message("Bill", id = String("bill@exämple.org".toByteArray(), Charsets.ISO_8859_1)))
        append("INBOX", message("Theirs"), Flags.Flag.DELETED)
        sync()
        val t = thread("Bill")
        // Another message lands there mid-move, so only the Message-ID says which it is.
        ImapChanges(connection, store, acct, log = { append("Archive", message("Arrived", id = null)) }, syncSoon = { syncAsked++ }, lacking = setOf("MOVE", "UIDPLUS"))
            .apply(t.id, ThreadChange(mailbox = "archive"))
        assertEquals(0, syncAsked)
        assertEquals(FolderRole.ARCHIVE, ImapFolders.parse(providerIdOf(t))!!.first)
    }

    @Test
    fun `MOVE without UIDPLUS finds the new UID by Message-ID`() {
        folder("Archive")
        append("Archive", message("Already there"))
        append("INBOX", message("Bill"))
        sync()
        val t = thread("Bill")
        changes(lacking = setOf("UIDPLUS")).apply(t.id, ThreadChange(mailbox = "archive"))
        assertEquals(setOf("Already there", "Bill"), subjects("Archive"))
        val uid = ImapFolders.parse(providerIdOf(t))!!.third
        assertEquals("Bill", byUid("Archive", uid).mimeMessage.subject)
        assertEquals(0, syncAsked)
        sync()
        assertEquals(t.id, thread("Bill").id)
    }

    @Test
    fun `a sync round that started before a move waits for it, and keeps the thread`() {
        folder("Archive")
        append("INBOX", message("Racing"))
        sync()
        val t = thread("Racing")
        val failures = mutableListOf<Throwable>()
        connection.changing.lock()
        val round = Thread { runCatching { sync() }.onFailure { failures += it } }
        try {
            // The round has read what is stored, and waits to compare the Inbox with it.
            round.start()
            val until = System.currentTimeMillis() + 10_000
            while (!connection.changing.hasQueuedThreads()) {
                assertTrue(System.currentTimeMillis() < until, "the sync never reached the lock")
                Thread.sleep(10)
            }
            changes().apply(t.id, ThreadChange(mailbox = "archive"))
        } finally {
            connection.changing.unlock()
        }
        round.join(30_000)
        assertEquals(emptyList(), failures)
        assertEquals(t.id, only().id)
        assertEquals("archive", only().mailbox)
        assertEquals(1, store.held(acct).size)
    }

    @Test
    fun `a sync round that read the store while a change was writing it reads it again, and keeps the thread`() {
        folder("Archive")
        append("INBOX", message("Midway"))
        append("INBOX", message("Theirs"), Flags.Flag.DELETED)
        sync()
        val t = thread("Midway")
        val failures = mutableListOf<Throwable>()
        var round: Thread? = null
        // Called inside the change, under its lock, after the server's move and before the store is written: a round
        // starts here, reads what is stored (the message still in the Inbox), and waits for the lock.
        val startRound: (String) -> Unit = {
            round = Thread { runCatching { sync() }.onFailure { failures += it } }.also { it.start() }
            val until = System.currentTimeMillis() + 10_000
            while (!connection.changing.hasQueuedThreads()) {
                check(System.currentTimeMillis() < until) { "the sync never reached the lock" }
                Thread.sleep(10)
            }
        }
        ImapChanges(connection, store, acct, log = startRound, syncSoon = { syncAsked++ }, lacking = setOf("MOVE", "UIDPLUS"))
            .apply(t.id, ThreadChange(mailbox = "archive"))
        assertNotNull(round).join(30_000)
        assertEquals(emptyList(), failures)
        assertEquals(t.id, only().id, "the thread was neither dropped from the Inbox nor read again as a new one")
        assertEquals("archive", only().mailbox)
        assertEquals(1, store.held(acct).size)
    }

    @Test
    fun `mail archived while a first sync is still reading the Inbox goes to Archive, its folder known from the start (#265)`() {
        folder("Archive")
        folder("Trash")
        append("INBOX", message("Older"))
        append("INBOX", message("Newest"))
        var made: Result<Unit>? = null
        var foldersThen = emptySet<String>()
        // A message at a time, newest first: the newest is stored while the Inbox is still being read, long before
        // Archive's and Trash's turns come.
        val first = ImapSync(connection, store, email, batchSize = 1, log = {}, arrived = { batch ->
            if (made == null && batch.isNotEmpty()) {
                foldersThen = store.folders(acct).map { it.role }.toSet()
                made = runCatching { changes().apply(thread("Newest").id, ThreadChange(mailbox = "archive")) }
            }
        })
        first.run()
        made!!.getOrThrow()
        assertEquals(setOf("inbox", "archive", "trash"), foldersThen)
        assertEquals(setOf("Newest"), subjects("Archive"))
        assertEquals(setOf("Older"), subjects("INBOX"))
        val t = thread("Newest")
        assertEquals("archive", t.mailbox)
        // The rest of that round, Archive's listing among it, and the next one keep it there, under its id.
        sync()
        assertEquals(t.id, thread("Newest").id)
        assertEquals("archive", thread("Newest").mailbox)
        assertEquals("inbox", thread("Older").mailbox)
        assertEquals(2, store.held(acct).size)
        assertEquals(0, syncAsked)
    }

    private fun Between(toServer: (String) -> String = { it }, toMail: (String) -> String = { it }) = Between(settings, password, toServer, toMail)

    /**
     * The first sync of [between]'s account, the newest Inbox message archived while the Inbox is still being read:
     * what that change came to.
     */
    private fun archivedDuringFirstSync(between: Between): Result<Unit> {
        folder("Archive")
        folder("Trash")
        append("INBOX", message("Older"))
        append("INBOX", message("Newest"))
        var made: Result<Unit>? = null
        var id: String? = null
        ImapSync(between.connection, store, email, batchSize = 1, log = {}, arrived = { batch ->
            if (made == null && batch.isNotEmpty()) {
                made = runCatching { ImapChanges(between.connection, store, acct, log = {}, syncSoon = { syncAsked++ }).apply(thread("Newest").id, ThreadChange(mailbox = "archive")) }
                id = thread("Newest").id
            }
        }).run()
        assertEquals(id, thread("Newest").id, "the mail was neither dropped nor read again as a new thread")
        assertEquals("inbox", thread("Older").mailbox)
        assertTrue(store.folders(acct).all { it.uidValidity > 0 })
        return made!!
    }

    @Test
    fun `a server whose STATUS gives no UIDVALIDITY has its folders stored in their own turns, as before (#265)`() {
        // Angus gives -1 for a UIDVALIDITY STATUS doesn't answer: stored, the folder's own turn would take it for a
        // reset and drop the mail archived into it (and read it again as a new thread). Unknown, Archive is not there
        // until its turn, as before #265: the change is refused in words, and nothing is lost.
        val between = Between(toMail = { if (it.startsWith("* STATUS")) it.replace(Regex("UIDVALIDITY \\d+"), "MESSAGES 0") else it })
        try {
            assertFailsWith<ChangeFailedException> { archivedDuringFirstSync(between).getOrThrow() }
            assertEquals(setOf("Older", "Newest"), subjects("INBOX"))
            assertEquals(2, store.held(acct).size)
        } finally {
            between.close()
        }
    }

    @Test
    fun `a folder whose STATUS is refused is left for its own turn, and the Inbox is still read (#265)`() {
        // STATUS on Trash asks for a folder the server doesn't have, so it is answered NO (as a folder gone between LIST
        // and STATUS would be); SELECT, in Trash's own turn, still finds it. Archive's STATUS was answered: its change
        // is made.
        append("Trash", message("Binned"))
        val between = Between(toServer = { if (" STATUS " in it) it.replace("Trash", "Gone") else it })
        try {
            archivedDuringFirstSync(between).getOrThrow()
            assertEquals(setOf("Newest"), subjects("Archive"))
            assertEquals("archive", thread("Newest").mailbox)
            assertEquals("trash", thread("Binned").mailbox)
            assertEquals(3, store.held(acct).size)
        } finally {
            between.close()
        }
    }

    @Test
    fun `a connection lost during STATUS ends the round, as a lost connection does, without signing in again for each folder (#265)`() {
        folder("Archive")
        folder("Trash")
        append("INBOX", message("Newest"))
        var dropped = false
        // A line that throws ends the relay's way to the server: the server, then Mail, sees the connection close.
        val between = Between(toServer = { if (" STATUS " in it && !dropped) { dropped = true; error("dropped") } else it })
        try {
            assertFailsWith<jakarta.mail.StoreClosedException> { ImapSync(between.connection, store, email, log = {}).run() }
            assertEquals(1, between.accepted)
            assertTrue(store.held(acct).isEmpty())
            // The next round finds a connection again, and reads it all.
            ImapSync(between.connection, store, email, log = {}).run()
            assertEquals("inbox", thread("Newest").mailbox)
        } finally {
            between.close()
        }
    }

    @Test
    fun `no Archive or Junk folder is said in words, and nothing is changed`() {
        append("INBOX", message("Keep"))
        sync()
        val t = thread("Keep")
        val e = assertFailsWith<ChangeFailedException> { changes().apply(t.id, ThreadChange(mailbox = "archive", unread = false)) }
        assertEquals("Zoho Mail has no Archive folder, so Mail can't archive this. Make a folder named Archive in Zoho Mail (Mail finds it at its next sync), or move this to the Trash.", e.message)
        // Nor a Junk one (#850).
        val junk = assertFailsWith<ChangeFailedException> { changes().apply(t.id, ThreadChange(mailbox = "spam")) }
        assertEquals("Zoho Mail has no Junk folder Mail can find, so Mail can't mark this as junk. Make a folder named Junk in Zoho Mail (Mail finds it at its next sync).", junk.message)
        assertEquals(setOf("Keep"), subjects("INBOX"))
        assertFalse(folder("INBOX").messages.single().isSet(Flags.Flag.SEEN), "the read was not made either")
        assertEquals("inbox", store.thread(t.id)!!.mailbox)
    }

    @Test
    fun `what the account sent or is writing, or is in the Trash, isn't moved to Junk (#857)`() {
        folder("Junk")
        folder("Trash")
        append("Trash", message("Binned"))
        append("Sent", message("Went", from = email))
        append("Drafts", message("Begun", from = email), Flags.Flag.DRAFT)
        sync()
        for (subject in listOf("Went", "Begun", "Binned")) changes().apply(thread(subject).id, ThreadChange(mailbox = "spam"))
        assertEquals(listOf(setOf("Went"), setOf("Begun"), setOf("Binned"), emptySet()), listOf("Sent", "Drafts", "Trash", "Junk").map(::subjects))
        assertEquals(listOf("sent", "drafts"), listOf("Went", "Begun").map { thread(it).mailbox })
    }

    @Test
    fun `putting mail in Quiet is refused in words, and taking it out is nothing to do`() {
        append("INBOX", message("News"))
        sync()
        val t = thread("News")
        val e = assertFailsWith<ChangeFailedException> { changes().apply(t.id, ThreadChange(quiet = "newsletter")) }
        assertEquals("Zoho Mail has nothing to keep Quiet in, so Mail can't put this mail in Quiet yet.", e.message)
        changes().apply(t.id, ThreadChange(quiet = "none"))
    }

    @Test
    fun `a message gone from the server is said, and a sync asked for`() {
        val uid = append("INBOX", message("Gone"))
        sync()
        val t = thread("Gone")
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false)
        folder("INBOX").expunge()
        val e = assertFailsWith<ChangeFailedException> { changes().apply(t.id, ThreadChange(flagged = true)) }
        assertContains(e.message!!, "isn't where Mail last saw it in Zoho Mail")
        assertTrue(e.gone)
        assertEquals(1, syncAsked)
    }

    @Test
    fun `a change cut off after the COPY asks for a sync at once, and says so in words`() {
        folder("Archive")
        append("INBOX", message("Cut"))
        append("INBOX", message("Theirs"), Flags.Flag.DELETED)
        sync()
        val t = thread("Cut")
        // The server goes away once the message is copied and marked deleted, before its new UID is looked for.
        val e = assertFailsWith<ChangeFailedException> {
            ImapChanges(connection, store, acct, log = { green.stop() }, syncSoon = { syncAsked++ }, lacking = setOf("MOVE", "UIDPLUS"))
                .apply(t.id, ThreadChange(mailbox = "archive"))
        }
        assertEquals(1, syncAsked, "the store is put right by the sync now, not at the next round")
        assertContains(e.message!!, "127.0.0.1")
        assertFalse(password in e.message!!)
        assertTrue(connection.changing.tryLock().also { if (it) connection.changing.unlock() }, "the lock is let go")
    }

    @Test
    fun `a server that turns the password down is said in words, never with the password`() {
        append("INBOX", message("Hi"))
        sync()
        val t = thread("Hi")
        val wrong = ImapConnection(settings, { "not-the-password" })
        try {
            val e = assertFailsWith<ChangeFailedException> { ImapChanges(wrong, store, acct, log = {}).apply(t.id, ThreadChange(unread = false)) }
            assertContains(e.message!!, "Zoho Mail turned down the address and password")
            assertFalse("not-the-password" in e.message!!)
        } finally {
            wrong.close()
        }
    }

    @Test
    fun `the API changes an IMAP thread end to end`() {
        folder("Trash")
        append("INBOX", message("Via API"))
        sync()
        val t = thread("Via API")
        val secret = "s".repeat(64)
        val port = ServerSocket(0).use { it.localPort }
        val changer = changes()
        val server = ApiServer(store, ImapSync(connection, store, email, log = {}), port, secret = secret, changesOf = { a -> if (a == acct) changer else null })
        server.start()
        try {
            val json = jacksonObjectMapper()
            fun post(body: String): Map<String, Any?> {
                val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/threads/change"))
                    .POST(HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json").header("X-Mail-Secret", secret).build()
                val res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString())
                assertEquals(200, res.statusCode())
                return json.readValue(res.body())
            }
            assertEquals(emptyList<Any>(), post("""{"threads":["${t.id}"],"mailbox":"trash","flagged":true}""")["failed"])
            assertEquals(setOf("Via API"), subjects("Trash"))
            assertTrue(folder("Trash").messages.single().isSet(Flags.Flag.FLAGGED))
            val now = assertNotNull(store.thread(t.id))
            assertEquals("trash", now.mailbox)
            // Archive with no Archive folder: failed, with why.
            val failed = post("""{"threads":["${t.id}"],"mailbox":"archive"}""")["failed"] as List<*>
            assertEquals(mapOf("id" to t.id, "error" to "Zoho Mail has no Archive folder, so Mail can't archive this. Make a folder named Archive in Zoho Mail (Mail finds it at its next sync), or move this to the Trash."), failed.single())
        } finally {
            server.stop()
        }
    }

    /** Each message's folder, whether it is read and flagged, on the server. */
    private fun onServer() = listOf("INBOX", "Sent", "Archive", "Trash", "Spam").flatMap { f ->
        folder(f).messages.filter { !it.isSet(Flags.Flag.DELETED) }.map { Triple(f, it.isSet(Flags.Flag.SEEN), it.isSet(Flags.Flag.FLAGGED)) to it.mimeMessage.messageID }
    }.associate { it.second to it.first }

    /** Message [id] of one conversation, an answer to [parent] or its first. */
    private fun of(id: String, parent: String?, from: String = "Tess <tess@example.com>") =
        message(if (parent == null) "Picnic plans" else "Re: Picnic plans", from = from, id = "$id@example.com").apply {
            if (parent != null) for (h in listOf("In-Reply-To", "References")) setHeader(h, "<$parent@example.com>")
        }

    @Test
    fun `Undo puts back each message as it was, and leaves alone a reply that came since (#337)`() {
        listOf("Archive", "Trash", "Spam").forEach(::folder)
        append("INBOX", of("a", null), at = 1_700_000_000_000)
        append("Sent", of("b", "a", from = email), Flags.Flag.SEEN, at = 1_700_000_100_000)
        append("Archive", of("c", "a"), Flags.Flag.SEEN, Flags.Flag.FLAGGED, at = 1_700_000_200_000)
        sync()
        val was = onServer()
        // Each message a thread of its own, one conversation: the window changes them together, as one step.
        fun threads() = Place.entries.flatMap { store.threads(acct, it, 100, null) }.map { it.id }.distinct()
        val step = threads()
        assertEquals(3, step.size)
        for ((i, change) in listOf(ThreadChange(mailbox = "archive"), ThreadChange(mailbox = "trash"), ThreadChange(mailbox = "inbox"), ThreadChange(unread = false), ThreadChange(unread = true), ThreadChange(flagged = false), ThreadChange(flagged = true)).withIndex()) {
            val did = mutableListOf<Did>()
            step.forEach { t -> changes().apply(t, change) { did += it } }
            val uid = append("INBOX", of("r$i", "a"), Flags.Flag.FLAGGED, at = 1_700_000_300_000)
            sync()
            assertEquals(4, store.held(acct).size)
            changes().undo(did)
            assertEquals(was + ("<r$i@example.com>" to Triple("INBOX", false, true)), onServer(), "$change")
            folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false)
            folder("INBOX").expunge()
            sync()
        }
        assertEquals(0, syncAsked)
    }

    @Test
    fun `Undo of Mark as unread for sent mail reads it on the server again, though the store never has it unread`() {
        val uid = append("Sent", message("Reply", from = email, to = "tess@example.com"), Flags.Flag.SEEN)
        sync()
        val did = mutableListOf<Did>()
        changes().apply(thread("Reply").id, ThreadChange(unread = true)) { did += it }
        assertFalse(byUid("Sent", uid).isSet(Flags.Flag.SEEN))
        changes().undo(did)
        assertTrue(byUid("Sent", uid).isSet(Flags.Flag.SEEN))
    }

    @Test
    fun `Undo moves a message back on a server without MOVE or UIDPLUS, and says so when Mail no longer has it`() {
        folder("Archive")
        append("INBOX", message("Lunch"))
        sync()
        val bare = setOf("MOVE", "UIDPLUS")
        val did = mutableListOf<Did>()
        changes(bare).apply(thread("Lunch").id, ThreadChange(mailbox = "archive")) { did += it }
        assertEquals(setOf("Lunch"), subjects("Archive"))
        changes(bare).undo(did)
        assertEquals(setOf("Lunch") to emptySet(), subjects("INBOX") to subjects("Archive"))
        // Gone from here: said so, not taken for done.
        store.deleteMessages(did.map { it.message })
        assertFailsWith<ChangeFailedException> { changes(bare).undo(did) }
    }

    @Test
    fun `Undo leaves a message where it was moved since`() {
        folder("Archive"); folder("Trash")
        append("INBOX", message("Lunch"))
        sync()
        val t = thread("Lunch").id
        val did = mutableListOf<Did>()
        changes().apply(t, ThreadChange(mailbox = "archive")) { did += it }
        changes().apply(t, ThreadChange(mailbox = "trash"))
        changes().undo(did)
        assertEquals(setOf("Lunch"), subjects("Trash"))
        assertEquals(emptySet(), subjects("INBOX"))
    }

    @Test
    fun `Undo of a move whose answer was lost finds the message where it went, and says so when it is nowhere`() {
        folder("Archive")
        val uid = append("INBOX", message("Lunch"), Flags.Flag.FLAGGED)
        sync()
        val m = store.messagesOf(listOf(thread("Lunch").id)).single()
        val did = listOf(Did(m.id, m.providerId, from = org.liberationdata.mail.store.FolderRole.INBOX, to = org.liberationdata.mail.store.FolderRole.ARCHIVE))
        // Never made: it is where it was, and stays there.
        changes().undo(did)
        assertEquals(setOf("Lunch"), subjects("INBOX"))
        assertEquals(0, syncAsked)
        fun goes(from: String, uid: Long) = folder(from).run { setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false); expunge() }
        // Made on the server, which Mail hasn't heard of; and a copy of it there before, which Mail knows.
        append("Archive", message("Lunch"), Flags.Flag.SEEN)
        sync()
        goes("INBOX", uid)
        append("Archive", message("Lunch"), Flags.Flag.FLAGGED)
        changes().undo(did)
        assertEquals(listOf(true), folder("INBOX").messages.map { it.isSet(Flags.Flag.FLAGGED) })
        assertEquals(listOf(true), folder("Archive").messages.filter { !it.isSet(Flags.Flag.DELETED) }.map { it.isSet(Flags.Flag.SEEN) })
        assertEquals(setOf(Gmail.INBOX, Gmail.STARRED, Gmail.UNREAD), store.messages(listOf(m.id)).single().labelIds.orEmpty().toSet())
        // In neither: said, and the account is synced.
        goes("INBOX", folder("INBOX").messageUids.max())
        assertFailsWith<ChangeFailedException> { changes().undo(did) }
        assertEquals(1, syncAsked)
    }

    /** What a move from the Inbox to the Archive notes of each of [subjects], its answer lost. */
    private fun lost(vararg subjects: String) = subjects.map { s ->
        val m = store.messagesOf(listOf(thread(s).id)).single()
        Did(m.id, m.providerId, from = FolderRole.INBOX, to = FolderRole.ARCHIVE)
    }

    private fun expunge(name: String, uid: Long) = folder(name).run { setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false); expunge() }

    @Test
    fun `Undo of a move whose answer was lost takes no message but its own, and moves none when it can't tell`() {
        folder("Archive")
        val lunch = append("INBOX", message("Lunch"))
        // An empty Message-ID, as some senders write, names nothing.
        val nameless = append("INBOX", message("Nameless", id = ""))
        sync()
        val did = lost("Lunch")
        val none = lost("Nameless")
        expunge("INBOX", lunch)
        expunge("INBOX", nameless)
        // In the Archive, none of them known here: one whose Message-ID only holds this one's, and another with an empty one.
        append("Archive", message("Another", id = "Old-Lunch@example.com"))
        append("Archive", message("Another nameless", id = ""))
        for (d in listOf(did, none)) assertFailsWith<ChangeFailedException> { changes().undo(d) }
        assertEquals(setOf("Another", "Another nameless") to emptySet(), subjects("Archive") to subjects("INBOX"))
        // Two copies, either of which may be it.
        repeat(2) { append("Archive", message("Lunch")) }
        assertFailsWith<ChangeFailedException> { changes().undo(did) }
        assertEquals(4 to 0, folder("Archive").messages.size to folder("INBOX").messages.size)
        assertEquals(3, syncAsked)
    }

    @Test
    fun `Undo of a move whose answer was lost finds a message whose Message-ID is outside ASCII (#604)`() {
        folder("Archive")
        // Read by the test server as UTF-8, so that its search matches the ID as it is, not a character for each byte.
        val utf8 = Session.getInstance(Properties().apply { setProperty("mail.mime.allowutf8", "true") })
        fun mail() = MimeMessage(utf8, "From: Tess <tess@example.com>\r\nTo: $email\r\nSubject: Lunch\r\nMessage-ID: <lunch@exämple.org>\r\n\r\nHi\r\n".byteInputStream())
        val uid = append("INBOX", mail())
        sync()
        val did = lost("Lunch")
        expunge("INBOX", uid)
        append("Archive", mail())
        changes().undo(did)
        assertEquals(setOf("Lunch") to emptySet(), subjects("INBOX") to subjects("Archive"))
        assertEquals(0, syncAsked)
    }

    @Test
    fun `Undo of a move whose answer was lost finds such a message where the server can't search outside ASCII too (#604)`() {
        folder("Archive")
        var refused = 0
        // Asked in a charset it doesn't know, the server says no.
        val between = Between(toServer = { l -> if (" CHARSET " in l) l.replace(Regex("CHARSET \\S+"), "CHARSET NONE").also { refused++ } else l })
        fun mail() = message("Lunch", id = String("Élise@exämple.org".toByteArray(), Charsets.ISO_8859_1))
        val uid = append("INBOX", mail())
        sync()
        val did = lost("Lunch")
        expunge("INBOX", uid)
        append("Archive", mail())
        ImapChanges(between.connection, store, acct, log = { logged += it }, syncSoon = { syncAsked++ }).undo(did)
        between.close()
        assertTrue(refused > 0, "no search outside ASCII was refused")
        assertEquals(setOf("Lunch") to emptySet(), subjects("INBOX") to subjects("Archive"))
        assertEquals(0, syncAsked)
    }

    @Test
    fun `Undo of a move whose answer was lost puts back those it finds, says one is missing, and the next sync agrees`() {
        folder("Archive")
        val uids = listOf("Lunch", "Dinner", "Supper").map { append("INBOX", message(it)) }
        sync()
        val did = lost("Lunch", "Dinner", "Supper")
        val threads = listOf("Lunch", "Supper").map { thread(it).id }
        uids.forEach { expunge("INBOX", it) }
        append("Archive", message("Lunch"))
        append("Archive", message("Supper"))
        assertFailsWith<ChangeFailedException> { changes().undo(did) }
        assertEquals(setOf("Lunch", "Supper") to emptySet(), subjects("INBOX") to subjects("Archive"))
        sync()
        assertEquals(threads, listOf("Lunch", "Supper").map { thread(it).id })
        assertEquals(2, store.held(acct).size)
    }

    @Test
    fun `Undo of a move whose new UID wasn't found says so before the sync, and moves nothing`() {
        folder("Archive")
        append("INBOX", message("Plain", id = null))
        append("INBOX", message("Theirs"), Flags.Flag.DELETED)
        sync()
        val bare = setOf("MOVE", "UIDPLUS")
        val did = mutableListOf<Did>()
        // As above: another message lands mid-move, neither with a Message-ID, and the Inbox copy stays marked \Deleted.
        ImapChanges(connection, store, acct, log = { append("Archive", message("Arrived", id = null)) }, syncSoon = { syncAsked++ }, lacking = bare)
            .apply(thread("Plain").id, ThreadChange(mailbox = "archive")) { did += it }
        assertFailsWith<ChangeFailedException> { changes(bare).undo(did) }
        assertEquals(setOf("Plain", "Arrived") to emptySet(), subjects("Archive") to subjects("INBOX"))
        assertEquals(2, syncAsked)
    }
}

/**
 * Between Mail and GreenMail: what Mail sends goes through [toServer], each line the server answers through
 * [toMail] (lines as ISO-8859-1, so every byte passes unchanged), for a server that answers as GreenMail doesn't.
 */
internal class Between(settings: ImapSettings, password: String, val toServer: (String) -> String = { it }, val toMail: (String) -> String = { it }) {
    private val port = settings.imapPort
    private val listening = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
    val connection = ImapConnection(settings.copy(imapPort = listening.localPort), { password })
    /** The connections Mail has made through it. */
    @Volatile var accepted = 0

    init {
        Thread {
            while (!listening.isClosed) {
                val mail = runCatching { listening.accept() }.getOrNull() ?: break
                accepted++
                val server = java.net.Socket("127.0.0.1", port)
                pass(mail.getInputStream(), server.getOutputStream(), toServer)
                pass(server.getInputStream(), mail.getOutputStream(), toMail)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun pass(from: java.io.InputStream, to: java.io.OutputStream, change: (String) -> String) = Thread {
        runCatching {
            val line = java.io.ByteArrayOutputStream()
            while (true) {
                val b = from.read()
                if (b < 0) break
                line.write(b)
                if (b == '\n'.code) {
                    to.write(change(line.toString(Charsets.ISO_8859_1)).toByteArray(Charsets.ISO_8859_1))
                    to.flush()
                    line.reset()
                }
            }
        }
        runCatching { to.close() }
    }.apply { isDaemon = true }.start()

    fun close() {
        connection.close()
        listening.close()
    }
}
