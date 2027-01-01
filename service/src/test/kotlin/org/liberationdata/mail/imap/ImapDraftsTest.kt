package org.liberationdata.mail.imap

import org.liberationdata.mail.store.FolderRole
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.drafts.CopyHandle
import org.liberationdata.mail.drafts.DraftUploader
import org.liberationdata.mail.drafts.readForTest
import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.Look
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.withThreading
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import java.nio.file.Files
import java.time.Duration
import java.util.Date
import java.util.Properties
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A draft's copy in an IMAP account's Drafts folder (#43), against GreenMail: never a real mail server. */
class ImapDraftsTest {
    private val green = GreenMail(
        arrayOf(
            ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort(),
            ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP).dynamicPort(),
        ),
    ).apply { start() }
    private val email = "ada@example.org"
    private val password = "made-up-app-password"
    private val user = green.setUser(email, email, password)
    private val dir = Files.createTempDirectory("imap-drafts-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account(email, "imap")
    private val settings = ImapSettings(
        Presets.OTHER, null, "127.0.0.1", green.imap.port, Security.NONE, "127.0.0.1", green.smtp.port, Security.NONE, email,
    )
    private val connection = ImapConnection(settings, { password })
    private val session = Session.getInstance(Properties())
    private val hosts get() = green.managers.imapHostManager
    private val logged = mutableListOf<String>()

    init {
        folder("Drafts")
        folder("Sent")
        // The folders and the account, as the first sync leaves them.
        sync()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        connection.close()
        green.stop()
        store.close()
        dir.deleteRecursively()
    }

    private fun folder(name: String) = if (name == "INBOX") hosts.getInbox(user) else (hosts.getFolder(user, name) ?: hosts.createMailbox(user, name))

    private fun sync() = ImapSync(connection, store, email, log = {}, forget = org.liberationdata.mail.sync.ForgetsBeside(store)).run()

    /** Another app removes [uid] from Drafts. */
    private fun expunge(uid: Long) {
        folder("Drafts").setFlags(Flags(Flags.Flag.DELETED), true, uid, null, false)
        folder("Drafts").expunge()
    }

    /** The messages in Drafts on the server, not marked \Deleted. */
    private fun drafts() = folder("Drafts").messages.filter { !it.isSet(Flags.Flag.DELETED) }

    /** Checks every round (rule 3), not every 5 minutes. */
    private fun uploader(lacking: Set<String> = emptySet()) =
        DraftUploader(acct, store, ImapDrafts(connection, store, acct, log = { logged += it }, lacking = lacking), nameFor = { "Ada Lovelace" }, log = { logged += it }, quietMillis = 0, maxWaitMillis = 0, checkEveryMillis = 0)

    /** GreenMail's UIDVALIDITY is the second a folder is made: waits for the next, so a folder made now has another. */
    private fun nextSecond() {
        val s = System.currentTimeMillis() / 1000
        while (System.currentTimeMillis() / 1000 == s) Thread.sleep(20)
    }

    /** The draft is still here, no longer naming a copy, its revision as uploaded. */
    private fun assertKeptUnlinked() {
        assertNotNull(store.draft(id))
        val kept = copy()!!
        assertNull(kept.serverId)
        assertNull(kept.messageId)
        assertEquals(1, kept.rev)
    }

    private fun save(rev: Long, subject: String = "Plans", open: Boolean = false, adopt: String? = null, to: String = "Tess <tess@example.com>, half-typed") = store.saveDraftIfNewer(
        DraftNode(
            id = "d0000000-0000-4000-8000-000000000001", rev = rev, account = acct, kind = "new", route = "new", to = to,
            bcc = "boss@example.com", subject = subject, html = "<p>Draft $rev</p>", open = open, modifiedAt = 0, adopt = adopt,
        ),
    )

    private val id = "d0000000-0000-4000-8000-000000000001"

    /** The draft's copy in the account, as the store knows it. */
    private fun copy(draftId: String = id) = store.draftCopy(draftId, acct)

    /** A draft another app put in Drafts, its Message-ID [messageId]. */
    private fun elsewhere(subject: String, messageId: String, flags: Flags = Flags(Flags.Flag.DRAFT), bcc: String? = null, file: Boolean = false, replyTo: String? = null, without: Boolean = false) {
        val m = MimeMessage(session).apply {
            setFrom(InternetAddress(email))
            setRecipients(Message.RecipientType.TO, "tess@example.com")
            bcc?.let { setRecipients(Message.RecipientType.BCC, it) }
            replyTo?.let { setHeader("In-Reply-To", it) }
            this.subject = subject
            if (file) {
                setContent(
                    jakarta.mail.internet.MimeMultipart("mixed").apply {
                        addBodyPart(jakarta.mail.internet.MimeBodyPart().apply { setText("written on the phone") })
                        addBodyPart(jakarta.mail.internet.MimeBodyPart().apply { setText("a file", "utf-8"); fileName = "plan.txt" })
                    },
                )
            } else {
                setText("written on the phone")
            }
            saveChanges()
            if (without) removeHeader("Message-ID") else setHeader("Message-ID", messageId)
        }
        folder("Drafts").appendMessage(m, flags, Date())
    }

    @Test
    fun `a draft is copied to Drafts as a draft, and its next revision replaces it by UID`() {
        save(1)
        val up = uploader()
        up.round()
        val first = drafts().single()
        assertTrue(first.isSet(Flags.Flag.DRAFT) && first.isSet(Flags.Flag.SEEN))
        val mime = first.mimeMessage
        assertEquals("Plans", mime.subject)
        // Bcc kept in the copy; what isn't an address yet left out of it.
        assertEquals("boss@example.com", (mime.getRecipients(Message.RecipientType.BCC).single() as InternetAddress).address)
        assertEquals(listOf("tess@example.com"), mime.getRecipients(Message.RecipientType.TO).map { (it as InternetAddress).address })
        val kept = copy()!!
        assertEquals(1, kept.rev)
        assertEquals(ImapFolders.providerId(FolderRole.DRAFTS, folder("Drafts").uidValidity, first.uid), kept.serverId)
        assertEquals(kept.messageId, mime.getHeader("Message-ID").single())

        // Nothing changed: nothing uploaded again.
        up.round()
        assertEquals(listOf(first.uid), drafts().map { it.uid })

        save(2, subject = "Plans for Friday")
        up.round()
        val second = drafts().single()
        assertEquals("Plans for Friday", second.mimeMessage.subject)
        assertNotEquals(first.uid, second.uid)
        // Gone, not left marked: GreenMail offers UIDPLUS, so the old UID alone was expunged.
        assertTrue(folder("Drafts").messages.none { it.uid == first.uid })
        val after = copy()!!
        assertEquals(2, after.rev)
        assertEquals(kept.messageId, after.messageId)
        // Nothing of what it says in the log.
        assertTrue(logged.none { "Plans" in it || "tess" in it })
    }

    @Test
    fun `replacing removes only the old copy, never mail another app marked deleted`() {
        elsewhere("Another app's", "<other@example.com>", Flags().apply { add(Flags.Flag.DRAFT); add(Flags.Flag.DELETED) })
        save(1)
        uploader().round()
        val old = copy()!!.serverId!!
        save(2)
        uploader().round()
        // UID EXPUNGE of the old copy only: the other app's deleted message is still there for it to expunge.
        val all = folder("Drafts").messages
        assertTrue(all.any { it.mimeMessage.subject == "Another app's" && it.isSet(Flags.Flag.DELETED) })
        assertTrue(all.none { ImapFolders.providerId(FolderRole.DRAFTS, folder("Drafts").uidValidity, it.uid) == old })
        assertEquals(1, drafts().size)

        // Without UIDPLUS: no EXPUNGE while anything else is marked deleted; the old copy is left marked, and taken as gone.
        val before = copy()!!.serverId!!
        save(3)
        uploader(lacking = setOf("UIDPLUS")).round()
        val again = folder("Drafts").messages
        assertTrue(again.any { it.mimeMessage.subject == "Another app's" })
        assertTrue(again.single { ImapFolders.providerId(FolderRole.DRAFTS, folder("Drafts").uidValidity, it.uid) == before }.isSet(Flags.Flag.DELETED))
        assertEquals(listOf("<p>Draft 3</p>"), drafts().map { (it.mimeMessage.content as jakarta.mail.Multipart).getBodyPart(1).content.toString().trim() })
    }

    @Test
    fun `without UIDPLUS and nothing else marked deleted, the old copy is expunged`() {
        save(1)
        uploader(lacking = setOf("UIDPLUS")).round()
        val old = drafts().single().uid
        save(2)
        uploader(lacking = setOf("UIDPLUS")).round()
        assertTrue(folder("Drafts").messages.none { it.uid == old })
        assertEquals(1, folder("Drafts").messages.size)
        assertEquals(drafts().single().uid, ImapFolders.parse(copy()!!.serverId!!)!!.third)
    }

    @Test
    fun `a discarded draft's copy is removed, and is known until it has been`() {
        save(1)
        val up = uploader()
        up.round()
        assertEquals(1, drafts().size)
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, rev = 1)
        // The server out of reach: the copy is still to be removed, and tried again later; the log says only the kind of error.
        val closed = java.net.ServerSocket(0).use { it.localPort }
        val away = ImapConnection(settings.copy(imapPort = closed), { password }, connectTimeoutMillis = 2_000)
        val unreachable = DraftUploader(acct, store, ImapDrafts(away, store, acct), log = { logged += it }, quietMillis = 0, maxWaitMillis = 0)
        unreachable.round()
        away.close()
        assertNotNull(copy()?.serverId)
        assertEquals(1, drafts().size)
        assertTrue(logged.any { "couldn't be removed from" in it && "trying again" in it })
        up.round()
        assertTrue(drafts().isEmpty())
        assertNull(copy())
    }

    @Test
    fun `a sign-in the IMAP server puts off isn't a refused one, so the draft is copied later`() {
        save(1)
        var answer = ""
        java.net.ServerSocket(0).use { socket ->
            Thread {
                while (true) (runCatching { socket.accept() }.getOrNull() ?: break).use { c ->
                    val input = c.getInputStream().bufferedReader(Charsets.US_ASCII)
                    fun say(line: String) { c.getOutputStream().write("$line\r\n".toByteArray()); c.getOutputStream().flush() }
                    say("* OK fake")
                    while (true) {
                        val (tag, command) = (input.readLine() ?: break).split(' ').let { it[0] to it.getOrElse(1) { "" }.uppercase() }
                        if (command == "CAPABILITY") say("* CAPABILITY IMAP4rev1")
                        say(if (command == "LOGIN") "$tag NO $answer" else "$tag OK")
                    }
                }
            }.apply { isDaemon = true; start() }
            fun refused(): Boolean = ImapConnection(settings.copy(imapPort = socket.localPort), { password }).use { c ->
                DraftUploader(acct, store, ImapDrafts(c, store, acct), log = { logged += it }, quietMillis = 0, maxWaitMillis = 0).let { it.round(); it.refused }
            }
            for (forNow in listOf("[UNAVAILABLE] Temporary authentication failure", "[LIMIT] Maximum number of connections from user+IP exceeded", "[ALERT] Too many simultaneous connections. (Failure)")) {
                answer = forNow
                assertFalse(refused(), forNow)
            }
            answer = "[AUTHENTICATIONFAILED] Invalid credentials"
            assertTrue(refused())
        }
        uploader().round()
        assertEquals(1, drafts().size)
    }

    @Test
    fun `a sent draft's copy is removed after the send succeeds`() {
        save(1)
        val up = uploader()
        up.round()
        val outbox = OnceOutbox(ImapOutbox(connection, store, acct, log = {}, sentChecks = listOf(Duration.ofMillis(10))), { _, _, _ -> Look() })
        outbox.send(acct, SendRequest(to = "tess@example.com", subject = "Plans", text = "Hi", html = "<p>Hi</p>", sendId = "send-id-draft-000001", draft = id))
        // The copy stays until the send has gone; then (as the API does) the draft goes, and the uploader removes its copy.
        assertEquals(1, drafts().size)
        store.removeDraft(id, DraftTombstoneNode.SENT)
        up.round()
        assertTrue(drafts().isEmpty())
        assertEquals(DraftTombstoneNode.SENT, store.draftTombstone(id)!!.reason)
    }

    @Test
    fun `Mail's own copy isn't listed as the server's draft, one made elsewhere is, and editing it adopts it`() {
        save(1)
        uploader().round()
        elsewhere("From the phone", "<phone-1@example.com>")
        sync()
        val listed = store.threads(acct, Place.DRAFTS, 10, null)
        assertEquals(listOf("From the phone"), listed.map { it.subject })

        // Opened in Compose and changed: a draft here, naming the one it came from.
        val phone = store.messagesOf(listOf(listed.single().id)).single().also { store.readForTest(it, acct) }
        val other = "d0000000-0000-4000-8000-000000000002"
        store.saveDraftIfNewer(DraftNode(id = other, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.com", subject = "From the phone, edited", html = "<p>edited</p>", open = true, modifiedAt = 0, adopt = phone.id))
        uploader().round(all = true)
        val adopted = copy(other)!!
        assertEquals(1, adopted.rev)
        assertEquals("<phone-1@example.com>", adopted.messageId)
        // Listed once, as this computer's draft; on the server, its new version in place of the old.
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
        assertEquals(setOf("Plans", "From the phone, edited"), drafts().map { it.mimeMessage.subject }.toSet())
        sync()
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
    }

    @Test
    fun `a copy changed elsewhere while this one changed too keeps both`() {
        save(1)
        uploader().round()
        val ours = copy()!!
        // Another device saves its version: a new message with the same Message-ID in place of Mail's UID.
        elsewhere("Edited on the phone", ours.messageId!!)
        expunge(ImapFolders.parse(ours.serverId!!)!!.third)
        save(2, subject = "Edited here")
        uploader().round()
        assertEquals(setOf("Edited on the phone", "Edited here"), drafts().map { it.mimeMessage.subject }.toSet())
        val after = copy()!!
        assertNotEquals(ours.messageId, after.messageId)
        assertEquals(2, after.rev)
    }

    @Test
    fun `a copy changed elsewhere while this one is unchanged and closed leaves the server's as the draft`() {
        save(1, to = "tess@example.com")
        val up = uploader()
        up.round()
        val ours = copy()!!
        elsewhere("Edited on the phone", ours.messageId!!)
        expunge(ImapFolders.parse(ours.serverId!!)!!.third)
        // Quitting's flush checks nothing: still here.
        up.round(all = true)
        assertNotNull(copy()?.serverId)
        up.round()
        // Removed here, nothing removed there.
        assertNull(store.draft(id))
        assertNull(copy())
        assertEquals(listOf("Edited on the phone"), drafts().map { it.mimeMessage.subject })
        sync()
        assertEquals(listOf("Edited on the phone"), store.threads(acct, Place.DRAFTS, 10, null).map { it.subject })
    }

    @Test
    fun `a copy gone while an older message with its Message-ID is still there isn't changed elsewhere, so the draft is kept (#605)`() {
        save(1, to = "tess@example.com")
        val up = uploader()
        up.round()
        elsewhere("An older one", copy()!!.messageId!!)
        save(2, to = "tess@example.com")
        up.round()
        expunge(ImapFolders.parse(copy()!!.serverId!!)!!.third)
        up.round()
        assertNotNull(store.draft(id))
        assertNull(copy()!!.serverId)
        assertEquals(listOf("An older one"), drafts().map { it.mimeMessage.subject })
    }

    @Test
    fun `a draft made elsewhere with a Message-ID outside ASCII is taken over, its copy keeping that, and stays the draft's (#605)`() {
        for ((n, theirId) in listOf("phone@exämple.org", "voilà@example.org", "田中@example.org").withIndex()) {
            val m = MimeMessage(Session.getInstance(Properties()), ("From: $email\r\nTo: tess@example.com\r\nSubject: Plans\r\n" +
                "Message-ID: <$theirId>\r\nMIME-Version: 1.0\r\nContent-Type: text/plain\r\n\r\nHi\r\n").byteInputStream())
            folder("Drafts").appendMessage(m, Flags(Flags.Flag.DRAFT), Date())
            sync()
            val theirs = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
            // Without UIDPLUS too, where a copy made is found by its Message-ID.
            val up = uploader(if (n == 1) setOf("UIDPLUS") else emptySet())
            val draft = "$id-$n"
            for (rev in 1L..2L) {
                store.saveDraftIfNewer(DraftNode(id = draft, rev = rev, account = acct, kind = "new", route = "new", to = "tess@example.com", subject = "Edited $rev", html = "<p>edited</p>", open = false, modifiedAt = 0, adopt = theirs.id))
                repeat(2) { up.round() }
                assertNotNull(store.draft(draft), theirId)
                assertNotNull(copy(draft)?.serverId, "known for Mail's own: $theirId")
                val there = drafts().single().mimeMessage
                assertEquals("Edited $rev", there.subject)
                assertContains(java.io.ByteArrayOutputStream().also(there::writeTo).toString(Charsets.UTF_8), "Message-ID: <$theirId>\r\n")
            }
            store.removeDraft(draft, "discarded")
            up.round()
            assertEquals(0, drafts().size, theirId)
            sync()
        }
    }

    @Test
    fun `a draft made elsewhere, deleted there with an older version left beside it, is gone, not changed (#611)`() {
        fun put(words: String) = folder("Drafts").appendMessage(
            MimeMessage(null, "From: $email\r\nTo: tess@example.com\r\nSubject: Edited on the phone\r\nMessage-ID: <phone@example.com>\r\n\r\n$words\r\n".byteInputStream()),
            Flags(Flags.Flag.DRAFT), Date(),
        )
        fun stored(uid: Long) = store.messagesOf(store.threads(acct, Place.DRAFTS, 10, null).map { it.id }).single { it.providerId.endsWith(".$uid") }
        put("Hi")
        put("Hi, again")
        sync()
        val (older, newer) = drafts().map { it.uid }.sorted()
        val opened = stored(newer)
        assertTrue(uploader().asOpened(id, opened.id, opened.messageId).same)
        expunge(newer)
        // Before the sync has seen it go, and after.
        assertEquals(DraftUploader.Opened(false), uploader().asOpened(id, opened.id, opened.messageId))
        sync()
        assertEquals(DraftUploader.Opened(false), uploader().asOpened(id, opened.id, opened.messageId))
        // One made since is the newer version, the older one still there.
        put("Hi, once more")
        sync()
        val latest = stored(drafts().maxOf { it.uid })
        assertEquals(DraftUploader.Opened(false, true, latest.id), uploader().asOpened(id, opened.id, opened.messageId))
        assertTrue(drafts().any { it.uid == older })
    }

    @Test
    fun `a draft made elsewhere, moved to Trash in Mail with an older version left in Drafts, is gone, not changed (#611)`() {
        // Of another UIDVALIDITY than Drafts.
        nextSecond()
        folder("Trash")
        for (words in listOf("Hi", "Hi, again")) elsewhere(words, "<phone@example.com>")
        sync()
        val opened = store.messagesOf(store.threads(acct, Place.DRAFTS, 10, null).map { it.id }).maxBy { ImapFolders.parse(it.providerId)!!.third }
        ImapChanges(connection, store, acct).apply(opened.threadId, ThreadChange(mailbox = "trash"))
        // Its own id says where it was as it was opened.
        assertEquals(FolderRole.TRASH, ImapFolders.parse(store.messages(listOf(opened.id)).single().providerId)!!.first)
        assertEquals(listOf("Hi"), drafts().map { it.mimeMessage.subject })
        assertEquals(DraftUploader.Opened(false), uploader().asOpened(id, opened.id, opened.messageId))
    }

    @Test
    fun `a draft made elsewhere, put back from Trash in Mail after an older version was, is gone, not changed (#611)`() {
        folder("Trash")
        for (words in listOf("Hi", "Hi, again")) elsewhere(words, "<phone@example.com>")
        sync()
        val (older, opened) = store.messagesOf(store.threads(acct, Place.DRAFTS, 10, null).map { it.id }).sortedBy { ImapFolders.parse(it.providerId)!!.third }
        for (m in listOf(older, opened)) for (to in listOf("trash", "archive")) ImapChanges(connection, store, acct).apply(m.threadId, ThreadChange(mailbox = to))
        // The older one's UID is now above the one in the opened one's own id, and below where that is.
        val (first, second) = listOf(older, opened).map { ImapFolders.parse(store.messages(listOf(it.id)).single().providerId)!! }
        assertEquals(listOf(FolderRole.DRAFTS, FolderRole.DRAFTS), listOf(first.first, second.first))
        assertTrue(first.third > ImapFolders.parse(opened.providerId)!!.third && second.third > first.third)
        assertTrue(uploader().asOpened(id, opened.id, opened.messageId).same)
        expunge(second.third)
        assertEquals(DraftUploader.Opened(false), uploader().asOpened(id, opened.id, opened.messageId))
    }

    @Test
    fun `a UID says which version is newer only in the same folder, under the same UIDVALIDITY (#611)`() {
        val server = ImapDrafts(connection, store, acct)
        fun after(than: String) = server.after(CopyHandle("drafts.7.10", null, "<phone@example.com>"), than)
        assertTrue(after("drafts.7.9"))
        assertFalse(after("drafts.7.10"))
        assertFalse(after("drafts.7.50"))
        assertTrue(after("drafts.6.50"))
        // Folders made in the same second can share a UIDVALIDITY.
        assertTrue(after("trash.7.50"))
    }

    @Test
    fun `a draft made elsewhere and changed there is found by the Message-ID it was read with, ending in any letter (#605)`() {
        for (theirId in listOf("phone@exämple", "phone@voilà")) for (reads in listOf("true", "false")) {
            // As Mail reads it, a character for each byte: the last of à is a no-break space.
            val read = String(theirId.toByteArray(), Charsets.ISO_8859_1)
            // The test server reads it as UTF-8, so that its search matches it as it is; or as Mail does.
            val utf8 = Session.getInstance(Properties().apply { setProperty("mail.mime.allowutf8", reads) })
            val m = MimeMessage(utf8, "From: $email\r\nTo: tess@example.com\r\nSubject: Edited on the phone\r\nMessage-ID: <$theirId>\r\n\r\nHi\r\n".byteInputStream())
            folder("Drafts").appendMessage(m, Flags(Flags.Flag.DRAFT), Date())
            sync()
            val latest = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single()
            assertEquals(read, latest.messageId)
            assertEquals(DraftUploader.Opened(false, true, latest.id), uploader().asOpened(id, Ids.message(acct, "gone"), read), theirId)
            expunge(drafts().single().uid)
            sync()
        }
    }

    @Test
    fun `an open draft whose copy went elsewhere is kept, and uploaded again only once it changes`() {
        save(1, open = true)
        val up = uploader()
        up.round()
        expunge(drafts().single().uid)
        up.round(all = true)
        // Open in a Compose window: never removed under it. Closed draft checks skip it; it is uploaded when it changes.
        assertNotNull(store.draft(id))
        assertTrue(drafts().isEmpty())
        save(2, open = true)
        up.round(all = true)
        assertEquals(1, drafts().size)
    }

    @Test
    fun `a draft made elsewhere holding what Mail's copy can't (a Bcc this one doesn't hold, a file, a reply's headers) isn't replaced, both are kept`() {
        elsewhere("With a Bcc", "<phone-bcc@example.com>", bcc = "boss@example.com")
        elsewhere("With a file", "<phone-file@example.com>", file = true)
        elsewhere("A reply", "<phone-reply@example.com>", replyTo = "<earlier@example.com>")
        sync()
        val listed = store.threads(acct, Place.DRAFTS, 10, null)
        assertEquals(3, listed.size)
        for ((n, t) in listed.withIndex()) {
            val m = store.messagesOf(listOf(t.id)).single().also { store.readForTest(it, acct) }
            store.saveDraftIfNewer(DraftNode(id = "d0000000-0000-4000-8000-00000000010$n", rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.com", subject = "${m.subject}, edited", html = "<p>edited</p>", open = true, modifiedAt = 0, adopt = m.id))
        }
        uploader().round(all = true)
        // Each server draft as it was, still listed; each edit a copy of its own.
        assertEquals(
            setOf("With a Bcc", "With a file", "A reply", "With a Bcc, edited", "With a file, edited", "A reply, edited"),
            drafts().map { it.mimeMessage.subject }.toSet(),
        )
        assertEquals(3, store.threads(acct, Place.DRAFTS, 10, null).size)
    }

    @Test
    fun `a draft made elsewhere to addresses with letters outside ASCII is read as it says (#595)`() {
        val m = MimeMessage(Session.getInstance(Properties()), ("From: $email\r\nTo: zoë@example.org\r\nBcc: 田中@example.net\r\nSubject: Plans\r\n" +
            "Message-ID: <phone-utf8@exämple.org>\r\nMIME-Version: 1.0\r\nContent-Type: text/plain\r\n\r\nHi\r\n").byteInputStream())
        folder("Drafts").appendMessage(m, Flags(Flags.Flag.DRAFT), Date())
        sync()
        val got = store.threads(acct, Place.DRAFTS, 10, null).single().let { store.messagesOf(listOf(it.id)) }.single()
        assertEquals(listOf("zoë@example.org"), got.toEmails)
        assertEquals(listOf(Address("田中@example.net", null)), uploader().bccOf(got))
    }

    @Test
    fun `a draft made elsewhere with a Bcc is read from the server as the page asks, and adopted by one still holding it, its copy keeping it (#254)`() {
        elsewhere("With a Bcc", "<phone-bcc@example.com>", bcc = "The Boss <boss@example.com>, ana@example.com")
        sync()
        val m = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
        assertEquals(listOf(Address("boss@example.com", "The Boss"), Address("ana@example.com", null)), uploader().bccOf(m))
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.com", bcc = "boss@example.com, ana@example.com", subject = "With a Bcc, edited", html = "<p>edited</p>", open = true, modifiedAt = 0, adopt = m.id))
        uploader().round(all = true)
        val copy = drafts().single().mimeMessage
        assertEquals("With a Bcc, edited", copy.subject)
        assertEquals(listOf("boss@example.com", "ana@example.com"), copy.getRecipients(Message.RecipientType.BCC).map { (it as InternetAddress).address })
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
        // Gone from the server: nothing to read.
        assertNull(uploader().bccOf(m))
    }

    @Test
    fun `a reply begun elsewhere is adopted by a reply to the same message, its copy keeping In-Reply-To`() {
        // Mail to oneself: a copy in the Inbox and one in Sent, either of which the reply may answer.
        for (name in listOf("INBOX", "Sent")) folder(name).appendMessage(
            MimeMessage(session).apply {
                setFrom(InternetAddress("tess@example.com"))
                setRecipients(Message.RecipientType.TO, email)
                subject = "Lunch"
                setText("Saturday?")
                setHeader("References", "<first@example.com>")
                saveChanges()
                setHeader("Message-ID", "<in@example.com>")
            },
            Flags(), Date(),
        )
        elsewhere("Re: Lunch", "<phone-reply@example.com>", replyTo = "<in@example.com>")
        sync()
        val listed = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single { it.subject == "Re: Lunch" }.also { store.readForTest(it, acct) }
        val answered = store.messages(store.copiesOf("in@example.com"))
        assertEquals(2, answered.size)
        store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "reply", route = "reply:t", inReplyTo = answered.last().id, to = "tess@example.com", subject = "Re: Lunch, edited", html = "<p>edited</p>", open = true, modifiedAt = 0, adopt = listed.id))
        uploader().round(all = true)
        val copied = drafts().single().mimeMessage
        assertEquals("Re: Lunch, edited", copied.subject)
        assertEquals("<phone-reply@example.com>", copied.messageID)
        assertEquals("<in@example.com>", copied.getHeader("In-Reply-To").single())
        assertEquals("<first@example.com> <in@example.com>", copied.getHeader("References").single().replace(Regex("\\s+"), " "))
        assertTrue(store.threads(acct, Place.DRAFTS, 10, null).isEmpty())
    }

    @Test
    fun `a reply's copy keeps its In-Reply-To and References once another device files the message it answers`() {
        folder("INBOX").appendMessage(
            MimeMessage(session).apply {
                setFrom(InternetAddress("tess@example.com"))
                subject = "Lunch"
                setText("Saturday?")
                setHeader("References", "<first@example.com>")
                saveChanges()
                setHeader("Message-ID", "<in@example.com>")
            },
            Flags(), Date(),
        )
        sync()
        val answered = store.copiesOf("in@example.com").single()
        fun reply(rev: Long) = store.saveDraftIfNewer(DraftNode(id = id, rev = rev, account = acct, kind = "reply", route = "reply:t", inReplyTo = answered, to = "tess@example.com", subject = "Re: Lunch $rev", html = "<p>Yes</p>", open = true, modifiedAt = 0))
        reply(1)
        val up = uploader()
        up.round(all = true)
        val inbox = folder("INBOX").messages.single()
        folder("Archive").appendMessage(MimeMessage(inbox.mimeMessage), Flags(), Date())
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, inbox.uid, null, false)
        folder("INBOX").expunge()
        sync()
        assertTrue(store.messages(listOf(answered)).isEmpty())
        reply(2)
        up.round(all = true)
        val copied = drafts().single().mimeMessage
        assertEquals("Re: Lunch 2", copied.subject)
        assertEquals("<in@example.com>", copied.getHeader("In-Reply-To")?.single())
        assertEquals("<first@example.com> <in@example.com>", copied.getHeader("References").single().replace(Regex("\\s+"), " "))
    }

    @Test
    fun `a reply begun elsewhere, stored before Mail kept the message it answers, has its headers read again, once`() {
        elsewhere("Re: Lunch", "<phone-reply@example.com>", replyTo = "<in@example.com>")
        sync()
        fun listed() = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single()
        val before = listed()
        assertEquals("in@example.com", before.answersId)
        store.execForTest("MATCH (m:Message {id: \$id}) SET m.answersId = null", mapOf("id" to before.id))
        assertTrue(store.held(acct).single().answersUnread)
        sync()
        assertEquals(before, listed())
        // One whose In-Reply-To names none, or several: read, so not asked for again.
        store.saveThreading(listOf(before.withThreading(mapOf("message-id" to "<phone-reply@example.com>", "references" to "<in@example.com>"))))
        assertEquals(false, store.held(acct).single().answersUnread)
        assertTrue(store.answeredBy(listOf(listed())).isEmpty())
    }

    @Test
    fun `a draft made elsewhere that has gone from the server isn't adopted, and its edit here is a copy of its own`() {
        elsewhere("From the phone", "<phone-1@example.com>")
        sync()
        val phone = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single()
        // Deleted on the phone, not synced yet here.
        expunge(drafts().single().uid)
        assertNull(ImapDrafts(connection, store, acct).adopt(phone))
        save(1, subject = "From the phone, edited", adopt = phone.id)
        uploader().round()
        assertEquals(listOf("From the phone, edited"), drafts().map { it.mimeMessage.subject })
        assertNotEquals("<phone-1@example.com>", copy()!!.messageId)
    }

    @Test
    fun `a copy sent by another app (its Message-ID in Sent, its UID gone) takes the draft from here`() {
        save(1)
        val up = uploader()
        up.round()
        val copy = drafts().single()
        folder("Sent").appendMessage(MimeMessage(copy.mimeMessage), Flags(Flags.Flag.SEEN), Date())
        expunge(copy.uid)
        up.round()
        assertNull(store.draft(id))
        assertNull(copy())
    }

    /** Another app sends the draft's copy: gone from Drafts, and in Sent under a Message-ID of its own, as [change] left it. */
    private fun sendElsewhere(change: MimeMessage.() -> Unit = {}) {
        val copy = drafts().single()
        val m = object : MimeMessage(MimeMessage(copy.mimeMessage)) {
            override fun updateMessageID() = setHeader("Message-ID", "<phone-1@example.org>")
        }
        m.change()
        m.saveChanges()
        folder("Sent").appendMessage(m, Flags(Flags.Flag.SEEN), Date())
        expunge(copy.uid)
    }

    @Test
    fun `a draft sent from another device under another Message-ID stays, and says it may have been sent once Sent is read (#179)`() {
        save(1)
        val up = uploader()
        up.round()
        sendElsewhere()
        up.round()
        assertKeptUnlinked()
        // Its message isn't here yet.
        assertNull(store.draft(id)!!.sentAs)
        sync()
        up.round()
        assertEquals("phone-1@example.org", store.messages(listOf(store.draft(id)!!.sentAs!!)).single().messageId)
        // Kept so by the page's next save, and by a Delete undone.
        save(2)
        assertNotNull(store.draft(id)!!.sentAs)
        store.removeDraft(id, org.liberationdata.mail.store.DraftTombstoneNode.DISCARDED, rev = 2)
        save(3)
        assertNotNull(store.draft(id)!!.sentAs)
        assertTrue(logged.none { "Plans" in it })
    }

    @Test
    fun `a copy made before Mail noted when is looked after too, from when its draft was last changed (#179)`() {
        save(1)
        val up = uploader()
        up.round()
        store.updateDraftCopy(copy()!!) { it.copy(madeAt = null) }
        sendElsewhere()
        sync()
        assertEquals("phone-1@example.org", store.messages(listOf(up.sentElsewhere(id)!!.message!!)).single().messageId)
        assertEquals(0, store.draft(id)!!.goneFrom)
        up.round()
        assertKeptUnlinked()
    }

    @Test
    fun `sent from another device a moment ago, found as it is about to be sent from its open window, after a sync round (#179)`() {
        save(1, open = true)
        var now = System.currentTimeMillis()
        var rounds = 0
        val up = DraftUploader(acct, store, ImapDrafts(connection, store, acct), quietMillis = 0, maxWaitMillis = 0, checkEveryMillis = 0, clock = { now }).start(awaitRound = { rounds++; sync() })
        try {
            up.flush(20_000)
            assertNotNull(copy()?.serverId)
            // Made a moment ago: not asked about.
            sendElsewhere()
            assertNull(up.sentElsewhere(id))
            now += 61_000
            val found = up.sentElsewhere(id)
            assertEquals("phone-1@example.org", store.messages(listOf(found!!.message!!)).single().messageId)
            assertEquals(1, rounds)
            // Known now: nothing more is asked.
            assertEquals(found, up.sentElsewhere(id))
            assertEquals(1, rounds)
            assertNotNull(store.draft(id))
        } finally {
            up.close()
        }
    }

    @Test
    fun `what isn't the draft as another device could have sent it isn't taken for it (#179)`() {
        fun sentAs(change: MimeMessage.() -> Unit): String? {
            save(1)
            val up = uploader()
            up.round()
            sendElsewhere(change)
            sync()
            up.round()
            return store.draft(id)!!.sentAs.also {
                store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftCopy OR n:DraftTombstone DETACH DELETE n")
                folder("Sent").deleteAllMessages()
                sync()
            }
        }
        assertNull(sentAs { subject = "Other plans" })
        assertNull(sentAs { setRecipients(Message.RecipientType.TO, "sam@example.com") })
        // Someone added there, and the text finished: still that draft.
        assertNotNull(sentAs { addRecipients(Message.RecipientType.CC, "sam@example.com"); setText("Finished on the phone.") })
        assertNotNull(sentAs { subject = " plans " })
    }

    @Test
    fun `a draft with no subject is taken for one with none to the same people, and one with neither for nothing (#179)`() {
        fun sentAs(to: String, change: MimeMessage.() -> Unit = {}): String? {
            save(1, subject = "", to = to)
            val up = uploader()
            up.round()
            sendElsewhere(change)
            sync()
            up.round()
            return store.draft(id)!!.sentAs.also {
                store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftCopy OR n:DraftTombstone DETACH DELETE n")
                folder("Sent").deleteAllMessages()
                sync()
            }
        }
        assertNotNull(sentAs("tess@example.com"))
        assertNull(sentAs("tess@example.com") { addRecipients(Message.RecipientType.CC, "sam@example.com") })
        assertNull(sentAs(""))
    }

    @Test
    fun `an open draft sent from another device with its own Message-ID is asked about too (#179)`() {
        save(1, open = true)
        val up = uploader()
        up.round()
        store.updateDraftCopy(copy()!!) { it.copy(madeAt = System.currentTimeMillis() - 61_000) }
        val copy = drafts().single()
        folder("Sent").appendMessage(MimeMessage(copy.mimeMessage), Flags(Flags.Flag.SEEN), Date())
        expunge(copy.uid)
        // Not here to be shown, but certain.
        assertEquals(DraftUploader.SentElsewhere(null), up.sentElsewhere(id))
        sync()
        assertNotNull(up.sentElsewhere(id)!!.message)
    }

    @Test
    fun `a draft only deleted elsewhere, or whose server can't be asked, is sent with nothing asked (#179)`() {
        save(1)
        val up = uploader()
        up.round()
        store.updateDraftCopy(copy()!!) { it.copy(madeAt = System.currentTimeMillis() - 61_000) }
        assertNull(up.sentElsewhere(id))
        val away = ImapConnection(settings.copy(imapPort = java.net.ServerSocket(0).use { it.localPort }), { password }, connectTimeoutMillis = 2_000)
        assertNull(DraftUploader(acct, store, ImapDrafts(away, store, acct), log = {}).sentElsewhere(id))
        expunge(drafts().single().uid)
        assertNull(up.sentElsewhere(id))
        // Asked again, it went no later than it was first found gone; and sending still knows the copy it had.
        val gone = store.draft(id)!!.goneAt
        assertNotNull(gone)
        Thread.sleep(5)
        assertNull(up.sentElsewhere(id))
        assertEquals(gone, store.draft(id)!!.goneAt)
        assertNotNull(copy()?.serverId)
        up.round()
        assertKeptUnlinked()
    }

    @Test
    fun `a copy gone from Drafts with no trace is only missing, and the draft is kept here`() {
        save(1)
        val up = uploader()
        up.round()
        expunge(drafts().single().uid)
        up.round()
        assertKeptUnlinked()
        assertTrue(logged.none { "Plans" in it })
    }

    @Test
    fun `Drafts renamed and another folder chosen as Drafts keeps the draft here and removes nothing`() {
        save(1)
        val up = uploader()
        up.round()
        nextSecond()
        hosts.renameMailbox(user, "Drafts", "Old Drafts")
        folder("Drafts")
        up.round()
        assertKeptUnlinked()
        // The old copy is where the rename put it; nothing was removed.
        assertEquals(1, folder("Old Drafts").messages.size)
        assertTrue(drafts().isEmpty())
        // Changed again: a new copy in the Drafts folder there is now.
        save(2, subject = "Plans, again")
        up.round()
        assertEquals(listOf("Plans, again"), drafts().map { it.mimeMessage.subject })
    }

    @Test
    fun `a new UIDVALIDITY with Mail's copy at another UID keeps the draft here`() {
        save(1)
        val up = uploader()
        up.round()
        val before = folder("Drafts").uidValidity
        val copy = MimeMessage(drafts().single().mimeMessage)
        // The server's UIDs reset: the same messages, a new UIDVALIDITY. Our Message-ID at a UID under it isn't evidence.
        nextSecond()
        hosts.deleteMailbox(user, "Drafts")
        folder("Drafts").appendMessage(copy, Flags(Flags.Flag.DRAFT), Date())
        assertNotEquals(before, folder("Drafts").uidValidity)
        up.round()
        assertKeptUnlinked()
        assertEquals(1, drafts().size)
    }

    /**
     * A copy in Drafts, then another folder (made the same second, so of the same UIDVALIDITY) taking its name, with
     * another app's draft at the copy's UID.
     */
    private fun anotherDraftsWithTheSameUids(): DraftUploader {
        var made = 0
        while (true) {
            made++
            hosts.createMailbox(user, "Two $made")
            hosts.getFolder(user, "Drafts")?.let { hosts.deleteMailbox(user, "Drafts") }
            if (folder("Drafts").uidValidity == folder("Two $made").uidValidity) break
        }
        save(1)
        val up = uploader()
        up.round()
        val uid = drafts().single().uid
        hosts.renameMailbox(user, "Drafts", "Old Drafts")
        hosts.renameMailbox(user, "Two $made", "Drafts")
        elsewhere("From the phone", "<phone-1@example.com>")
        assertEquals(uid, drafts().single().uid)
        return up
    }

    @Test
    fun `another folder chosen as Drafts under the same UIDVALIDITY, a Discard never removes the mail at the copy's UID there`() {
        val up = anotherDraftsWithTheSameUids()
        store.removeDraft(id, DraftTombstoneNode.DISCARDED, 1)
        up.round()
        assertEquals(listOf("From the phone"), drafts().map { it.mimeMessage.subject })
    }

    @Test
    fun `another folder chosen as Drafts under the same UIDVALIDITY, the mail at the copy's UID there isn't replaced, and is listed`() {
        val up = anotherDraftsWithTheSameUids()
        up.round()
        assertKeptUnlinked()
        save(2, subject = "Plans, again")
        up.round()
        assertEquals(setOf("From the phone", "Plans, again"), drafts().map { it.mimeMessage.subject }.toSet())
        sync()
        assertEquals(listOf("From the phone"), store.threads(acct, Place.DRAFTS, 10, null).map { it.subject })
    }

    // ---- with files (#157) ------------------------------------------------------------------------------------------

    private fun filing(lacking: Set<String> = emptySet(), size: Int = 300_000): DraftUploader {
        val content = ByteArray(size) { (it % 251).toByte() }
        java.nio.file.Files.write(dir.resolve("plan.pdf"), content)
        store.saveOutgoing(org.liberationdata.mail.store.OutgoingFileNode(id = "plan.pdf", name = "plan.pdf", type = "application/pdf", size = content.size.toLong(), sha256 = java.security.MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }, at = 0))
        return DraftUploader(
            acct, store, ImapDrafts(connection, store, acct, log = { logged += it }, lacking = lacking), log = { logged += it }, quietMillis = 0, maxWaitMillis = 0, checkEveryMillis = 60_000,
            filesOf = { ids -> store.outgoing(ids).map { org.liberationdata.mail.gmail.OutgoingFile(it.name, it.type, null, it.size, it.sha256, dir.resolve(it.id)) } },
        )
    }

    private fun saveWithFile(rev: Long, words: String = "Draft $rev") = store.saveDraftIfNewer(
        DraftNode(id = id, rev = rev, account = acct, kind = "new", route = "new", subject = "Plans", html = "<p>$words</p>", attachments = listOf("plan.pdf"), open = false, modifiedAt = 0),
    )

    /** The bytes of the one file on the one draft on the server. */
    private fun fileThere(): ByteArray {
        val m = MimeMessage(session, java.io.ByteArrayInputStream(java.io.ByteArrayOutputStream().also { drafts().single().mimeMessage.writeTo(it) }.toByteArray()))
        return (m.content as jakarta.mail.Multipart).let { mp -> (0 until mp.count).map(mp::getBodyPart).single { it.fileName == "plan.pdf" }.inputStream.readAllBytes() }
    }

    @Test
    fun `a copy carries its draft's file whole, and is replaced with it, with UIDPLUS or without`() {
        for (lacking in listOf(emptySet(), setOf("UIDPLUS"))) {
            val up = filing(lacking)
            saveWithFile(1)
            up.round()
            assertTrue(fileThere().contentEquals(java.nio.file.Files.readAllBytes(dir.resolve("plan.pdf"))))
            saveWithFile(2)
            up.round()
            assertTrue(fileThere().contentEquals(java.nio.file.Files.readAllBytes(dir.resolve("plan.pdf"))))
            assertEquals(2, copy()!!.rev)
            // The sync takes it for Mail's own, not a draft made elsewhere.
            sync()
            assertEquals(emptyList(), store.threads(acct, org.liberationdata.mail.store.Place.DRAFTS, 10, null).map { it.id })
            store.removeDraft(id, org.liberationdata.mail.store.DraftTombstoneNode.DISCARDED)
            up.round()
            assertEquals(0, drafts().size)
            store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftCopy OR n:DraftTombstone DETACH DELETE n")
        }
    }

    @Test
    fun `a copy with a file is put there while a change or the sync holds the account's lock, so new mail never waits for it`() {
        val up = filing()
        saveWithFile(1)
        connection.changing.lock()
        val round = Thread { up.round() }.apply { start() }
        try {
            val until = System.nanoTime() + 20_000_000_000
            while (drafts().isEmpty() && System.nanoTime() < until) Thread.sleep(20)
            assertEquals(1, drafts().size)
        } finally {
            connection.changing.unlock()
        }
        round.join(20_000)
        assertEquals(1, copy()!!.rev)
    }

    @Test
    fun `a password turned down as a copy's file goes up isn't tried again, while the account's own connection still works`() {
        val drafts = ImapDrafts(connection, store, acct)
        val mail = org.liberationdata.mail.gmail.Outgoing.written(
            org.liberationdata.mail.gmail.OutgoingMessage(
                from = Address(email, null), to = emptyList(), subject = "Plans", text = "v1", html = "<p>v1</p>", messageId = "<d-1@example.org>", draft = true,
                files = java.nio.file.Files.write(dir.resolve("a.txt"), "a".toByteArray()).let { listOf(org.liberationdata.mail.gmail.OutgoingFile("a.txt", "text/plain", null, 1, "ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb", it)) },
            ),
        )
        fun create() = drafts.create(org.liberationdata.mail.drafts.CopyMessage(mail, null), "<d-1@example.org>")
        user.password = "another"
        assertFailsWith<org.liberationdata.mail.drafts.DraftSignInRefused> { create() }
        // Taken by the server now, had it been asked: servers lock accounts that keep failing.
        user.password = password
        assertFailsWith<org.liberationdata.mail.drafts.DraftSignInRefused> { create() }
        assertEquals(0, drafts().size)
    }

    @Test
    fun `a copy with a file whose connection can't be made is told from one cut off`() {
        // The account's own is connected; the upload's can't be.
        fakeServer({ _, tag, say -> say("$tag NO") }) { port ->
            var reached = true
            ImapConnection(settings.copy(imapPort = port), { if (reached) password else throw ImapSignInException("away", refused = false) }).use { c ->
                c.store()
                reached = false
                filing()
                val mail = org.liberationdata.mail.gmail.Outgoing.written(org.liberationdata.mail.gmail.OutgoingMessage(from = Address(email, null), to = emptyList(), subject = "Plans", text = "v1", html = "<p>v1</p>", draft = true, files = store.outgoing(listOf("plan.pdf")).map { org.liberationdata.mail.gmail.OutgoingFile(it.name, it.type, null, it.size, it.sha256, dir.resolve(it.id)) }))
                assertFailsWith<java.net.ConnectException> { ImapDrafts(c, store, acct).create(org.liberationdata.mail.drafts.CopyMessage(mail, null), "<d-1@example.org>") }
            }
        }
    }

    /** [block], given the port of a made-up server that answers OK to all but an APPEND, before its bytes are asked for: [append]'s, given its connection and tag. */
    private fun fakeServer(append: (java.net.Socket, String, (String) -> Unit) -> Unit, block: (Int) -> Unit) = java.net.ServerSocket(0).use { socket ->
        Thread {
            while (true) {
                val c = runCatching { socket.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        val input = c.getInputStream().bufferedReader(Charsets.US_ASCII)
                        fun say(line: String) { c.getOutputStream().write("$line\r\n".toByteArray()); c.getOutputStream().flush() }
                        say("* OK fake")
                        while (true) {
                            val (tag, command) = (input.readLine() ?: break).split(' ').let { it[0] to it.getOrElse(1) { "" }.uppercase() }
                            if (command == "CAPABILITY") say("* CAPABILITY IMAP4rev1 UIDPLUS")
                            if (command == "EXAMINE") { say("* 0 EXISTS"); say("* OK [UIDVALIDITY 1] UIDs valid") }
                            if (command == "APPEND") append(c, tag, ::say) else { onCommand(c); say("$tag OK") }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
        block(socket.localPort)
    }

    /** Told of each other command [fakeServer] is given, and on which connection. */
    private var onCommand: (java.net.Socket) -> Unit = {}

    @Test
    fun `the server drops the account's other connections while a copy's file goes up, and new mail doesn't wait for it`() {
        filing()
        val connections = java.util.concurrent.ConcurrentHashMap.newKeySet<java.net.Socket>()
        onCommand = { connections += it }
        val sending = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        fakeServer({ c, _, say ->
            say("+ go on")
            for (other in connections) if (other !== c) other.close()
            sending.countDown()
            // The rest of it is minutes away.
            done.await()
            c.close()
        }) { port ->
            ImapConnection(settings.copy(imapPort = port), { password }).use { c ->
                val up = DraftUploader(
                    acct, store, ImapDrafts(c, store, acct, log = { logged += it }), log = { logged += it }, quietMillis = 0, maxWaitMillis = 0,
                    filesOf = { ids -> store.outgoing(ids).map { org.liberationdata.mail.gmail.OutgoingFile(it.name, it.type, null, it.size, it.sha256, dir.resolve(it.id)) } },
                )
                saveWithFile(1)
                val round = Thread { up.round() }.apply { isDaemon = true; start() }
                try {
                    assertTrue(sending.await(20, java.util.concurrent.TimeUnit.SECONDS))
                    // As the sync's next round.
                    java.util.concurrent.CompletableFuture.supplyAsync { c.folder("INBOX") { it.messageCount } }.get(10, java.util.concurrent.TimeUnit.SECONDS)
                } finally {
                    done.countDown()
                    round.join(20_000)
                }
            }
        }
    }

    /** More than the system takes in for a server that reads nothing of it. */
    private val big = 12_000_000

    /** Puts a message of [big] bytes in Drafts, over [c]'s connection for uploads or the account's own. */
    private fun putBig(c: ImapConnection, upload: Boolean) {
        val m = MimeMessage(session).apply {
            setFrom(InternetAddress(email))
            setText("The same line again.\r\n".repeat(big / 22))
            saveChanges()
        }
        val put = { f: org.eclipse.angus.mail.imap.IMAPFolder -> f.appendMessages(arrayOf(m)) }
        if (upload) c.upload("Drafts", block = put) else c.folder("Drafts", put)
    }

    @Test
    fun `a line that dies as a copy is written is given up in the time an answer has, and the account goes on (#146)`() {
        val over = java.util.concurrent.CountDownLatch(1)
        // It asks for the message, and then reads nothing: no reset, as when the network is gone.
        fakeServer({ _, _, say -> say("+ go on"); over.await() }) { port ->
            try {
                for (upload in listOf(true, false)) ImapConnection(settings.copy(imapPort = port), { password }, readTimeoutMillis = 3_000).use { c ->
                    val put = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { putBig(c, upload) } }
                    val e = put.get(15, java.util.concurrent.TimeUnit.SECONDS).exceptionOrNull()
                    assertTrue(e is jakarta.mail.MessagingException, "$e")
                    // As the sync's next round.
                    assertEquals(0, java.util.concurrent.CompletableFuture.supplyAsync { c.folder("INBOX") { it.messageCount } }.get(10, java.util.concurrent.TimeUnit.SECONDS))
                }
            } finally {
                over.countDown()
            }
        }
        // One thread watches the writes of every connection, and never keeps the service from ending.
        assertEquals(listOf(true), Thread.getAllStackTraces().keys.filter { it.name == "imap write limit" }.map { it.isDaemon })
    }

    @Test
    fun `a copy that goes up slowly isn't cut off, however long all of it takes (#146)`() {
        fakeServer({ c, tag, say ->
            say("+ go on")
            val buf = ByteArray(200_000)
            var left = big
            while (left > 0) {
                val n = c.getInputStream().readNBytes(buf, 0, minOf(buf.size, left))
                if (n == 0) break
                left -= n
                // What the system holds for it takes seconds to read once all is written: no answer meanwhile would be the read timeout's.
                say("* OK reading")
                Thread.sleep(100)
            }
            // The end of it and its headers are a little more.
            c.soTimeout = 300
            runCatching { while (c.getInputStream().read(buf) >= 0) Unit }
            c.soTimeout = 0
            say("$tag OK")
        }) { port ->
            ImapConnection(settings.copy(imapPort = port), { password }, readTimeoutMillis = 3_000).use { c ->
                val from = System.nanoTime()
                putBig(c, upload = true)
                assertTrue(System.nanoTime() - from > 3_000_000_000, "slower than the limit for one write")
            }
        }
    }

    @Test
    fun `a new version whose line dies as its file goes up isn't sent again at once, and is one draft in the end (#146)`() {
        val back = java.util.concurrent.CountDownLatch(1)
        ImapProxy(green.imap.port).use { proxy ->
            ImapConnection(settings.copy(imapPort = proxy.port), { password }, readTimeoutMillis = 5_000).use { c ->
                var now = 1_000_000L
                val up = DraftUploader(
                    acct, store, ImapDrafts(c, store, acct, log = { logged += it }), log = { logged += it }, quietMillis = 0, maxWaitMillis = 0, clock = { now },
                    filesOf = { ids -> store.outgoing(ids).map { org.liberationdata.mail.gmail.OutgoingFile(it.name, it.type, null, it.size, it.sha256, dir.resolve(it.id)) } },
                )
                fun round() = java.util.concurrent.CompletableFuture.runAsync { up.round() }.get(40, java.util.concurrent.TimeUnit.SECONDS)
                save(1)
                round()
                filing(size = 9_000_000)
                saveWithFile(2)
                val sent = java.util.concurrent.atomic.AtomicInteger()
                proxy.onAppend = { sent.incrementAndGet() }
                proxy.stallsAppend = back
                try {
                    round()
                } finally {
                    back.countDown()
                }
                assertNotNull(copy()!!.making, "$logged")
                assertNull(up.keptHere(store.draft(id)!!))
                // What was on its way comes after all: never the whole of it.
                val until = System.nanoTime() + 20_000_000_000
                while (!proxy.appending!!.isClosed && System.nanoTime() < until) Thread.sleep(20)
                assertEquals(1, copy()!!.rev)
                assertEquals(1, drafts().size)
                now += 9 * 60_000
                round()
                assertEquals(1, sent.get(), "$logged")
                now += 60_000
                round()
                assertEquals(2, sent.get(), "$logged")
                assertEquals(2, copy()!!.rev)
                assertNull(copy()!!.making)
                assertTrue(fileThere().contentEquals(java.nio.file.Files.readAllBytes(dir.resolve("plan.pdf"))))
            }
        }
    }

    /** A relay before GreenMail, and an uploader through it, its draft's first copy made; [then], given how to keep the draft again. */
    private fun losing(files: Boolean, lacking: Set<String> = emptySet(), then: (ImapProxy, DraftUploader, (Long) -> Unit) -> Unit) {
        filing()
        ImapProxy(green.imap.port).use { proxy ->
            ImapConnection(settings.copy(imapPort = proxy.port), { password }).use { c ->
                val up = DraftUploader(
                    acct, store, ImapDrafts(c, store, acct, log = { logged += it }, lacking = lacking), log = { logged += it }, quietMillis = 0, maxWaitMillis = 0,
                    retryMillis = listOf(0), checkEveryMillis = 0,
                    filesOf = { ids -> store.outgoing(ids).map { org.liberationdata.mail.gmail.OutgoingFile(it.name, it.type, null, it.size, it.sha256, dir.resolve(it.id)) } },
                )
                val keep = { rev: Long -> if (files) saveWithFile(rev) else save(rev); Unit }
                keep(1)
                up.round()
                assertEquals(1, drafts().size)
                then(proxy, up, keep)
            }
        }
        store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftCopy OR n:DraftTombstone DETACH DELETE n")
        for (name in listOf("Drafts", "Sent")) folder(name).deleteAllMessages()
        sync()
    }

    private fun listed() = store.threads(acct, Place.DRAFTS, 10, null).size

    @Test
    fun `a new version whose answer was lost is one draft in the end, whichever answer it was (#388)`() {
        for (files in listOf(false, true)) for (lacking in listOf(emptySet(), setOf("UIDPLUS"))) for (what in listOf("APPEND", "STORE", "EXPUNGE")) losing(files, lacking) { proxy, up, keep ->
            proxy.losesAnswerTo = what
            keep(2)
            up.round()
            assertNull(proxy.losesAnswerTo, "$what wasn't sent")
            assertNotNull(copy()!!.making, "$what, files: $files")
            // Seen by a sync before it is settled.
            sync()
            val messageId = copy()!!.messageId
            up.round(all = true)
            val told = "$what, files: $files, lacking: $lacking, $logged"
            assertEquals(1, drafts().size, told)
            assertEquals(2, copy()!!.rev, told)
            assertNull(copy()!!.making, told)
            assertEquals(messageId, copy()!!.messageId, told)
            // Nor is one left marked deleted: without UIDPLUS, none after it could be expunged either.
            assertEquals(1, folder("Drafts").messages.size, told)
            sync()
            assertEquals(0, listed(), told)
        }
    }

    @Test
    fun `words put back as the older version had them, the newer one's lost answer looked for since - the copy says them again (#388)`() = losing(files = true) { proxy, up, _ ->
        proxy.losesAnswerTo = "EXPUNGE"
        saveWithFile(2, "Other words")
        up.round()
        saveWithFile(3, "Draft 1")
        up.round(all = true)
        fun words(p: jakarta.mail.Part): String = when (val c = p.content) {
            is jakarta.mail.Multipart -> (0 until c.count).joinToString { words(c.getBodyPart(it)) }
            else -> c.toString()
        }
        val there = words(MimeMessage(session, java.io.ByteArrayInputStream(java.io.ByteArrayOutputStream().also { drafts().single().mimeMessage.writeTo(it) }.toByteArray())))
        assertTrue("Draft 1" in there && "Other words" !in there, there)
        assertEquals(3, copy()!!.rev)
    }

    @Test
    fun `a draft taken from another app is as it was opened, a new version's answer lost - also one with no Message-ID, or taken before that was noted (#388)`() {
        for (messageId in listOf("<phone-1@example.com>", null)) for (noted in listOf(true, false)) for (what in listOf("APPEND", "EXPUNGE")) losing(files = false) { proxy, up, _ ->
            val told = "$what, $messageId, noted: $noted"
            elsewhere("From the phone", messageId ?: "<none@example.com>", without = messageId == null)
            sync()
            val phone = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single().also { store.readForTest(it, acct) }
            val other = "d0000000-0000-4000-8000-000000000002"
            fun edit(rev: Long) = store.saveDraftIfNewer(DraftNode(id = other, rev = rev, account = acct, kind = "new", route = "new", to = "tess@example.com", subject = "Edited $rev", html = "<p>edited</p>", open = true, modifiedAt = 0, adopt = phone.id))
            proxy.losesAnswerTo = what
            edit(1)
            up.round(all = true)
            assertNotNull(copy(other)!!.making, told)
            if (!noted) store.execForTest("MATCH (d:Draft {id: '$other'}) SET d.adopted = NULL")
            // A draft taken before that was noted is told from Mail's own by its Message-ID, so one with none can't be.
            if (noted || messageId != null) assertTrue(up.asOpened(other, phone.id, phone.messageId).same, told)
            up.round(all = true)
            assertEquals(setOf("Plans", "Edited 1"), drafts().map { it.mimeMessage.subject }.toSet(), told)
            assertEquals(2, drafts().size, told)
        }
    }

    @Test
    fun `a new version whose answer was lost goes with its draft, discarded before it was looked for (#388)`() {
        for (files in listOf(false, true)) losing(files) { proxy, up, keep ->
            proxy.losesAnswerTo = "APPEND"
            keep(2)
            up.round()
            assertEquals(2, drafts().size)
            store.removeDraft(id, DraftTombstoneNode.DISCARDED)
            up.round(all = true)
            assertEquals(0, drafts().size)
            assertNull(copy())
        }
    }

    @Test
    fun `a new version whose answer was lost goes, and another app's edit of the draft with its Message-ID stays (#388)`() = losing(files = false) { proxy, up, keep ->
        val before = copy()!!
        proxy.losesAnswerTo = "APPEND"
        keep(2)
        up.round()
        elsewhere("From the phone", before.messageId!!)
        expunge(ImapFolders.parse(before.serverId!!)!!.third)
        up.round(all = true)
        assertEquals(setOf("From the phone", "Plans"), drafts().map { it.mimeMessage.subject }.toSet())
        assertEquals(2, drafts().size)
        assertNotEquals(before.messageId, copy()!!.messageId)
        sync()
        assertEquals(1, listed())
    }

    @Test
    fun `the older version sent by another app before the newer one's lost answer is looked for - known as sent (#388)`() = losing(files = false) { proxy, up, keep ->
        val before = copy()!!
        proxy.losesAnswerTo = "APPEND"
        keep(2)
        up.round()
        folder("Sent").appendMessage(MimeMessage(session, java.io.ByteArrayInputStream("Message-ID: ${before.messageId}\r\nSubject: Plans\r\n\r\nHi\r\n".toByteArray())), Flags(Flags.Flag.SEEN), Date())
        expunge(ImapFolders.parse(before.serverId!!)!!.third)
        up.round(all = true)
        // What was written here since is kept, as a draft of its own: one there, not carrying what was sent.
        assertEquals(1, drafts().size)
        assertNotEquals(before.messageId, copy()!!.messageId)
        assertEquals(2, copy()!!.rev)
    }

    @Test
    fun `signed out of as a new version with a file goes up, one draft is left there (#388)`() = listOf(emptySet(), setOf("UIDPLUS")).forEach { lacking ->
        store.execForTest("MATCH (n) WHERE n:Draft OR n:DraftCopy DETACH DELETE n")
        folder("Drafts").deleteAllMessages()
        val up = filing()
        saveWithFile(1)
        up.round()
        val signedOut = java.util.concurrent.CountDownLatch(1)
        ImapProxy(green.imap.port).use { proxy ->
            val going = ImapConnection(settings.copy(imapPort = proxy.port), { password })
            val server = ImapDrafts(going, store, acct, lacking = lacking)
            val m = org.liberationdata.mail.gmail.Outgoing.written(
                org.liberationdata.mail.gmail.OutgoingMessage(
                    from = Address(email, null), to = emptyList(), subject = "Plans, again", text = "v2", html = "<p>v2</p>", messageId = copy()!!.messageId, draft = true,
                    files = store.outgoing(listOf("plan.pdf")).map { org.liberationdata.mail.gmail.OutgoingFile(it.name, it.type, null, it.size, it.sha256, dir.resolve(it.id)) },
                ),
            )
            proxy.onAppend = { going.end(); signedOut.countDown() }
            server.replace(copy()!!.let { org.liberationdata.mail.drafts.CopyHandle(it.serverId, null, it.messageId!!) }, org.liberationdata.mail.drafts.CopyMessage(m, null))
            assertEquals(0, signedOut.count)
        }
        assertEquals(1, drafts().size)
        assertEquals("Plans, again", drafts().single().mimeMessage.subject)
    }

    @Test
    fun `signed out of as a new version without files goes over the account's own connection, one draft is left there (#388)`() = losing(files = false) { proxy, _, _ ->
        ImapConnection(settings.copy(imapPort = proxy.port), { password }).use { going ->
            val m = org.liberationdata.mail.gmail.Outgoing.written(
                org.liberationdata.mail.gmail.OutgoingMessage(from = Address(email, null), to = emptyList(), subject = "Plans, again", text = "v2", html = "<p>v2</p>", messageId = copy()!!.messageId, draft = true),
            )
            val signOut = Thread { going.end() }.apply { isDaemon = true }
            // The sign-out waits for the APPEND before the server has it, so it is next when that is answered.
            proxy.onAppend = {
                signOut.start()
                val until = System.nanoTime() + 20_000_000_000
                while (signOut.state != Thread.State.BLOCKED && System.nanoTime() < until) Thread.sleep(5)
            }
            ImapDrafts(going, store, acct).replace(copy()!!.let { org.liberationdata.mail.drafts.CopyHandle(it.serverId, null, it.messageId!!) }, org.liberationdata.mail.drafts.CopyMessage(m, null))
            signOut.join(20_000)
            assertTrue(!signOut.isAlive && going.ended)
        }
        assertEquals(listOf("Plans, again"), drafts().map { it.mimeMessage.subject })
    }

    @Test
    fun `signed out of as the folder is opened for a new version, one draft is left there, whichever comes first (#388)`() = losing(files = false) { proxy, _, _ ->
        repeat(20) { n ->
            ImapConnection(settings.copy(imapPort = proxy.port), { password }).use { going ->
                val m = org.liberationdata.mail.gmail.Outgoing.written(
                    org.liberationdata.mail.gmail.OutgoingMessage(from = Address(email, null), to = emptyList(), subject = "Plans $n", text = "v2", html = "<p>v2</p>", messageId = copy()!!.messageId, draft = true),
                )
                val signOut = Thread { going.end() }.apply { isDaemon = true }
                proxy.onSelect = {
                    proxy.onSelect = {}
                    signOut.start()
                    val until = System.nanoTime() + 20_000_000_000
                    while (signOut.state != Thread.State.BLOCKED && System.nanoTime() < until) Thread.sleep(5)
                }
                val there = drafts().single()
                val h = org.liberationdata.mail.drafts.CopyHandle(ImapFolders.providerId(org.liberationdata.mail.store.FolderRole.DRAFTS, folder("Drafts").uidValidity, there.uid), null, copy()!!.messageId!!)
                // Signed out first, nothing is sent: the older one stays.
                val put = runCatching { ImapDrafts(going, store, acct).replace(h, org.liberationdata.mail.drafts.CopyMessage(m, null)) }
                signOut.join(20_000)
                assertTrue(!signOut.isAlive && going.ended)
                assertEquals(listOf(if (put.isSuccess) "Plans $n" else there.mimeMessage.subject), drafts().map { it.mimeMessage.subject }, "${put.exceptionOrNull()}")
            }
        }
    }

    @Test
    fun `a copy its server says is too big is said to be on this computer only, and not sent again`() {
        filing()
        var appends = 0
        fakeServer({ _, tag, say -> appends++; say("$tag NO [TOOBIG] Not this one") }) { port ->
            ImapConnection(settings.copy(imapPort = port), { password }).use { c ->
                val up = DraftUploader(
                    acct, store, ImapDrafts(c, store, acct, log = { logged += it }), log = { logged += it }, quietMillis = 0, maxWaitMillis = 0,
                    filesOf = { ids -> store.outgoing(ids).map { org.liberationdata.mail.gmail.OutgoingFile(it.name, it.type, null, it.size, it.sha256, dir.resolve(it.id)) } },
                )
                saveWithFile(1)
                repeat(3) { up.round(all = true) }
                assertEquals(1, appends, "$logged")
                assertTrue(up.keptHere(store.draft(id)!!)!!.startsWith("Kept on this computer only: too large for "))
                assertNull(copy()!!.messageId)
            }
        }
    }

    @Test
    fun `only an answer about the message's size says it is too large`() {
        for (said in listOf("NO [TOOBIG] Message exceeds the limit", "A3 NO Message too large", "A3 NO [LIMIT] maximum message size exceeded", "NO APPENDLIMIT exceeded")) assertTrue(ImapDrafts.saysTooLarge(said), said)
        for (said in listOf("NO [OVERQUOTA] Mailbox is too large", "NO [TRYCREATE] No such mailbox", "NO Internal error")) assertTrue(!ImapDrafts.saysTooLarge(said), said)
    }
}
