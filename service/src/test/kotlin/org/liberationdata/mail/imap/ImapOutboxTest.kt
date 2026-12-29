package org.liberationdata.mail.imap

import org.liberationdata.mail.aside
import org.liberationdata.mail.store.FolderRole
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.AccountRun
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.KeyringNotOpenException
import org.liberationdata.mail.accounts.KeyringState
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.Secrets
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.gmail.Look
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Headers
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.conversationOf
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Sending from an IMAP account over SMTP, and the copy in Sent, against GreenMail: never a real mail server. */
class ImapOutboxTest {
    private val green = GreenMail(
        arrayOf(
            ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort(),
            ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP).dynamicPort(),
        ),
    ).apply { start() }
    private val email = "ada@example.org"
    private val password = "made-up-app-password"
    private val user = green.setUser(email, email, password)
    private val dir = Files.createTempDirectory("imap-outbox-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account(email, "imap")
    private val settings = ImapSettings(
        Presets.OTHER, null, "127.0.0.1", green.imap.port, Security.NONE, "127.0.0.1", green.smtp.port, Security.NONE, email,
    )
    private val connections = mutableListOf<ImapConnection>()
    private val session = Session.getInstance(Properties())
    private val hosts get() = green.managers.imapHostManager
    private val logged = mutableListOf<String>()
    private var syncAsked = 0
    /** The keyring of each Accounts made, as it would make one itself ([Keyring.of]): stopped looking after each test (#731). */
    private val keyrings = java.util.concurrent.CopyOnWriteArrayList<org.liberationdata.mail.accounts.Keyring>()

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        // Nothing may still use the store as it closes and its folder goes (#310): the copies on their way to Sent, each
        // on an outbox's thread of its own that a send or a round waits for only so long, are waited for to their end.
        val until = System.currentTimeMillis() + 60_000
        for (t in Thread.getAllStackTraces().keys.filter { it.name.startsWith("sent cop") }) t.join(maxOf(1, until - System.currentTimeMillis()))
        assertEquals(emptyList(), Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith("sent cop") }.map { it.name }, "copies still on their way to Sent")
        connections.forEach { it.close() }
        keyrings.forEach { it.close() }
        green.stop()
        store.close()
        // SQLite removes these as the store's last connection closes: one still there, something held a connection.
        assertEquals(listOf("mail.db"), Files.list(dir).use { all -> all.map { it.fileName.toString() }.filter { it.startsWith("mail.db") }.sorted().toList() })
        dir.deleteRecursively()
        assertFalse(Files.exists(dir))
    }

    private fun connection(s: ImapSettings = settings, pw: String = password) = ImapConnection(s, { pw }).also { connections += it }

    /**
     * The accounts, on this store, sending through the API's outbox. Their sends are given all the time they need: these
     * tests aren't about how long a send may take (OnceOutboxTest's and GraphOutboxTest's are), and on a loaded machine
     * the test's own SMTP server is slow to take a message, which a send then took for a server too slow (#310).
     */
    private fun accounts(secrets: Secrets = MemorySecrets()) = Accounts(
        store, org.liberationdata.mail.accounts.Keyring.of(secrets).also { keyrings += it }, AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        sendWithin = Duration.ofMinutes(10), startWithin = Duration.ofMinutes(10),
    )

    private fun outbox(
        c: ImapConnection = connection(),
        checks: List<Duration> = listOf(Duration.ofMillis(50)),
        name: String? = "Ada Lovelace",
        step: Duration = Duration.ofSeconds(15),
    ) = ImapOutbox(c, store, acct, stepTimeout = step, nameFor = { name }, log = { logged += it }, syncSoon = { syncAsked++ }, sentChecks = checks)

    private fun folder(name: String) = if (name == "INBOX") hosts.getInbox(user) else (hosts.getFolder(user, name) ?: hosts.createMailbox(user, name))

    /** The messages in Sent on the server, not marked \Deleted. */
    private fun sent() = folder("Sent").messages.filter { !it.isSet(Flags.Flag.DELETED) }

    private fun received(): List<MimeMessage> = green.managers.userManager.getUser("tess@example.com")?.let { hosts.getInbox(it).messages.map { m -> m.mimeMessage } }.orEmpty()

    /** Lunch from Tess in the Inbox, synced: a message to reply to. */
    private fun lunch(): String {
        folder("Sent")
        val m = MimeMessage(session).apply {
            setFrom(InternetAddress("Tess <tess@example.com>"))
            setRecipients(Message.RecipientType.TO, email)
            subject = "Lunch"
            sentDate = Date(1_700_000_000_000)
            setText("Lunch on Friday?")
            saveChanges()
            setHeader("Message-ID", "<lunch@example.com>")
            setHeader("References", "<plans@example.com>")
        }
        folder("INBOX").appendMessage(m, Flags(), Date(1_700_000_000_000))
        ImapSync(connection(), store, email, log = {}).run()
        return store.threads(acct, Place.INBOX, 10, null).single().let { store.messagesOf(listOf(it.id)).single().id }
    }

    private fun reply(to: String, sendId: String = "send-id-0123456789") =
        SendRequest(to = "Tess <tess@example.com>", cc = "bob@example.com", subject = "Re: Lunch", text = "Friday works.", html = "<p>Friday works.</p>", inReplyTo = to, sendId = sendId)

    @Test
    fun `a reply goes over SMTP with the name, its threading headers and both bodies, and once into Sent and the store`() {
        val answered = lunch()
        val out = outbox()
        val id = out.send(acct, reply(answered))

        val got = received().single()
        assertEquals(listOf("\"Ada Lovelace\" <ada@example.org>"), got.getHeader("From").toList())
        assertEquals("<lunch@example.com>", got.getHeader("In-Reply-To").single())
        assertEquals(listOf("<plans@example.com>", "<lunch@example.com>"), got.getHeader("References").single().split(Regex("\\s+")).filter { it.isNotBlank() })
        assertEquals(Outgoing.messageIdFor("send-id-0123456789", email), got.getHeader("Message-ID").single())
        // Kept as it was given, it needs no other.
        assertEquals(null, got.getHeader(Outgoing.SEND_ID))
        assertEquals("bob@example.com", (got.getRecipients(Message.RecipientType.CC).single() as InternetAddress).address)
        val parts = got.content as MimeMultipart
        assertEquals(listOf("text/plain", "text/html"), (0 until parts.count).map { parts.getBodyPart(it).contentType.substringBefore(';').lowercase() })
        // Cc'd too: the envelope goes to every address.
        assertEquals(1, green.managers.userManager.getUser("bob@example.com")?.let { hosts.getInbox(it).messages.size })

        // GreenMail files nothing in Sent itself: Mail's copy, once, read, the same message.
        val copy = sent().single()
        assertTrue(copy.isSet(Flags.Flag.SEEN))
        assertEquals(got.getHeader("Message-ID").single(), copy.mimeMessage.getHeader("Message-ID").single())
        assertEquals("Re: Lunch", copy.mimeMessage.subject)
        assertEquals(ImapFolders.providerId(FolderRole.SENT, folder("Sent").uidValidity, copy.uid), id)

        // In the store at once, in Sent and in the conversation of the message it answers.
        val inSent = store.threads(acct, Place.SENT, 10, null).single()
        assertEquals("Re: Lunch", inSent.subject)
        val inbox = store.threads(acct, Place.INBOX, 10, null).single()
        assertEquals(inbox.conversationOf, store.thread(inSent.id)!!.conversationOf)
        // The message answered is left as it was: nothing else marked.
        assertFalse(folder("INBOX").messages.single().isSet(Flags.Flag.ANSWERED))
        assertFalse(folder("INBOX").messages.single().isSet(Flags.Flag.SEEN))
        assertEquals(id, out.findSent(acct, "send-id-0123456789"))

        // The next sync agrees: still one copy, one thread in Sent.
        ImapSync(connection(), store, email, log = {}).run()
        assertEquals(1, sent().size)
        assertEquals(listOf(inSent.id), store.threads(acct, Place.SENT, 10, null).map { it.id })
    }

    @Test
    fun `from an alias, the message and its copy in Sent say so, and it is found by the account's own Message-ID (#275)`() {
        val out = outbox()
        val id = out.send(acct, reply(lunch()).copy(fromAddress = "shop@example.net"))
        val got = received().single()
        assertEquals(listOf("\"Ada Lovelace\" <shop@example.net>"), got.getHeader("From").toList())
        assertEquals(Outgoing.messageIdFor("send-id-0123456789", email), got.getHeader("Message-ID").single())
        assertEquals(listOf("\"Ada Lovelace\" <shop@example.net>"), sent().single().mimeMessage.getHeader("From").toList())
        assertEquals(id, out.findSent(acct, "send-id-0123456789"))
    }

    @Test
    fun `signed out of as the copy in Sent is read back, the copy is there and nothing of the account is stored again`() {
        val answered = lunch()
        val c = connection()
        var out = false
        store.arriving = { if (!out) { out = true; c.end(); store.removeAccount(acct) } }
        runCatching { outbox(c).send(acct, reply(answered)) }
        store.arriving = null
        assertTrue(out)
        assertEquals(1, received().size)
        assertEquals(1, sent().size)
        for (label in listOf("Account", "Message", "Thread", "Label", "Send")) assertEquals(0, store.count("MATCH (n:$label) RETURN count(n)", emptyMap()), label)
    }

    /** Another device files the Inbox's message in [folder] (null: deletes it for good), and the sync sees it. */
    private fun fileElsewhere(folder: String?) {
        val m = folder("INBOX").messages.single()
        folder?.let { folder(it).appendMessage(MimeMessage(m.mimeMessage), Flags(), Date(1_700_000_000_000)) }
        folder("INBOX").setFlags(Flags(Flags.Flag.DELETED), true, m.uid, null, false)
        folder("INBOX").expunge()
        ImapSync(connection(), store, email, log = {}).run()
    }

    private fun draft(rev: Long, answers: String, id: String = draftId, account: String = acct) = store.saveDraftIfNewer(
        DraftNode(id = id, rev = rev, account = account, kind = "reply", route = "reply:t", inReplyTo = answers, to = "tess@example.com", subject = "Re: Lunch", html = "<p>Friday</p>", modifiedAt = 0),
    )
    private val draftId = "d0000000-0000-4000-8000-000000000001"

    /** The [n]th message Tess got answers Lunch, as it would have before Lunch was moved. */
    private fun assertAnswersLunch(n: Int = 0) {
        val got = received()[n]
        assertEquals("<lunch@example.com>", got.getHeader("In-Reply-To").single())
        assertEquals("<plans@example.com> <lunch@example.com>", got.getHeader("References").single().replace(Regex("\\s+"), " "))
    }

    @Test
    fun `a reply to a message whose Message-ID is outside ASCII names it as it is (#604)`() {
        folder("Sent")
        for (theirId in listOf("plan@exämple.org", "voilà@example.org")) {
            folder("INBOX").appendMessage(MimeMessage(Session.getInstance(Properties()), ("From: Tess <tess@example.com>\r\nTo: $email\r\nSubject: Plan $theirId\r\nMessage-ID: <$theirId>\r\n" +
                "MIME-Version: 1.0\r\nContent-Type: text/plain\r\n\r\nHi\r\n").byteInputStream()), Flags(), java.util.Date())
        }
        ImapSync(connection(), store, email, log = {}).run()
        for (m in store.messages(store.held(acct).map { it.id })) {
            val sendId = "send-id-" + m.id.hashCode().toUInt().toString().padStart(10, '0')
            outbox().send(acct, reply(m.id, sendId))
            val went = java.io.ByteArrayOutputStream().also(received().last()::writeTo).toString(Charsets.UTF_8)
            for (h in listOf("In-Reply-To", "References")) assertContains(went, "$h: <${m.subject!!.substringAfter("Plan ")}>\r\n")
        }
        ImapSync(connection(), store, email, log = {}).run()
        assertEquals(2, store.threads(acct, Place.INBOX, 10, null).size, "each in its conversation")
    }

    @Test
    fun `a reply to a message another device has filed since goes as that reply, in its conversation`() {
        for (folder in listOf("Archive", "Trash")) folder(folder)
        val answered = lunch()
        draft(1, answered)
        fileElsewhere("Archive")
        assertTrue(store.messages(listOf(answered)).isEmpty())
        outbox().send(acct, reply(answered).copy(draft = draftId))
        assertAnswersLunch()
        val inSent = store.threads(acct, Place.SENT, 10, null).single()
        assertEquals(store.thread(store.messages(store.copiesOf("lunch@example.com")).single().threadId)!!.conversationOf, store.thread(inSent.id)!!.conversationOf)
        // Changed since, and after Mail starts again: the draft still says what it answers.
        draft(2, answered)
        MailStore(dir.resolve("mail.db")).use { again ->
            ImapOutbox(connection(), again, acct, log = {}, sentChecks = listOf(Duration.ofMillis(50))).send(acct, reply(answered, "send-id-after-restart").copy(draft = draftId))
        }
        assertAnswersLunch(1)
    }

    @Test
    fun `a reply no draft was kept of, when its message was deleted for good, goes as that reply, and so does a draft kept after`() {
        val answered = lunch()
        fileElsewhere(null)
        val out = outbox()
        out.send(acct, reply(answered))
        assertAnswersLunch()
        draft(1, answered)
        // Discarded, and kept again by Undo.
        store.removeDraft(draftId, DraftTombstoneNode.DISCARDED, 1)
        draft(2, answered)
        MailStore(dir.resolve("mail.db")).use { again ->
            ImapOutbox(connection(), again, acct, log = {}, sentChecks = listOf(Duration.ofMillis(50))).send(acct, reply(answered, "send-id-after-restart").copy(draft = draftId))
            // Opened after a restart, its message long gone, then discarded and undone: the note comes back with it.
            again.removeDraft(draftId, DraftTombstoneNode.DISCARDED, 2)
            assertNull(again.draft(draftId))
            again.saveDraftIfNewer(DraftNode(id = draftId, rev = 3, account = acct, kind = "reply", route = "reply:t", inReplyTo = answered, modifiedAt = 0))
            assertEquals("lunch@example.com", again.draft(draftId)!!.answersMessageId)
        }
        assertAnswersLunch(1)
    }

    @Test
    fun `only a message this account held is answered, and the draft's own, never another now under its id`() {
        val answered = lunch()
        draft(1, answered)
        // Another message's reply, kept as the same draft: nothing of the first is said of it.
        val never = Ids.message(acct, "inbox.1.999")
        fileElsewhere(null)
        assertFailsWith<SendRefusedException> { outbox().send(acct, reply(never).copy(draft = draftId)) }
        draft(2, never)
        assertFailsWith<SendRefusedException> { outbox().send(acct, reply(never).copy(draft = draftId)) }
        // One the account of another address held.
        assertNull(store.answered(Ids.account("bob@example.com", "imap"), answered, null))
        assertTrue(received().isEmpty())

        draft(3, answered)
        // Its id given to another message (another folder chosen, of the same UIDVALIDITY).
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage(answered.substringAfter(":m:"), answered.substringAfter(":m:"), listOf("INBOX"), "s", 1000, 100, "text/plain", mapOf("from" to "Sam <sam@example.com>", "subject" to "Other", "message-id" to "<other@example.com>")))))
        outbox().send(acct, reply(answered).copy(draft = draftId))
        assertAnswersLunch()
        // Signed out: nothing of its mail is kept.
        store.removeAccount(acct)
        assertNull(store.answered(acct, answered, null))
    }

    /** [m] as its bytes, as whoever it went to has it. */
    private fun raw(m: MimeMessage) = java.io.ByteArrayOutputStream().also { m.writeTo(it) }.toString(Charsets.UTF_8)
    private fun inboxOf(address: String): List<MimeMessage> = green.managers.userManager.getUser(address)?.let { hosts.getInbox(it).messages.map { m -> m.mimeMessage } }.orEmpty()

    @Test
    fun `Bcc goes in the SMTP envelope alone, each person gets it, none sees who else it went to Bcc, and Sent keeps them (#254)`() {
        folder("Sent")
        val request = SendRequest(to = "tess@example.com", cc = "bob@example.com", bcc = "The Boss <boss@example.com>, ana@example.com", subject = "Plans", text = "Hi", html = "<p>Hi</p>", sendId = "send-id-with-bcc")
        outbox().send(acct, request)
        for (address in listOf("tess@example.com", "bob@example.com", "boss@example.com", "ana@example.com")) {
            val got = inboxOf(address).single()
            assertNull(got.getHeader("Bcc"), address)
            assertFalse(raw(got).contains("boss@example.com") || raw(got).contains("ana@example.com"), address)
            assertEquals("Plans", got.subject)
        }
        // The copy Mail puts in Sent is the person's own, and says whom it went to Bcc, as Apple Mail's does.
        val copy = sent().single().mimeMessage
        assertEquals(listOf("boss@example.com", "ana@example.com"), copy.getRecipients(Message.RecipientType.BCC).map { (it as InternetAddress).address })
        assertEquals(Outgoing.messageIdFor("send-id-with-bcc", email), copy.getHeader("Message-ID").single())
    }

    @Test
    fun `Bcc alone, with files, goes in the envelope, never in the bytes that go over SMTP (#254)`() {
        folder("Sent")
        val (a, one) = attach("plan.bin", 50_000)
        withFiles().send(acct, hello(a).copy(to = "", bcc = "boss@example.com"))
        val got = inboxOf("boss@example.com").single()
        assertNull(got.getHeader("Bcc"))
        assertNull(got.getHeader("To"))
        assertFalse(raw(got).contains("Bcc:"))
        assertEquals(listOf("plan.bin" to one.toList()), filesIn(got))
        val copy = sent().single().mimeMessage
        assertEquals(listOf("boss@example.com"), copy.getRecipients(Message.RecipientType.BCC).map { (it as InternetAddress).address })
        assertEquals(listOf("plan.bin" to one.toList()), filesIn(copy))
    }

    @Test
    fun `a server that files the sent message itself gets no second copy`() {
        folder("Sent")
        // As Zoho Mail does: the server puts what it took over SMTP in Sent, a moment later.
        val filer = Thread {
            val until = System.currentTimeMillis() + 10_000
            while (received().isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20)
            Thread.sleep(150)
            received().firstOrNull()?.let { folder("Sent").appendMessage(MimeMessage(it), Flags(Flags.Flag.SEEN), Date()) }
        }.apply { start() }
        val id = outbox(checks = List(10) { Duration.ofMillis(100) }).send(acct, SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-filed-by-server"))
        filer.join()
        assertEquals(1, sent().size)
        assertEquals(ImapFolders.providerId(FolderRole.SENT, folder("Sent").uidValidity, sent().single().uid), id)
        assertEquals(listOf("Hello"), store.threads(acct, Place.SENT, 10, null).map { it.subject })
    }

    @Test
    fun `a password the SMTP server turns down is said in words, and not tried again`() {
        folder("Sent")
        val out = outbox(connection(pw = "not-the-password"))
        val request = SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-refused-000")
        val e = assertFailsWith<SendRefusedException> { out.send(acct, request) }
        assertContains(e.message!!, "turned down Mail's username and password")
        assertContains(e.message!!, "nothing was sent")
        assertFalse("not-the-password" in e.message!!)
        // With the SMTP server gone, the next try is still the refusal: it never connected again.
        green.smtp.stopService()
        val again = assertFailsWith<SendRefusedException> { out.send(acct, request) }
        assertEquals(e.message, again.message)
        assertTrue(received().isEmpty())
        assertTrue(sent().isEmpty())
        assertFalse(logged.any { "not-the-password" in it })
    }

    @Test
    fun `an account whose SMTP password is turned down shows as send-refused, and signing in again clears it`() {
        folder("Sent")
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val request = ImapRequest(
            email = email, service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = green.imap.port, imapSecurity = Security.NONE,
            smtpHost = "127.0.0.1", smtpPort = green.smtp.port, smtpSecurity = Security.NONE,
        )
        try {
            accounts.addImap(request, password)
            // The password changed at the provider before any sync: SMTP is the first to turn it down.
            user.setPassword("changed-at-the-provider")
            val message = SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-send-refused")
            assertFailsWith<SendRefusedException> { accounts.run(acct)!!.outbox.send(acct, message) }
            assertEquals("send-refused", accounts.all().single().state)
            assertTrue(received().isEmpty())
            // Signed in to again with the new password: signed in, and the message goes.
            assertEquals("signed-in", accounts.addImap(request, "changed-at-the-provider").state)
            assertEquals("signed-in", accounts.all().single().state)
            accounts.run(acct)!!.outbox.send(acct, message.copy(sendId = "send-id-send-again"))
            assertEquals(1, received().size)
            assertFalse(logged.any { "changed-at-the-provider" in it })
        } finally {
            accounts.runs().forEach { it.stop() }
        }
    }

    @Test
    fun `a retry from an account whose IMAP password was turned down asks to sign in again, never saying nothing was sent of a try it knows nothing of`() {
        folder("Sent")
        val c = connection(pw = "not-the-password")
        assertFailsWith<ImapSignInException> { c.store() }
        assertTrue(c.refused)
        val inner = outbox(c)
        val once = OnceOutbox(inner, { a, r, _ -> Look(inner.findSent(a, r.sendId!!)) }, service = "the server")
        val request = SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-imap-refused")
        // An earlier try before a restart may have gone, and Sent can't be looked in.
        val lost = assertFailsWith<SendUncertainException> { once.send(acct, request.copy(sendId = "send-id-before-restart", retry = true)) }
        assertEquals("to look for it, Mail needs you to sign in to $email again in Settings › Accounts", lost.message)
        // Every try made here surely didn't go: its retry says so.
        for (retry in listOf(false, true)) {
            val e = assertFailsWith<SendRefusedException> { once.send(acct, request.copy(retry = retry)) }
            assertContains(e.message!!, "nothing was sent. Sign in to it again")
        }
        assertTrue(received().isEmpty())
    }

    @Test
    fun `iCloud's SMTP signs in with the whole address, and a copy that can't be kept still leaves the send done`() {
        // IMAP signs in with the address's own part (as Apple's help says), which this server turns down; SMTP with the whole address.
        val icloud = settings.copy(service = Presets.ICLOUD, username = "ada")
        val id = outbox(connection(icloud)).send(acct, SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-icloud-0000"))
        assertEquals(1, received().size)
        assertEquals(Outgoing.messageIdFor("send-id-icloud-0000", email), id)
        assertTrue(logged.any { "couldn't be kept in Sent" in it })
        assertTrue(syncAsked > 0)
    }

    @Test
    fun `a server that can't be reached sends nothing, says so, and the message can be sent again`() {
        val closed = ServerSocket(0).use { it.localPort }
        var tries = 0
        val inner = outbox(connection(settings.copy(smtpPort = closed)))
        val once = OnceOutbox(Outbox { a, r -> tries++; inner.send(a, r) }, { _, _, _ -> Look() }, service = "the server")
        val request = SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-unreachable")
        val e = assertFailsWith<NotSentException> { once.send(acct, request) }
        assertContains(e.message!!, "Nothing was sent")
        assertContains(e.message!!, "couldn't connect to 127.0.0.1 on port $closed")
        // Surely not sent: a retry is a new try, not an uncertain one.
        assertFailsWith<NotSentException> { once.send(acct, request.copy(retry = true)) }
        assertEquals(2, tries)
    }

    /**
     * A made-up SMTP server on this computer that takes the message and then, after its end, answers [afterData]
     * (null: closes the connection without a word, as a lost one would). Counts the messages handed over. With [auth],
     * it offers AUTH PLAIN and answers the sign-in with that (empty: closes the connection; "silent": says nothing). With
     * [utf8], it offers SMTPUTF8.
     */
    private fun smtpServer(afterData: String?, rcpt: String = "250 ok", auth: String? = null, size: String? = null, cutAfter: Int = Int.MAX_VALUE, utf8: Boolean = false): Pair<Int, java.util.concurrent.atomic.AtomicInteger> {
        val socket = ServerSocket(0)
        val handed = java.util.concurrent.atomic.AtomicInteger()
        Thread {
            socket.use { server ->
                while (true) {
                    val c = runCatching { server.accept() }.getOrNull() ?: break
                    c.use {
                        val input = c.getInputStream().bufferedReader(Charsets.UTF_8)
                        val out = c.getOutputStream().writer(Charsets.US_ASCII)
                        fun say(line: String) { out.write(line + "\r\n"); out.flush() }
                        say("220 fake ESMTP")
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.startsWith("MAIL")) senders += line
                            if (line.startsWith("RCPT")) askedFor += line.substringAfter('<').substringBeforeLast('>')
                            when {
                                line.startsWith("EHLO") -> { say("250-fake"); if (auth != null) say("250-AUTH PLAIN"); if (size != null) say("250-SIZE $size"); if (utf8) say("250-SMTPUTF8"); say("250 8BITMIME") }
                                line.startsWith("AUTH") && auth != null -> if (auth == "") break else if (auth != "silent") say(auth)
                                line.startsWith("DATA") -> {
                                    say("354 go ahead")
                                    var lines = 0
                                    while (input.readLine().let { it != null && it != "." } && ++lines < cutAfter) Unit
                                    if (lines >= cutAfter) { c.setSoLinger(true, 0); break }
                                    handed.incrementAndGet()
                                    if (afterData == null) break else say(afterData)
                                }
                                line.startsWith("RCPT") -> say(rcpt)
                                line.startsWith("QUIT") -> { say("221 bye"); break }
                                else -> say("250 ok")
                            }
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        closers += { socket.close() }
        return socket.localPort to handed
    }

    /** What the made-up servers heard of who a message is from. */
    private val senders = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** And of who it is to. */
    private val askedFor = java.util.concurrent.CopyOnWriteArrayList<String>()

    private val closers = mutableListOf<() -> Unit>()

    private val files by lazy { org.liberationdata.mail.store.OutgoingFiles(store, dir) }
    private fun withFiles(c: ImapConnection = connection()) =
        ImapOutbox(c, store, acct, nameFor = { "Ada" }, log = { logged += it }, sentChecks = listOf(Duration.ofMillis(50)), filesOf = files::forSending)
    private fun attach(name: String, size: Int) = kotlin.random.Random(size).nextBytes(size).let { files.keep(name, it.inputStream()).id to it }
    private fun hello(vararg ids: String) = SendRequest(to = "tess@example.com", subject = "Plans", text = "Hi", html = "<p>Hi</p>", sendId = "send-id-0123456789", attachments = ids.toList())
    private fun filesIn(m: MimeMessage) = (m.content as MimeMultipart).let { p -> (1 until p.count).map { i -> p.getBodyPart(i).let { it.fileName to it.inputStream.readAllBytes().toList() } } }

    @Test
    fun `files go over SMTP, and are on the copy in Sent`() {
        folder("Sent")
        val (a, one) = attach("Πρόγραμμα.bin", 300_000)
        val (b, two) = attach("empty.bin", 0)
        withFiles().send(acct, hello(a, b))
        val expected = listOf("Πρόγραμμα.bin" to one.toList(), "empty.bin" to two.toList())
        assertEquals(expected, filesIn(received().single()))
        assertEquals(expected, filesIn(sent().single().mimeMessage))
    }

    /**
     * [green]'s IMAP server through a line that stops at an APPEND (or another command, [at]) until [release], as a slow one is kept by a big message; [appending] says it has.
     * With [lost], each APPEND is counted there, and its connection lost.
     */
    private fun slowToAppend(appending: java.util.concurrent.CountDownLatch, release: java.util.concurrent.CountDownLatch, lost: java.util.concurrent.atomic.AtomicInteger? = null, at: String = " APPEND "): Int {
        val socket = ServerSocket(0)
        closers += { socket.close() }
        fun pump(from: java.net.Socket, to: java.net.Socket, held: Boolean) = Thread {
            runCatching {
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = from.getInputStream().read(buffer)
                    if (n < 0) break
                    if (held && at in String(buffer, 0, n, Charsets.ISO_8859_1)) {
                        appending.countDown()
                        if (lost != null) { lost.incrementAndGet(); break }
                        release.await()
                    }
                    to.getOutputStream().apply { write(buffer, 0, n); flush() }
                }
            }
            runCatching { from.close() }
            runCatching { to.close() }
        }.apply { isDaemon = true; start() }
        Thread {
            while (true) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                val server = java.net.Socket("127.0.0.1", green.imap.port)
                pump(client, server, held = true)
                pump(server, client, held = false)
            }
        }.apply { isDaemon = true; start() }
        return socket.localPort
    }

    @Test
    fun `while the copy of a message with files goes to Sent, the account's mail can be read and changed`() {
        folder("Sent")
        val appending = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val c = connection(settings.copy(imapPort = slowToAppend(appending, release)))
        val (a, one) = attach("a.bin", 300_000)
        val out = withFiles(c)
        val sending = aside { out.send(acct, hello(a)) }
        try {
            assertTrue(appending.await(20, java.util.concurrent.TimeUnit.SECONDS))
            // A change (ImapChanges) and the sync need the lock; a message opened, the connection.
            val changed = c.changing.tryLock(2, java.util.concurrent.TimeUnit.SECONDS)
            if (changed) c.changing.unlock()
            val read = runCatching { aside { c.folder("INBOX") { it.messageCount } }.get(5, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()
            assertEquals(true to 0, changed to read)
        } finally {
            release.countDown()
        }
        sending.get(30, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(listOf("a.bin" to one.toList()), filesIn(sent().single().mimeMessage))
    }

    @Test
    fun `the server drops the account's other connections while a copy with files goes to Sent, and new mail doesn't wait for it (#385)`() {
        folder("Sent")
        for (bye in listOf(false, true)) {
            val appending = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            ImapProxy(slowToAppend(appending, release)).use { proxy ->
                val c = connection(settings.copy(imapPort = proxy.port))
                val (a, one) = attach("a.bin", 300_000)
                val request = hello(a).copy(sendId = java.util.UUID.randomUUID().toString())
                val out = withFiles(c)
                val sending = aside { out.send(acct, request) }
                try {
                    assertTrue(appending.await(20, java.util.concurrent.TimeUnit.SECONDS))
                    c.store()
                    proxy.cut(bye, spare = proxy.appending)
                    // As the sync's next round.
                    val read = runCatching { aside { c.folder("INBOX") { it.messageCount } }.get(10, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()
                    assertEquals(0, read, "bye: $bye")
                } finally {
                    release.countDown()
                }
                sending.get(30, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(listOf("a.bin" to one.toList()), filesIn(sent().last().mimeMessage))
            }
        }
        assertEquals(2, sent().size)
    }

    /** A message from [acct] that went before Mail was stopped, its copy in Sent not made. */
    private fun unfiled(request: SendRequest): OnceOutbox.Outcomes {
        if (store.account(acct) == null) store.saveAccount(org.liberationdata.mail.store.AccountNode(id = acct, provider = "imap", email = email))
        OnceOutbox.Outcomes(store).taken(acct, request, filed = false)
        return OnceOutbox.Outcomes(store)
    }
    private fun eventually(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 20_000
        while (!done()) if (System.currentTimeMillis() > until) kotlin.test.fail(what) else Thread.sleep(20)
    }

    @Test
    fun `a copy left unmade of a message from an alias says so too, with the account's own Message-ID (#275)`() {
        folder("Sent")
        val request = hello().copy(fromAddress = "shop@example.net")
        val outcomes = unfiled(request)
        ImapOutbox(connection(), store, acct, nameFor = { "Ada Lovelace" }, log = { logged += it }, outcomes = outcomes).fileWaiting { false }
        val copy = sent().single().mimeMessage
        assertEquals(listOf("\"Ada Lovelace\" <shop@example.net>"), copy.getHeader("From").toList())
        assertEquals(Outgoing.messageIdFor(request.sendId!!, email), copy.getHeader("Message-ID").single())
        assertTrue(store.sendsToFile().isEmpty())
    }

    @Test
    fun `a copy with files left unmade doesn't hold up the sync that makes it, nor is made twice as the account is signed in to again`() {
        folder("Sent")
        val appending = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val (a, one) = attach("a.bin", 300_000)
        val outcomes = unfiled(hello(a))
        val port = slowToAppend(appending, release)
        fun outboxThen() = ImapOutbox(connection(settings.copy(imapPort = port)), store, acct, log = { logged += it }, outcomes = outcomes, filesOf = files::forSending)
        val before = outboxThen()
        try {
            // New mail asked for as the copy goes.
            val round = aside { before.fileWaiting { appending.count == 0L } }
            assertTrue(appending.await(20, java.util.concurrent.TimeUnit.SECONDS))
            round.get(5, java.util.concurrent.TimeUnit.SECONDS)
            before.fileWaiting { false }
            aside { outboxThen().fileWaiting { false } }.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            release.countDown()
        }
        eventually("its copy is made") { store.sendsToFile().isEmpty() }
        outboxThen().fileWaiting { false }
        assertEquals(listOf("a.bin" to one.toList()), filesIn(sent().single().mimeMessage))
    }

    @Test
    fun `a copy with files that can't be put in Sent isn't sent whole again after each round, and one without is tried each time`() {
        folder("Sent")
        val (a, _) = attach("a.bin", 300_000)
        for ((request, again, tries) in listOf(Triple(hello(a), Duration.ofMinutes(10), 1), Triple(hello(a), Duration.ZERO, 3), Triple(hello(), Duration.ofMinutes(10), 3))) {
            val lost = java.util.concurrent.atomic.AtomicInteger()
            val port = slowToAppend(java.util.concurrent.CountDownLatch(1), java.util.concurrent.CountDownLatch(0), lost)
            val out = ImapOutbox(connection(settings.copy(imapPort = port)), store, acct, log = { logged += it }, outcomes = unfiled(request), filesOf = files::forSending, copyAgain = again)
            repeat(3) { out.fileWaiting { false } }
            assertEquals(tries, lost.get())
            assertEquals(1, store.sendsToFile().size)
        }
        assertTrue(sent().isEmpty())
    }

    @Test
    fun `before signing out, a copy with files is tried whenever it was last (#571)`() {
        folder("Sent")
        val (a, _) = attach("a.bin", 300_000)
        val lost = java.util.concurrent.atomic.AtomicInteger()
        val port = slowToAppend(java.util.concurrent.CountDownLatch(1), java.util.concurrent.CountDownLatch(0), lost)
        val out = ImapOutbox(connection(settings.copy(imapPort = port)), store, acct, log = { logged += it }, outcomes = unfiled(hello(a)), filesOf = files::forSending)
        repeat(2) { out.fileWaiting { false } }
        out.fileBefore(60_000)
        assertEquals(2, lost.get())
        assertEquals(1, store.sendsToFile().size)
    }

    @Test
    fun `before signing out, a copy the sync is making is waited for, then those it left are made (#571)`() {
        folder("Sent")
        val appending = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val (a, _) = attach("a.bin", 300_000)
        for (n in 1..2) unfiled(hello(a).copy(sendId = "send-id-left-unmade-$n"))
        val out = ImapOutbox(connection(settings.copy(imapPort = slowToAppend(appending, release))), store, acct, log = { logged += it }, outcomes = OnceOutbox.Outcomes(store), filesOf = files::forSending)
        try {
            // Its round stops after the first, as new mail is asked for.
            out.fileWaiting { appending.count == 0L }
            assertTrue(appending.await(20, java.util.concurrent.TimeUnit.SECONDS))
            val before = aside { out.fileBefore(60_000) }
            Thread.sleep(200)
            assertFalse(before.isDone)
            release.countDown()
            before.get(60, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            release.countDown()
        }
        assertEquals(2, sent().size)
        assertTrue(store.sendsToFile().isEmpty())
    }

    @Test
    fun `before signing out, a copy left unmade doesn't wait for the one a send is making, which is made too should the send give up (#571)`() {
        folder("Sent")
        val outcomes = unfiled(hello().copy(sendId = "send-id-left-unmade-1"))
        // As a send still looking in Sent for the server's own copy has it.
        val going = hello().copy(sendId = "send-id-just-sent-01")
        outcomes.taken(acct, going, filed = false)
        val out = ImapOutbox(connection(), store, acct, log = { logged += it }, outcomes = outcomes)
        val before = aside { out.fileBefore(60_000) }
        eventually("the older copy wasn't made: $logged") { store.sendsToFile().map { it.sendId } == listOf(going.sendId) }
        assertEquals(1, sent().size)
        assertFalse(before.isDone)
        outcomes.stoppedFiling(acct, going)
        before.get(30, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(2, sent().size)
        assertTrue(store.sendsToFile().isEmpty())
    }

    @Test
    fun `before signing out, a server that doesn't answer is waited for no longer than said, and not asked again for each copy after (#571)`() {
        val socket = ServerSocket(0)
        closers += { socket.close() }
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val held = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
        Thread { while (true) { held += runCatching { socket.accept() }.getOrNull() ?: break; asked.incrementAndGet() } }.apply { isDaemon = true; start() }
        for (n in 1..3) unfiled(hello().copy(sendId = "send-id-left-unmade-$n"))
        val c = ImapConnection(settings.copy(imapPort = socket.localPort), { password }, readTimeoutMillis = 5_000).also { connections += it }
        val out = ImapOutbox(c, store, acct, log = { logged += it }, outcomes = OnceOutbox.Outcomes(store))
        out.fileBefore(500)
        // Still at the first: it wasn't waited for to its end.
        assertTrue(logged.isEmpty(), "$logged")
        out.finish(60_000)
        assertEquals(1, asked.get())
        assertEquals(3, store.sendsToFile().size)
    }

    @Test
    fun `a line that dies as a copy with files goes to Sent leaves the message sent, and the copy is made once after (#146)`() {
        folder("Sent")
        store.saveAccount(org.liberationdata.mail.store.AccountNode(id = acct, provider = "imap", email = email))
        val (a, one) = attach("a.bin", 9_000_000)
        val back = java.util.concurrent.CountDownLatch(1)
        ImapProxy(green.imap.port).use { proxy ->
            val c = ImapConnection(settings.copy(imapPort = proxy.port), { password }, readTimeoutMillis = 5_000).also { connections += it }
            val out = ImapOutbox(c, store, acct, log = { logged += it }, sentChecks = listOf(Duration.ofMillis(50)), outcomes = OnceOutbox.Outcomes(store), filesOf = files::forSending, copyAgain = Duration.ZERO)
            proxy.stallsAppend = back
            try {
                aside { out.send(acct, hello(a)) }.get(40, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(1, store.sendsToFile().size, "$logged")
            } finally {
                back.countDown()
            }
            // What was on its way comes after all: never the whole of it.
            eventually("the line is closed") { proxy.appending!!.isClosed }
            assertTrue(sent().isEmpty())
            repeat(2) {
                out.fileWaiting { false }
                eventually("its copy is made: $logged") { store.sendsToFile().isEmpty() }
            }
        }
        assertEquals(listOf("a.bin" to one.toList()), filesIn(sent().single().mimeMessage))
        assertEquals(1, received().size)
    }

    @Test
    fun `signed in to again as a copy with files goes to Sent, the account doesn't wait for it, and it is in Sent once`() {
        folder("Sent")
        val appending = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val request = ImapRequest(
            email = email, service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = slowToAppend(appending, release), imapSecurity = Security.NONE,
            smtpHost = "127.0.0.1", smtpPort = green.smtp.port, smtpSecurity = Security.NONE,
        )
        try {
            accounts.addImap(request, password)
            val a = accounts.outgoing.keep("a.bin", ByteArray(300_000).inputStream()).id
            val run = accounts.run(acct)!!
            val sending = aside { run.outbox.send(acct, hello(a)) }
            try {
                assertTrue(appending.await(40, java.util.concurrent.TimeUnit.SECONDS))
                aside { run.stop(wait = 500) }.get(10, java.util.concurrent.TimeUnit.SECONDS)
            } finally {
                release.countDown()
            }
            sending.get(30, java.util.concurrent.TimeUnit.SECONDS)
            accounts.addImap(request, password)
            accounts.run(acct)!!.run { engine.run(); afterSync!!.invoke { false } }
            assertEquals(1, sent().size)
            assertEquals(1, received().size)
            assertTrue(store.sendsToFile().isEmpty())
            assertEquals(listOf("Plans"), store.threads(acct, Place.SENT, 10, null).map { it.subject })
        } finally {
            accounts.runs().forEach { it.stop() }
        }
    }

    @Test
    fun `signed out of as the copy of a text message is on its way to Sent, the copy is made first`() {
        folder("Sent")
        val left = hello().copy(sendId = "send-id-left-unmade")
        for ((n, way) in listOf<(AccountRun) -> Unit>({ it.afterSync!!.invoke { it.stopped } }, { it.outbox.send(acct, hello()) }).withIndex()) {
            val looking = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val accounts = accounts()
            accounts.migrate(dir.resolve("no-token.json"))
            accounts.addImap(ImapRequest(
                email = email, service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = slowToAppend(looking, release, at = " SEARCH "), imapSecurity = Security.NONE,
                smtpHost = "127.0.0.1", smtpPort = green.smtp.port, smtpSecurity = Security.NONE,
            ), password)
            val run = accounts.run(acct)!!
            if (n == 0) unfiled(left)
            val filing = aside { way(run) }
            val signingOut = try {
                assertTrue(looking.await(20, java.util.concurrent.TimeUnit.SECONDS))
                // Looked for in Sent, and not yet put there.
                aside { accounts.remove(acct) }.also { Thread.sleep(500) }
            } finally {
                release.countDown()
            }
            assertTrue(signingOut.get(40, java.util.concurrent.TimeUnit.SECONDS))
            filing.get(20, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(n + 1, sent().size)
            assertTrue(store.threads(acct, Place.SENT, 10, null).isEmpty())
        }
    }

    @Test
    fun `a message over what the server takes isn't handed over, and one within it says its size`() {
        val (port, handed) = smtpServer("250 ok", auth = "235 ok", size = "200000")
        val out = withFiles(connection(settings.copy(smtpPort = port)))
        val limit = out.filesLimit(acct)!!
        assertTrue(limit in 90_000..146_000, "$limit")
        val (fits, _) = attach("fits.bin", limit.toInt())
        val (big, _) = attach("big.bin", 160_000)
        val e = assertFailsWith<SendRefusedException> { out.send(acct, hello(big)) }
        assertEquals("The message is 0.2 MB with its files, and 127.0.0.1 takes 0.2 MB at most, so nothing was sent. Remove a file, or send it another way.", e.message)
        assertEquals(0, handed.get())
        assertTrue(senders.isEmpty())
        folder("Sent")
        out.send(acct, hello(fits))
        assertEquals(1, handed.get())
        assertContains(senders.single(), Regex(" SIZE=1\\d{5}$"))
    }

    @Test
    fun `a server that says no limit, or doesn't answer, has none known`() {
        assertNull(withFiles(connection(settings.copy(smtpPort = smtpServer("250 ok").first))).filesLimit(acct))
        assertNull(withFiles(connection(settings.copy(smtpPort = smtpServer("250 ok", size = "0").first))).filesLimit(acct))
        assertNull(withFiles(connection(settings.copy(smtpPort = 1))).filesLimit(acct))
    }

    @Test
    fun `a file changed as it goes stops the message, and the server never takes it`() {
        val (a, _) = attach("a.bin", 300_000)
        val out = ImapOutbox(connection(), store, acct, log = { logged += it }, filesOf = { ids -> files.forSending(ids).map { it.copy(sha256 = "0".repeat(64)) } })
        assertContains(assertFailsWith<NotSentException> { out.send(acct, hello(a)) }.message!!, "“a.bin” isn't on this computer any more, or has changed")
        assertTrue(received().isEmpty())
    }

    @Test
    fun `cut off part way through the files, it surely didn't go, and after its end it may have`() {
        val (a, _) = attach("a.bin", 12_000_000)
        val cut = withFiles(connection(settings.copy(smtpPort = smtpServer("250 ok", auth = "235 ok", cutAfter = 1000).first)))
        assertContains(assertFailsWith<NotSentException> { cut.send(acct, hello(a)) }.message!!, "lost while the files were on their way")
        val lost = withFiles(connection(settings.copy(smtpPort = smtpServer(null, auth = "235 ok").first)))
        assertFailsWith<SendUncertainException> { lost.send(acct, hello(a)) }
        val full = withFiles(connection(settings.copy(smtpPort = smtpServer("552 too big", auth = "235 ok").first)))
        assertContains(assertFailsWith<SendRefusedException> { full.send(acct, hello(a)) }.message!!, "as too big (SMTP 552), so nothing was sent.")
    }

    @AfterTest
    fun closeServers() = closers.forEach { it() }

    @Test
    fun `a connection lost after the message was handed over is uncertain, and a retry never sends it again`() {
        folder("Sent")
        val (port, handed) = smtpServer(afterData = null)
        val inner = outbox(connection(settings.copy(smtpPort = port)))
        val once = OnceOutbox(inner, { a, r, _ -> Look(inner.findSent(a, r.sendId!!)) }, service = "the server")
        val request = SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-lost-answer")
        // The server may have taken it: never told as surely not sent.
        assertFailsWith<SendUncertainException> { once.send(acct, request) }
        assertFailsWith<SendUncertainException> { once.send(acct, request.copy(retry = true)) }
        assertEquals(1, handed.get())
    }

    @Test
    fun `a sign-in the SMTP server puts off for now sent nothing, and leaves the account signed in`() {
        val (port, handed) = smtpServer(afterData = "250 ok", auth = "454 4.7.0 Temporary authentication failure")
        val out = outbox(connection(settings.copy(smtpPort = port)))
        val request = SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-auth-later")
        val e = assertFailsWith<NotSentException> { out.send(acct, request) }
        assertContains(e.message!!, "SMTP 454")
        assertContains(e.message!!, "Nothing was sent")
        assertFalse("Temporary" in e.message!!)
        assertFalse(out.refused)
        // Tried again, it connects again: not held back as a refused password.
        assertFailsWith<NotSentException> { out.send(acct, request) }
        assertEquals(0, handed.get())
    }

    @Test
    fun `a connection lost or silent during the SMTP sign-in sent nothing, and doesn't call the password refused`() = listOf("", "silent").forEach { auth ->
        val (port, handed) = smtpServer(afterData = "250 ok", auth = auth)
        val out = outbox(connection(settings.copy(smtpPort = port)), step = Duration.ofMillis(500))
        val request = SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-auth-lost")
        val e = assertFailsWith<NotSentException> { out.send(acct, request) }
        assertEquals("Nothing was sent: 127.0.0.1 couldn't take Mail's sign-in just now. Try again in a moment.", e.message)
        assertFalse(out.refused)
        assertEquals(0, handed.get())
    }

    @Test
    fun `a sign-in the SMTP server turns down for good marks the password refused`() {
        val (port, handed) = smtpServer(afterData = "250 ok", auth = "535 5.7.8 Authentication credentials invalid")
        val out = outbox(connection(settings.copy(smtpPort = port)))
        val request = SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-auth-never")
        val e = assertFailsWith<SendRefusedException> { out.send(acct, request) }
        assertContains(e.message!!, "turned down Mail's username and password")
        assertTrue(out.refused)
        // A round soon, which tells the window the account can't send.
        assertEquals(1, syncAsked)
        assertEquals(0, handed.get())
    }

    @Test
    fun `a message the server turns down at its end sent nothing, and says so`() {
        val (port, handed) = smtpServer(afterData = "554 5.7.1 rejected: spam")
        val e = assertFailsWith<NotSentException> { outbox(connection(settings.copy(smtpPort = port))).send(acct, SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-turned-down")) }
        assertContains(e.message!!, "SMTP 554")
        // This message only: another may go (#628).
        assertTrue(e.turnedDown)
        assertFalse("spam" in e.message!!)
        assertEquals(1, handed.get())
    }

    @Test
    fun `an address the server turns down sent nothing, and is named`() {
        val (port, handed) = smtpServer(afterData = "250 ok", rcpt = "550 5.1.1 no such user")
        val e = assertFailsWith<SendRefusedException> { outbox(connection(settings.copy(smtpPort = port))).send(acct, SendRequest(to = "nobody@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-no-such-user")) }
        assertContains(e.message!!, "wouldn't send to nobody@example.com")
        assertEquals(0, handed.get())
    }

    @Test
    fun `an address with letters outside ASCII goes as it was typed where the server takes them (#595)`() {
        val (port, handed) = smtpServer(afterData = "250 ok", utf8 = true)
        val out = outbox(connection(settings.copy(smtpPort = port)))
        out.send(acct, hello().copy(to = "田中 <田中@example.net>", cc = "zoë@example.org", bcc = "info@exämple.org, a..b@example.com"))
        assertEquals(listOf("田中@example.net", "zoë@example.org", "info@xn--exmple-cua.org", "a..b@example.com"), askedFor.toList())
        assertTrue(senders.single().endsWith(" SMTPUTF8"), senders.single())
        // One with none is as it was: SMTPUTF8 asked for needlessly could be turned down further on.
        out.send(acct, hello().copy(to = "Zoë <zoe@example.org>", subject = "Grüße", sendId = "send-id-1111111111"))
        assertEquals("zoe@example.org", askedFor.last())
        assertFalse("SMTPUTF8" in senders.last(), senders.last())
        assertEquals(2, handed.get())
    }

    @Test
    fun `a domain with letters outside ASCII goes as DNS has it, which any server takes, and Sent has it as typed (#595)`() {
        val out = outbox()
        folder("Sent")
        out.send(acct, hello().copy(to = "Tess <tess@exämple.org>"))
        val got = green.managers.userManager.getUser("tess@xn--exmple-cua.org")!!.let { hosts.getInbox(it).messages.single().mimeMessage }
        assertContains(got.getHeader("To", null), "<tess@xn--exmple-cua.org>")
        assertContains(String(java.io.ByteArrayOutputStream().also { sent().single().mimeMessage.writeTo(it) }.toByteArray()), "<tess@exämple.org>")
        // Read back so too: a reply to all of it goes there again.
        assertEquals(listOf("tess@exämple.org"), store.threads(acct, Place.SENT, 10, null).single().let { store.messagesOf(listOf(it.id)) }.single().toEmails)
    }

    @Test
    fun `an account whose domain has letters outside ASCII sends as DNS has it, and finds what it sent (#595)`() {
        folder("Sent")
        val (port, _) = smtpServer(afterData = "250 ok")
        val own = Ids.account("ada@exämple.org", "imap")
        val out = ImapOutbox(connection(settings.copy(smtpPort = port)), store, own, log = {}, sentChecks = listOf(Duration.ofMillis(50)))
        val id = out.send(own, hello())
        assertEquals("MAIL FROM:<ada@xn--exmple-cua.org>", senders.single())
        assertEquals("<send-id-0123456789.mail@xn--exmple-cua.org>", sent().single().mimeMessage.getHeader("Message-ID").single())
        assertEquals(id, out.findSent(own, "send-id-0123456789"))
        // One DNS has no such form of is in its Message-IDs as it is, and found by that.
        val (takes, _) = smtpServer(afterData = "250 ok", utf8 = true)
        val other = Ids.account("ada@straße.example", "imap")
        val theirs = ImapOutbox(connection(settings.copy(smtpPort = takes)), store, other, log = {}, sentChecks = listOf(Duration.ofMillis(50)))
        val sentId = theirs.send(other, hello().copy(sendId = "send-id-2222222222"))
        assertEquals(sentId, theirs.findSent(other, "send-id-2222222222"))
        senders.removeLast()
        // The envelope has the account's own address, whatever From says.
        val zoe = Ids.account("zoë@example.org", "imap")
        val e = assertFailsWith<SendRefusedException> { ImapOutbox(connection(settings.copy(smtpPort = port)), store, zoe, log = {}).send(zoe, hello().copy(fromAddress = "shop@example.net")) }
        assertContains(e.message!!, "zoë@example.org")
        assertEquals(1, senders.size)
    }

    @Test
    fun `what an account whose own domain has no form in DNS sent is found where the server can't search outside ASCII, and filed once (#604)`() {
        folder("Sent")
        val (port, _) = smtpServer(afterData = "250 ok", utf8 = true)
        var refused = 0
        // Asked in a charset it doesn't know, the server says no.
        val between = Between(settings.copy(smtpPort = port), password, toServer = { l -> if (" CHARSET " in l) l.replace(Regex("CHARSET \\S+"), "CHARSET NONE").also { refused++ } else l })
        val own = Ids.account("ada@straße.example", "imap")
        val out = ImapOutbox(between.connection, store, own, log = {}, sentChecks = listOf(Duration.ofMillis(50)))
        val id = out.send(own, hello())
        assertEquals(id, out.findSent(own, "send-id-0123456789"))
        // Its copy there already, as where the server files one itself: no second one.
        assertEquals(id, out.send(own, hello()))
        assertEquals(1, sent().size)
        between.close()
        assertTrue(refused > 0, "no search outside ASCII was refused")
    }

    @Test
    fun `one address typed in two forms is asked for once, and one turned down is named as typed (#595)`() {
        val (port, _) = smtpServer(afterData = "250 ok")
        outbox(connection(settings.copy(smtpPort = port))).send(acct, hello().copy(to = "info@exämple.org", bcc = "info@xn--exmple-cua.org"))
        assertEquals(listOf("info@xn--exmple-cua.org"), askedFor.toList())
        val (no, _) = smtpServer(afterData = "250 ok", rcpt = "550 no such user")
        val e = assertFailsWith<SendRefusedException> { outbox(connection(settings.copy(smtpPort = no))).send(acct, hello().copy(to = "info@exämple.org", sendId = "send-id-1111111111")) }
        assertContains(e.message!!, "info@exämple.org")
    }

    @Test
    fun `a header's UTF-8 is read as that, and any other as it was (#595)`() {
        for (s in listOf("Tess <tess@example.com>", "田中@example.net", "zoë@exämple.org")) assertEquals(s, Headers.utf8(String(s.toByteArray(), Charsets.ISO_8859_1)))
        for (s in listOf("Zoë", "田中@example.net")) assertEquals(s, Headers.utf8(s))
    }

    @Test
    fun `an address with letters outside ASCII is refused in words where the server doesn't take them, and nothing goes (#595)`() {
        val (port, handed) = smtpServer(afterData = "250 ok")
        val out = outbox(connection(settings.copy(smtpPort = port)))
        for (typed in listOf(hello().copy(to = "田中@example.net"), hello().copy(cc = "zoë@example.org"), hello().copy(bcc = "info@straße.example"))) {
            val who = listOfNotNull(typed.bcc, typed.cc, typed.to).first()
            val e = assertFailsWith<SendRefusedException>(who) { out.send(acct, typed) }
            assertContains(e.message!!, who)
            assertContains(e.message!!, "nothing was sent")
        }
        // A character no server could be given, whatever it takes.
        assertContains(assertFailsWith<SendRefusedException> { out.send(acct, hello().copy(to = "\u0001tess@example.com")) }.message!!, "nothing was sent")
        assertContains(assertFailsWith<SendRefusedException> { out.send(acct, hello().copy(to = "te\uD83Dss@example.com")) }.message!!, "nothing was sent")
        assertEquals(emptyList(), askedFor.toList())
        assertEquals(0, handed.get())
        // Corrected, it goes.
        out.send(acct, hello())
        assertEquals(listOf("tess@example.com"), askedFor.toList())
    }

    @Test
    fun `an address whose letters were read wrongly is refused in words, and nothing goes (#599)`() {
        for (wrong in listOf(String("info@exämple.org".toByteArray(), Charsets.ISO_8859_1), String("田中@example.net".toByteArray(), Charsets.ISO_8859_1))) {
            val e = assertFailsWith<SendRefusedException> { outbox().send(acct, hello().copy(to = "Zoë <$wrong>")) }
            assertContains(e.message!!, "To has an address whose letters Mail read wrongly, so nothing was sent: ${wrong.lowercase().filterNot(Char::isISOControl)}.")
        }
        for (right in listOf("zoë@example.org", "田中@example.net", "info@straße.example", "info@paral·lel.example")) assertFalse(org.liberationdata.mail.gmail.Misread.looksSo(right), right)
        assertTrue(received().isEmpty())
        // Whatever the letter, and in lower case.
        for (c in 0x80..0x10FFFF) if (c !in 0xD800..0xDFFF) {
            val wrong = String(String(Character.toChars(c)).toByteArray(), Charsets.ISO_8859_1)
            if (!org.liberationdata.mail.gmail.Misread.looksSo(wrong.lowercase()) || !org.liberationdata.mail.gmail.Misread.textLooksSo(wrong)) kotlin.test.fail("%x".format(c))
        }
        for (right in listOf("« Qualité »", "Qualité\u00A0: 5", "À 20\u00A0°C", "José")) assertFalse(org.liberationdata.mail.gmail.Misread.textLooksSo(right), right)
        assertTrue(org.liberationdata.mail.gmail.Misread.textLooksSo(String("Nicolà".toByteArray(), Charsets.ISO_8859_1).trim()))
    }

    @Test
    fun `the copy in Sent of a message that went to an address whose letters were read wrongly is still made (#599)`() {
        folder("Sent")
        val outcomes = unfiled(hello().copy(to = String("info@exämple.org".toByteArray(), Charsets.ISO_8859_1)))
        ImapOutbox(connection(), store, acct, log = { logged += it }, outcomes = outcomes).fileWaiting { false }
        assertEquals(1, sent().size, "$logged")
        assertTrue(store.sendsToFile().isEmpty())
    }

    @Test
    fun `an account with no SMTP server, or an address that isn't one, is refused in words`() {
        val none = outbox(connection(settings.copy(smtpHost = null, smtpPort = null, smtpSecurity = null)))
        val request = SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-no-smtp-000")
        assertContains(assertFailsWith<SendRefusedException> { none.send(acct, request) }.message!!, "no SMTP server")
        assertContains(assertFailsWith<SendRefusedException> { outbox().send(acct, request.copy(to = "tess")) }.message!!, "To has something that isn't an email address")
        assertTrue(received().isEmpty())
    }

    @Test
    fun `the Sent checks give Zoho the longest wait and iCloud one short look`() {
        val total = { s: String -> ImapOutbox.checksFor(s).sumOf { it.toMillis() } }
        assertTrue(total(Presets.ZOHO) > total(Presets.OTHER))
        assertTrue(total(Presets.OTHER) > total(Presets.ICLOUD))
        assertEquals(1, ImapOutbox.checksFor(Presets.ICLOUD).size)
    }

    @Test
    fun `the API sends from an IMAP account through the same outbox, and once however often it is asked`() {
        folder("Sent")
        val secrets = MemorySecrets()
        val accounts = accounts(secrets)
        accounts.migrate(dir.resolve("no-token.json"))
        val secret = "s".repeat(64)
        val port = ServerSocket(0).use { it.localPort }
        val server = ApiServer(store, null, port, secret = secret, accounts = accounts).apply { start() }
        val json = jacksonObjectMapper()
        fun post(path: String, body: Any): Pair<Int, Map<String, Any?>> {
            val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .header("Content-Type", "application/json").header("X-Mail-Secret", secret).build()
            val res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString())
            return res.statusCode() to json.readValue(res.body())
        }
        try {
            val add = mapOf(
                "email" to email, "password" to password, "provider" to "other",
                "imapHost" to "127.0.0.1", "imapPort" to green.imap.port, "imapSecurity" to "none",
                "smtpHost" to "127.0.0.1", "smtpPort" to green.smtp.port, "smtpSecurity" to "none",
            )
            assertEquals(200, post("/api/accounts/imap", add).first)
            accounts.run(acct)!!.engine.run()
            val message = mapOf("to" to "tess@example.com", "subject" to "Hi", "text" to "Hi", "html" to "<p>Hi</p>", "sendId" to "b".repeat(20), "account" to email)
            val (status, body) = post("/api/send", message)
            assertEquals(200, status, body.toString())
            assertNotNull(body["id"])
            // Asked again (the app's retry): the same answer, not a second message.
            assertEquals(body["id"], post("/api/send", message + ("retry" to true)).second["id"])
            assertEquals(1, received().size)
            assertEquals(1, sent().size)
            assertEquals(listOf("Hi"), store.threads(acct, Place.SENT, 10, null).map { it.subject })
        } finally {
            server.stop()
            accounts.runs().forEach { it.stop() }
        }
    }

    @Test
    fun `through the API, a draft made elsewhere's Bcc is read from the server, and a message with Bcc goes to them unseen (#254)`() {
        folder("Sent")
        folder("Drafts").appendMessage(
            MimeMessage(session).apply {
                setFrom(InternetAddress(email))
                setRecipients(Message.RecipientType.TO, "tess@example.com")
                setRecipients(Message.RecipientType.BCC, "The Boss <boss@example.com>")
                subject = "Plans"
                setText("written on the phone")
                saveChanges()
            },
            Flags(Flags.Flag.DRAFT), Date(),
        )
        folder("INBOX").appendMessage(
            MimeMessage(session).apply {
                setFrom(InternetAddress("Tess <tess@example.com>"))
                setRecipients(Message.RecipientType.TO, email)
                setRecipients(Message.RecipientType.BCC, email)
                subject = "Lunch"
                setText("Lunch on Friday?")
                saveChanges()
            },
            Flags(), Date(),
        )
        val secrets = MemorySecrets()
        val accounts = accounts(secrets)
        accounts.migrate(dir.resolve("no-token.json"))
        val secret = "s".repeat(64)
        var port = ServerSocket(0).use { it.localPort }
        val server = ApiServer(store, null, port, secret = secret, accounts = accounts).apply { start() }
        val json = jacksonObjectMapper()
        val http = HttpClient.newHttpClient()
        fun call(req: HttpRequest.Builder): Pair<Int, Map<String, Any?>> =
            http.send(req.header("X-Mail-Secret", secret).build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to json.readValue(it.body()) }
        fun post(path: String, body: Any) = call(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).header("Content-Type", "application/json"))
        fun bccOf(id: String) = call(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/messages/${java.net.URLEncoder.encode(id, Charsets.UTF_8)}/bcc")).GET())
        fun openedOf(from: String) = call(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/drafts/d0000000-0000-4000-8000-000000000347/opened?from=${java.net.URLEncoder.encode(from, Charsets.UTF_8)}")).GET())
        try {
            val add = mapOf(
                "email" to email, "password" to password, "provider" to "other",
                "imapHost" to "127.0.0.1", "imapPort" to green.imap.port, "imapSecurity" to "none",
                "smtpHost" to "127.0.0.1", "smtpPort" to green.smtp.port, "smtpSecurity" to "none",
            )
            assertEquals(200, post("/api/accounts/imap", add).first)
            accounts.run(acct)!!.engine.run()
            val draft = store.messagesOf(listOf(store.threads(acct, Place.DRAFTS, 10, null).single().id)).single()
            val (status, body) = bccOf(draft.id)
            assertEquals(200, status, body.toString())
            assertEquals(listOf(mapOf("email" to "boss@example.com", "name" to "The Boss")), body["bcc"])
            // As it was read (#347); of an account not shown, nothing is said.
            assertEquals(200 to mapOf("same" to true, "changed" to false, "latest" to null), openedOf(draft.id))
            assertEquals(404, openedOf("gmail:other@example.com:m:1").first)
            // Only a draft: never another message's Bcc, nor one Mail doesn't hold.
            val inbox = store.messagesOf(listOf(store.threads(acct, Place.INBOX, 10, null).single().id)).single()
            assertEquals(404, bccOf(inbox.id).first)
            assertEquals(404, bccOf("$acct:m:nothing").first)
            val message = mapOf("to" to "tess@example.com", "bcc" to "boss@example.com", "subject" to "Hi", "text" to "Hi", "html" to "<p>Hi</p>", "sendId" to "c".repeat(20), "account" to email)
            assertEquals(200, post("/api/send", message).first)
            assertNull(inboxOf("tess@example.com").single().getHeader("Bcc"))
            assertNull(inboxOf("boss@example.com").single().getHeader("Bcc"))
            // Gone from the server since: nothing to say who it went to, so 404.
            folder("Drafts").messages.forEach { folder("Drafts").setFlags(Flags(Flags.Flag.DELETED), true, it.uid, null, false) }
            folder("Drafts").expunge()
            assertEquals(404, bccOf(draft.id).first)
            assertEquals(200 to mapOf("same" to false, "changed" to false, "latest" to null), openedOf(draft.id))
            // Mail started again, its password changed at the provider, or none kept: said, with what to do about it (#364).
            user.setPassword("changed-at-the-provider")
            // Its SMTP server alone turned it down so far: the drafts are asked about over IMAP, and no sign-in is said to be needed for them (below, with the server gone).
            assertEquals(400, post("/api/send", message + ("sendId" to "d".repeat(20))).first)
            assertEquals("send-refused", accounts.all().single().state)
            accounts.runs().forEach { it.stop() }
            val first = port
            for ((kept, says) in listOf(secrets to "127.0.0.1 no longer accepts Mail's sign-in. Sign in to $email again in Settings › Accounts.", MemorySecrets() to "Mail isn't signed in to $email. Sign in to it again in Settings › Accounts.")) {
                val later = accounts(kept).apply { startAll() }
                port = ServerSocket(0).use { it.localPort }
                val again = ApiServer(store, null, port, secret = secret, accounts = later).apply { start() }
                try {
                    for (answer in listOf(bccOf(draft.id), openedOf(draft.id))) assertEquals(502 to mapOf("error" to says, "signIn" to true), answer)
                } finally {
                    again.stop()
                    later.runs().forEach { it.stop() }
                }
            }
            // The keyring locked, from the start or since: it has the sign-in still, so none is asked for.
            for (atStart in listOf(true, false)) {
                var locked = atStart
                val later = accounts(object : Secrets by secrets {
                    override fun get(name: String) = if (locked) throw KeyringNotOpenException(KeyringState.LOCKED) else secrets.get(name)
                    override fun peek(name: String) = get(name)
                }).apply { startAll() }
                locked = true
                port = ServerSocket(0).use { it.localPort }
                val again = ApiServer(store, null, port, secret = secret, accounts = later).apply { start() }
                try {
                    for (answer in listOf(bccOf(draft.id), openedOf(draft.id))) assertEquals(502 to mapOf("error" to "Mail couldn't ask 127.0.0.1 just now."), answer)
                } finally {
                    again.stop()
                    later.runs().forEach { it.stop() }
                }
            }
            port = first
            // Its server can't be asked: 502, in words, never an empty Bcc that would let it go without them.
            green.stop()
            val (down, said) = bccOf(draft.id)
            assertEquals(502, down, said.toString())
            assertEquals(null, said["bcc"])
            assertEquals(502, openedOf(draft.id).first)
            assertNull(said["signIn"])
        } finally {
            server.stop()
            accounts.runs().forEach { it.stop() }
        }
    }
}
