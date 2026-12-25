package org.liberationdata.mail.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Look
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.invites.MadeUpInvites
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Invitations in the reader (#227): the banner's states, and Accept, Maybe and Decline sent once each, as any send. */
class ApiInvitesTest {
    private val dir = Files.createTempDirectory("api-invites-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val files = ContentFiles(dir.resolve("data"))
    private val acct = Ids.account("ada.lovelace@example.org")
    private val secret = "s".repeat(64)
    private val sent = Collections.synchronizedList(mutableListOf<Pair<String, SendRequest>>())
    /** The account's aliases, as Gmail's send-as would say. */
    @Volatile private var aliases = setOf("ada.lovelace@example.org")
    @Volatile private var lose = false
    @Volatile private var refuse = false
    private val inner = object : Outbox {
        override fun send(account: String, request: SendRequest): String {
            if (lose) throw SendUncertainException("the connection was lost")
            if (refuse) throw NotSentException("Turned down.")
            sent += account to request
            return "sent${sent.size}"
        }
        override fun addresses(account: String) = aliases
    }
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, files = files, outbox = OnceOutbox(inner, find = { _, _, _ -> Look() }), secret = secret)
    private val http = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()

    private fun message(id: String, at: Long, calendars: List<Pair<String, String>>, name: String = "invite.ics", thread: String = "t-$id"): String {
        val m = GmailMessage(id, thread, listOf("INBOX"), "Invitation", at, 100, "multipart/mixed",
            mapOf("from" to "Grace Hopper <calendar-notification@google.com>", "to" to "ada.lovelace@example.org", "subject" to "Invitation: Planning"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, m)))
        val mid = Ids.message(acct, id)
        store.saveContent(listOf(MailStore.Content(mid, Ids.thread(acct, thread), null, calendars.mapIndexed { i, (type, text) ->
            AttachmentNode("$mid:a:$i", mid, acct, Ids.thread(acct, thread), at, "$i", null, name, type, text.length.toLong(), inline = false, listed = true,
                localPath = files.saveFile("$mid:a:$i", text.toByteArray()))
        })))
        return mid
    }

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "ada.lovelace@example.org"))
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop()
        store.close()
    }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)

    @Suppress("UNCHECKED_CAST")
    private fun invite(id: String): Map<String, Any?>? {
        val res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/invites/${enc(id)}")).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, res.statusCode(), res.body())
        return json.readValue<Map<String, Any?>>(res.body())["invite"] as Map<String, Any?>?
    }

    private fun answer(id: String, answer: String, sendId: String, extra: String = ""): Pair<Int, Map<String, Any?>> {
        val body = """{"to":"","subject":"","text":"","html":"","sendId":"$sendId","invite":{"message":"$id","answer":"$answer"}$extra}"""
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/send")).POST(HttpRequest.BodyPublishers.ofString(body))
            .header("X-Mail-Secret", secret).header("Content-Type", "application/json").build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readValue(res.body())
    }

    @Test
    fun `Google's invitation - the banner, Accept sent once to the organiser, the answer kept and shown, and answered again`() {
        // Google's shape: the calendar part inline and invite.ics attached.
        val id = message("g1", 1000, listOf("application/ics" to MadeUpInvites.google, "text/calendar" to MadeUpInvites.google))
        val shown = invite(id)!!
        assertEquals("Planning", shown["summary"])
        assertEquals("2026-12-21T21:00:00Z", shown["start"])
        assertEquals("2026-12-22T08:00", shown["startLocal"])
        assertEquals("Australia/Sydney", shown["zone"])
        assertEquals("https://meet.google.com/abc-defg-hij", shown["link"])
        assertEquals(mapOf("email" to "grace.hopper@example.com", "name" to "Grace Hopper"), shown["organizer"])
        assertEquals(mapOf("email" to "ada.lovelace@example.org", "name" to "Ada Lovelace"), shown["me"])
        assertEquals(true, shown["answerable"])
        assertNull(shown["answer"])
        assertEquals(3, shown["guests"])

        assertEquals(200 to mapOf<String, Any?>("id" to "sent1"), answer(id, "accepted", "0b5b1a52-6c6e-4c1f"))
        // Asked again (the window lost the answer): found to have gone, not sent twice.
        assertEquals(200 to mapOf<String, Any?>("id" to "sent1", "already" to true), answer(id, "accepted", "0b5b1a52-6c6e-4c1f", ""","retry":true"""))
        val (account, request) = sent.single()
        assertEquals(acct, account)
        assertEquals("grace.hopper@example.com", request.to)
        assertEquals("Accepted: Planning", request.subject)
        // The event's own time, as its organiser set it.
        assertEquals("Ada Lovelace has accepted: Planning, Tue 22 Dec 8:00", request.text)
        assertEquals(id, request.inReplyTo)
        val calendar = request.calendar!!.replace("\r\n ", "")
        assertTrue("METHOD:REPLY\r\n" in calendar)
        assertTrue("ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED;CN=Ada Lovelace:mailto:ada.lovelace@example.org\r\n" in calendar, calendar)
        assertEquals(1, Regex("\r\nATTENDEE").findAll(calendar).count())

        val after = invite(id)!!
        assertEquals("accepted", after["answer"])
        assertTrue(after["answeredAt"] is String)
        // Google has put it in Google Calendar already (#289): the send named no event for the calendar app, and there is no copy.
        assertEquals(false, after["handedOver"])
        val copy = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/answered/${enc(after["event"] as String)}/calendar")).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(404, copy.statusCode())

        // Another press is another answer, sent as a new reply.
        assertEquals(200, answer(id, "declined", "1c6c2b63-7d7f-5d2a").first)
        assertEquals(2, sent.size)
        assertEquals("Declined: Planning", sent.last().second.subject)
        assertEquals("declined", invite(id)!!["answer"])

        // An update (SEQUENCE 1) may have changed what was answered: its own answer for this guest shows, needs-action.
        val update = message("g2", 2000, listOf("text/calendar" to MadeUpInvites.googleUpdate))
        assertNull(invite(update)!!["answer"])
        assertEquals("2026-12-21T22:00:00Z", invite(update)!!["start"])
        // The first invitation, older, still shows what was sent, and points to the newest, which is the one to answer.
        val older = invite(id)!!
        assertEquals("declined", older["answer"])
        assertEquals(false, older["answerable"])
        assertEquals("This invitation has been updated. The newest one is in another message.", older["why"])
        assertEquals(400, answer(id, "accepted", "2a7d3c74-8e80-6e3c").first)
        assertEquals(2, sent.size)
    }

    @Test
    fun `an answer refused after a try that may have gone, or went - never told as nothing sent (#516)`() {
        val id = message("m1", 1000, listOf("text/calendar" to MadeUpInvites.google), thread = "t-m")
        val retry = ""","retry":true"""
        lose = true
        assertEquals(502 to true, answer(id, "accepted", "maybe-0000000000-1").let { it.first to it.second["uncertain"] })
        lose = false
        // Surely turned down, however often it is tried.
        refuse = true
        assertNull(answer(id, "accepted", "surely-000000000-1").second["uncertain"])
        refuse = false
        assertEquals(200, answer(id, "accepted", "went-00000000000-1").first)
        message("m2", 2000, listOf("text/calendar" to MadeUpInvites.googleUpdate), thread = "t-m")
        val more = mapOf("error" to "This invitation has been updated, so nothing more was sent. Answer the newest one.", "uncertain" to true)
        val nothing = mapOf("error" to "This invitation has been updated, so nothing was sent. Answer the newest one.")
        assertEquals(400 to more, answer(id, "accepted", "maybe-0000000000-1", retry))
        assertEquals(400 to more, answer(id, "accepted", "went-00000000000-1", retry))
        assertEquals(400 to nothing, answer(id, "accepted", "surely-000000000-1", retry))
        // Never tried before, and so it is known when it is tried again.
        assertEquals(400 to nothing, answer(id, "accepted", "first-0000000000-1"))
        assertEquals(400 to nothing, answer(id, "accepted", "first-0000000000-1", retry))
        // Nothing kept of an earlier try: it may have gone.
        assertEquals(400 to more, answer(id, "accepted", "unknown-00000000-1", retry))
        assertEquals(1, sent.size)
    }

    @Test
    fun `an older copy of an event, in the same conversation - no buttons, and the words say where the newest is`() {
        val first = message("u1", 1000, listOf("text/calendar" to MadeUpInvites.google), thread = "t-u")
        val update = message("u2", 2000, listOf("text/calendar" to MadeUpInvites.googleUpdate), thread = "t-u")
        // A copy of the same SEQUENCE (sent twice) is no older: both may be answered.
        val again = message("u3", 3000, listOf("text/calendar" to MadeUpInvites.googleUpdate), thread = "t-u")
        val older = invite(first)!!
        assertEquals(false, older["answerable"])
        assertEquals("This invitation has been updated. The newest one is in this conversation.", older["why"])
        assertEquals(true, invite(update)!!["answerable"])
        assertEquals(true, invite(again)!!["answerable"])
        // Every copy names the same event, for the page to hold all their buttons while one answer waits.
        assertEquals(invite(first)!!["event"], invite(again)!!["event"])

        // One instance of another event doesn't count.
        assertEquals(true, invite(message("w1", 1000, listOf("text/calendar" to MadeUpInvites.instance)))!!["answerable"])

        // Cancelled since: said so, and where.
        message("u4", 4000, listOf("text/calendar" to MadeUpInvites.googleCancel), thread = "t-u")
        assertEquals("This event has since been cancelled. The cancellation is in this conversation.", invite(update)!!["why"])
        assertEquals(400, answer(update, "accepted", "3b8e4d85-9f91-7f4d").first)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a cancellation, someone else's invitation, and one Mail can't read have no buttons, and nothing is sent for them`() {
        val cancel = message("c1", 1000, listOf("text/calendar" to MadeUpInvites.googleCancel))
        val c = invite(cancel)!!
        assertEquals(true, c["cancelled"])
        assertEquals(false, c["answerable"])
        assertEquals(400, answer(cancel, "accepted", "2d7d3c74-8e80-6e3b").first)

        // Outlook's, to a guest that isn't this account (a group, or passed on): said in words.
        val other = message("o1", 1000, listOf("text/calendar" to MadeUpInvites.outlook))
        val o = invite(other)!!
        assertEquals(false, o["answerable"])
        assertTrue((o["why"] as String).startsWith("This invitation doesn’t list ada.lovelace@example.org as a guest"), o["why"] as String)
        val (status, body) = answer(other, "accepted", "3e8e4d85-9f91-7f4c")
        assertEquals(400, status)
        assertTrue((body["error"] as String).contains("nothing was sent"))
        // As an alias of the account's, it can.
        aliases = setOf("ada.lovelace@example.org", "ada@example.org")
        assertEquals(true, invite(other)!!["answerable"])
        assertEquals(200, answer(other, "tentative", "4f9f5e96-a0a2-8a5d").first)
        assertEquals("grace@contoso.example", sent.single().second.to)
        assertTrue("PARTSTAT=TENTATIVE" in sent.single().second.calendar!!)

        val broken = message("b1", 1000, listOf("text/calendar" to "BEGIN:VCALENDAR\r\nMETHOD:REQUEST\r\n"))
        assertNull(invite(broken))
        assertEquals(400, answer(broken, "accepted", "5a0a6fa7-b1b3-9b6e").first)
        // Nor one whose zone's name is longer, or whose year is later, than Mail reads.
        val google = MadeUpInvites.google
        assertNull(invite(message("b2", 1000, listOf("text/calendar" to google.replace("Australia/Sydney", "z".repeat(300))))))
        assertNull(invite(message("b3", 1000, listOf("text/calendar" to google.replace("20261222T", "99991222T")))))
        assertEquals(1, sent.size)
    }

    @Test
    fun `the page gives the choice only - never the calendar part, an answer of its own, or another account's message`() {
        val id = message("g1", 1000, listOf("text/calendar" to MadeUpInvites.google))
        assertEquals(400, answer(id, "accepted", "6b1b70b8-c2c4-ac7f", ""","calendar":"BEGIN:VCALENDAR"""").first)
        assertEquals(400, answer(id, "delegated", "7c2c81c9-d3d5-bd80").first)
        assertEquals(400, answer(Ids.message(Ids.account("someone@example.net"), "x"), "accepted", "8d3d92da-e4e6-ce91").first)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `an event organised from one of the account's aliases is the person's own - no buttons, and nothing sent to themselves`() {
        aliases = setOf("ada.lovelace@example.org", "ada@alias.example")
        val own = MadeUpInvites.google.replace("ORGANIZER;CN=Grace Hopper:mailto:grace.hopper@example.com", "ORGANIZER;CN=Ada:mailto:Ada@Alias.example")
        val id = message("a1", 1000, listOf("text/calendar" to own))
        val shown = invite(id)!!
        assertEquals(false, shown["answerable"])
        assertEquals("You organised this event.", shown["why"])
        assertEquals(400, answer(id, "accepted", "9e4ea3eb-f5f7-df02").first)
        assertTrue(sent.isEmpty())
    }
}
