package org.liberationdata.mail.imap

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Flags
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.invites.Invitation
import org.liberationdata.mail.invites.InviteRequest
import org.liberationdata.mail.invites.Party
import org.liberationdata.mail.invites.Planned
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Date
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Invitations from an IMAP account (#569), whole: over SMTP to a guest, the copy in Sent, and the guests' replies as they come. Against GreenMail: never a real mail server. */
class ImapInvitationsTest {
    private val green = GreenMail(
        arrayOf(
            ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort(),
            ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP).dynamicPort(),
        ),
    ).apply { start() }
    private val email = "ada@example.org"
    private val password = "made-up-app-password"
    private val user = green.setUser(email, email, password)
    private val dir = Files.createTempDirectory("imap-invitations-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account(email, "imap")
    private val hosts get() = green.managers.imapHostManager
    private val json = jacksonObjectMapper()
    private val secret = "s".repeat(64)
    private val port = ServerSocket(0).use { it.localPort }
    private val accounts = Accounts(
        store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {},
        sendWithin = Duration.ofMinutes(10), startWithin = Duration.ofMinutes(10),
    )
    private val server = ApiServer(store, null, port, files = ContentFiles(dir), secret = secret, accounts = accounts)

    init {
        hosts.createMailbox(user, "Sent")
        accounts.migrate(dir.resolve("no-token.json"))
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop()
        accounts.runs().forEach { it.stop() }
        val until = System.currentTimeMillis() + 60_000
        for (t in Thread.getAllStackTraces().keys.filter { it.name.startsWith("sent cop") }) t.join(maxOf(1, until - System.currentTimeMillis()))
        green.stop()
        store.close()
    }

    private fun post(path: String, body: Any): Pair<Int, Map<String, Any?>> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
            .header("Content-Type", "application/json").header("X-Mail-Secret", secret).build()
        val res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readValue(res.body())
    }

    @Suppress("UNCHECKED_CAST")
    private fun banner(id: String): Map<String, Any?>? {
        val url = "http://127.0.0.1:$port/api/invites/${URLEncoder.encode(id, Charsets.UTF_8)}"
        val res = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, res.statusCode(), res.body())
        return json.readValue<Map<String, Any?>>(res.body())["invite"] as Map<String, Any?>?
    }

    private fun signIn() {
        val add = mapOf(
            "email" to email, "password" to password, "provider" to "other",
            "imapHost" to "127.0.0.1", "imapPort" to green.imap.port, "imapSecurity" to "none",
            "smtpHost" to "127.0.0.1", "smtpPort" to green.smtp.port, "smtpSecurity" to "none",
        )
        assertEquals(200, post("/api/accounts/imap", add).first)
        round()
    }

    /** What the account's sync does: new mail, then its bodies and calendar parts. */
    private fun round() = accounts.run(acct)!!.let {
        it.engine.run()
        it.content.runOnce(acct)
    }

    private fun inbox(of: String) = green.managers.userManager.getUser(of)?.let { u -> hosts.getInbox(u).messages.map { it.mimeMessage } }.orEmpty()
    private fun sent() = hosts.getFolder(user, "Sent").messages.filter { !it.isSet(Flags.Flag.DELETED) }.map { it.mimeMessage }

    /** [m]'s parts that aren't multiparts: their types without parameters but a calendar's method, and their words. */
    private fun parts(m: Part): List<Pair<String, String>> = when (val c = m.content) {
        is Multipart -> (0 until c.count).flatMap { parts(c.getBodyPart(it)) }
        else -> {
            val type = m.contentType.lowercase().replace(Regex("\\s+"), "")
            listOf(type.substringBefore(';') + Regex(";method=\\w+").find(type)?.value.orEmpty() to m.inputStream.readBytes().toString(Charsets.UTF_8))
        }
    }

    private val event = mapOf("summary" to "Planning", "date" to "2026-12-22", "start" to "08:00", "end" to "09:00", "zone" to "Australia/Sydney", "location" to "Room 4")
    private fun invite(sendId: String, extra: Map<String, Any?> = mapOf("event" to event)) =
        post("/api/send", mapOf("to" to "Bo <bo@example.net>", "subject" to "", "text" to "", "html" to "", "sendId" to sendId, "account" to email) + extra)

    /** Bo's answer as Google Calendar sends it, put in the account's Inbox by its server. */
    private fun answered(uid: String, partstat: String, id: String) {
        val calendar = "BEGIN:VCALENDAR\r\nPRODID:-//Google Inc//Google Calendar 70.9054//EN\r\nVERSION:2.0\r\nMETHOD:REPLY\r\nBEGIN:VEVENT\r\nUID:$uid\r\nSEQUENCE:0\r\n" +
            "ORGANIZER:mailto:$email\r\nATTENDEE;PARTSTAT=$partstat:mailto:bo@example.net\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val raw = "From: Bo <bo@example.net>\r\nTo: $email\r\nSubject: Accepted: Planning\r\nMessage-ID: <$id@example.net>\r\nMIME-Version: 1.0\r\nDate: Tue, 22 Dec 2026 09:00:00 +1100\r\n" +
            "Content-Type: multipart/alternative; boundary=b\r\n\r\n--b\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nBo has answered.\r\n" +
            "--b\r\nContent-Type: text/calendar; charset=UTF-8; method=REPLY\r\nContent-Transfer-Encoding: 7bit\r\n\r\n$calendar--b--\r\n"
        hosts.getInbox(user).appendMessage(MimeMessage(Session.getInstance(Properties()), raw.byteInputStream()), Flags(), Date())
    }

    private fun waitFor(what: () -> Boolean) {
        val until = System.currentTimeMillis() + 20_000
        while (!what()) {
            check(System.currentTimeMillis() < until) { "it never came" }
            Thread.sleep(20)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun answers(copy: String) = (banner(copy)!!["guestAnswers"] as List<Map<String, Any?>>).map { it["answer"] }
    /** The messages in Sent as the store has them, the newest first. */
    private fun kept() = store.threads(acct, Place.SENT, 10, null).flatMap { t -> store.messagesOf(listOf(t.id)) }.sortedByDescending { it.at }.map { it.id }

    @Test
    fun `invited, answered, changed and cancelled - each with its calendar, to the guest and in Sent, and the guest's answer counted`() {
        signIn()
        val sendId = "imap-invite-0000001"
        val (status, body) = invite(sendId)
        assertEquals(200, status, body.toString())
        // To the guest as Google sends one: in words, the REQUEST, and invite.ics.
        val got = inbox("bo@example.net").single()
        assertEquals(listOf("text/plain", "text/html", "text/calendar;method=request", "application/ics"), parts(got).map { it.first })
        val read = assertNotNull(Invitation.read(parts(got)[2].second.toByteArray(), ZoneId.of("UTC")))
        assertEquals("$sendId@example.org" to listOf(email, "bo@example.net"), read.uid to read.attendees.map { it.party.email })
        // The copy Mail puts in Sent is the same, part for part.
        assertEquals(parts(got), parts(sent().single()))
        round()
        val copy = kept().single()
        assertEquals(body["event"], banner(copy)!!["organised"])
        assertEquals(listOf(null), answers(copy))
        // Bo's answer comes in as any mail does: counted, no banner opened.
        answered("$sendId@example.org", "ACCEPTED", "r1")
        round()
        waitFor { answers(copy) == listOf("accepted") }
        val version = mapOf("event" to body["event"], "sequence" to 0)
        assertEquals(200, invite("imap-invite-0000002", mapOf("event" to event + ("location" to "Room 5"), "change" to version)).first)
        assertEquals(200, invite("imap-invite-0000003", mapOf("cancel" to (version + ("sequence" to 1)))).first)
        assertEquals(listOf("REQUEST", "REQUEST", "CANCEL"), inbox("bo@example.net").map { Invitation.read(parts(it)[2].second.toByteArray())!!.method })
        assertEquals(inbox("bo@example.net").map(::parts), sent().map(::parts))
        assertEquals(true, banner(copy)!!["cancelled"])
    }

    @Test
    fun `an invitation that comes to an IMAP account is answered to its organiser, the answer in Sent as it went`() {
        signIn()
        val sydney = ZoneId.of("Australia/Sydney")
        val calendar = InviteRequest.request(Planned("from-grace@example.com", 0, "Review", false, null, null, LocalDateTime.of(2026, 12, 22, 8, 0), LocalDateTime.of(2026, 12, 22, 9, 0), sydney, null, null, Party("grace@example.com", "Grace"), listOf(Party(email, null))))
        val raw = "From: Grace <grace@example.com>\r\nTo: $email\r\nSubject: Review\r\nMessage-ID: <review@example.com>\r\nMIME-Version: 1.0\r\nContent-Type: text/calendar; charset=UTF-8; method=REQUEST\r\n\r\n$calendar"
        hosts.getInbox(user).appendMessage(MimeMessage(Session.getInstance(Properties()), raw.byteInputStream()), Flags(), Date())
        round()
        val message = store.threads(acct, Place.INBOX, 10, null).single().let { store.messagesOf(listOf(it.id)).single().id }
        assertEquals(true, banner(message)!!["answerable"])
        val (status, body) = invite("imap-answer-0000001", mapOf("invite" to mapOf("message" to message, "answer" to "accepted")))
        assertEquals(200, status, body.toString())
        val got = inbox("grace@example.com").single()
        assertEquals(listOf("text/plain", "text/html", "text/calendar;method=reply"), parts(got).map { it.first })
        assertTrue("PARTSTAT=ACCEPTED" in parts(got)[2].second.replace("\r\n ", ""), parts(got)[2].second)
        assertEquals(parts(got), parts(sent().single()))
        assertEquals("accepted", banner(message)!!["answer"])
    }

    @Test
    fun `a copy in Sent made only after a restart has the calendar too - invited, cancelled, answered - and it isn't kept after (#569)`() {
        signIn()
        for ((n, method) in listOf("REQUEST", "CANCEL", null).withIndex()) {
            val calendar = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nMETHOD:${method ?: "REPLY"}\r\nEND:VCALENDAR\r\n"
            val request = SendRequest(to = "bo@example.net", subject = "Planning", text = "Planning", html = "<p>Planning</p>", sendId = "imap-later-000000$n", calendar = calendar, calendarMethod = method, calendarFile = method != null)
            // It went, and Mail stopped before its copy was made.
            OnceOutbox.Outcomes(store).taken(acct, request, filed = false)
            val connection = ImapConnection(ImapSettings(Presets.OTHER, null, "127.0.0.1", green.imap.port, Security.NONE, "127.0.0.1", green.smtp.port, Security.NONE, email), { password })
            connection.use {
                ImapOutbox(it, store, acct, log = {}, outcomes = OnceOutbox.Outcomes(store)).fileWaiting { false }
                // On a loaded machine it can take longer than the round waits for it.
                waitFor { store.sendsToFile().isEmpty() }
            }
            val copy = parts(sent().last())
            assertEquals(listOf("text/plain", "text/html", "text/calendar;method=${(method ?: "REPLY").lowercase()}") + listOfNotNull("application/ics".takeIf { method != null }), copy.map { it.first })
            assertEquals(calendar.trim(), copy[2].second.trim())
            assertNull(store.sends(request.sendId!!).single().calendar)
        }
        assertEquals(3, sent().size)
    }
}
