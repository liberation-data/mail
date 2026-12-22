package org.liberationdata.mail.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Look
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.invites.ICalendar
import org.liberationdata.mail.invites.Invitation
import org.liberationdata.mail.invites.Organised
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.OrganisedEventNode
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.ZoneId
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Invitations sent from Mail (#238): sent once as any send, the event kept, its guests' replies followed, its calendar copy. */
class ApiOrganisedTest {
    private val dir = Files.createTempDirectory("api-organised-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val files = ContentFiles(dir.resolve("data"))
    private val acct = Ids.account("ada.lovelace@example.org")
    private val secret = "s".repeat(64)
    private val sent = Collections.synchronizedList(mutableListOf<Pair<String, SendRequest>>())
    private val inner = object : Outbox {
        override fun send(account: String, request: SendRequest): String {
            sent += account to request
            return "sent${sent.size}"
        }
    }
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, files = files, outbox = OnceOutbox(inner, find = { _, _, _ -> Look() }), secret = secret)
    private val http = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()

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

    private val meeting = """{"summary":"Planning","date":"2026-12-22","start":"08:00","end":"09:00","zone":"Australia/Sydney","location":"Room 4","note":"Bring the numbers."}"""

    private fun post(body: String): Pair<Int, Map<String, Any?>> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/send")).POST(HttpRequest.BodyPublishers.ofString(body))
            .header("X-Mail-Secret", secret).header("Content-Type", "application/json").build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readValue(res.body())
    }

    private fun invite(sendId: String, to: String = "Sushila Rao <sushila.rao@example.com>, bo@example.net", event: String = meeting, extra: String = "") =
        post("""{"to":"$to","subject":"","text":"","html":"","sendId":"$sendId","account":"ada.lovelace@example.org","event":$event$extra}""")

    @Suppress("UNCHECKED_CAST")
    private fun banner(id: String): Map<String, Any?>? {
        val res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/invites/${enc(id)}")).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, res.statusCode(), res.body())
        return json.readValue<Map<String, Any?>>(res.body())["invite"] as Map<String, Any?>?
    }

    /** A message with a calendar part, from [from], in [labels]. */
    private fun message(id: String, at: Long, from: String, calendar: String, labels: List<String> = listOf("INBOX"), tell: Boolean = true): String {
        val m = GmailMessage(id, "t-$id", labels, "", at, 100, "multipart/mixed", mapOf("from" to from, "to" to "ada.lovelace@example.org", "subject" to "Accepted: Planning"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, m)))
        val mid = Ids.message(acct, id)
        store.saveContent(listOf(MailStore.Content(mid, Ids.thread(acct, "t-$id"), null, listOf(
            AttachmentNode("$mid:a:0", mid, acct, Ids.thread(acct, "t-$id"), at, "0", null, "invite.ics", "text/calendar", calendar.length.toLong(), inline = false, listed = true,
                localPath = files.saveFile("$mid:a:0", calendar.toByteArray())),
        ))), tell = tell)
        return mid
    }

    /** A guest's reply, as Google writes one: METHOD:REPLY, the UID, and their own ATTENDEE line. */
    private fun reply(uid: String, vararg attendees: Pair<String, String>) = ICalendar.write(
        listOf("BEGIN:VCALENDAR", "PRODID:-//Google Inc//Google Calendar 70.9054//EN", "VERSION:2.0", "METHOD:REPLY", "BEGIN:VEVENT", "UID:$uid", "SEQUENCE:0",
            "DTSTAMP:20261221T100000Z", "ORGANIZER;CN=Ada Lovelace:mailto:ada.lovelace@example.org") +
            attendees.map { (email, partstat) -> "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=$partstat;CN=Someone:mailto:$email" } +
            listOf("SUMMARY:Planning", "END:VEVENT", "END:VCALENDAR"),
    )

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `sent once - the REQUEST and invite ics written by the service, the event kept, its guests' answers followed`() {
        val sendId = "0b5b1a52-6c6e-4c1f"
        val (status, body) = invite(sendId)
        assertEquals(200, status, body.toString())
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(mapOf("id" to "sent1", "event" to eventId), body)
        // Asked again (the answer lost): found to have gone, not sent twice.
        assertEquals(200 to mapOf("id" to "sent1", "event" to eventId, "already" to true), invite(sendId, extra = ""","retry":true"""))
        val (account, request) = sent.single()
        assertEquals(acct, account)
        assertEquals("\"Sushila Rao\" <sushila.rao@example.com>, bo@example.net", request.to)
        assertTrue(request.subject.startsWith("Invitation: Planning @ Tue 22 Dec 2026 8:00 - 9:00 (AEDT)"), request.subject)
        assertEquals("REQUEST", request.calendarMethod)
        assertTrue(request.calendarFile)
        val invite = assertNotNull(Invitation.read(request.calendar!!.toByteArray(), ZoneId.of("UTC")))
        assertEquals("$sendId@example.org", invite.uid)
        assertEquals(listOf("ada.lovelace@example.org", "sushila.rao@example.com", "bo@example.net"), invite.attendees.map { it.party.email })
        val kept = assertNotNull(store.organisedEvent(eventId))
        assertEquals(request.calendar, kept.calendar)

        // Its copy in Sent: who was invited, none answered yet; no buttons, and no words of refusal.
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", request.calendar!!, listOf("SENT"))
        val mine = banner(copy)!!
        assertEquals(eventId, mine["organised"])
        assertEquals(false, mine["answerable"])
        assertNull(mine["why"])
        assertEquals(listOf(mapOf("email" to "sushila.rao@example.com", "name" to "Sushila Rao", "answer" to null, "passedTo" to null), mapOf("email" to "bo@example.net", "name" to null, "answer" to null, "passedTo" to null)), mine["guestAnswers"])

        // Sushila accepts: her reply's banner says so, and the event's shows it.
        val uid = invite.uid
        val yes = message("r1", 2_000_000_100_000, "Sushila Rao <Sushila.Rao@example.com>", reply(uid, "sushila.rao@example.com" to "ACCEPTED"))
        val said = banner(yes)!!
        assertEquals("reply", said["method"])
        assertEquals(mapOf("email" to "sushila.rao@example.com", "name" to "Someone", "answer" to "accepted", "passedTo" to null, "answeredFor" to null), said["reply"])
        assertEquals("Planning", said["summary"])
        // Bo's reply that answers for Sushila too counts only for Bo, whose line it doesn't have: nothing changes.
        message("r2", 2_000_000_200_000, "bo@example.net", reply(uid, "sushila.rao@example.com" to "DECLINED"))
        // Someone not invited, answering for Sushila: ignored, and no banner.
        val other = message("r3", 2_000_000_300_000, "Mallory <mallory@example.com>", reply(uid, "sushila.rao@example.com" to "DECLINED", "mallory@example.com" to "ACCEPTED"))
        assertNull(banner(other))
        // Bo says maybe, in a reply that lists Sushila as declined as well: only Bo's own line counts.
        message("r4", 2_000_000_400_000, "Bo <bo@example.net>", reply(uid, "sushila.rao@example.com" to "DECLINED", "bo@example.net" to "TENTATIVE"))
        val after = banner(copy)!!["guestAnswers"] as List<Map<String, Any?>>
        assertEquals(listOf("accepted", "tentative"), after.map { it["answer"] })
        // A later answer of hers takes the place of the first.
        message("r5", 2_000_000_500_000, "sushila.rao@example.com", reply(uid, "sushila.rao@example.com" to "DECLINED"))
        assertEquals(listOf("declined", "tentative"), (banner(copy)!!["guestAnswers"] as List<Map<String, Any?>>).map { it["answer"] })

        // The organiser's own copy for their calendar: PUBLISH, the same UID, no guests to answer.
        val res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/organised/${enc(eventId)}/calendar")).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, res.statusCode())
        assertTrue(res.headers().firstValue("Content-Type").get().startsWith("text/calendar"))
        val publish = res.body()
        val lines = publish.replace("\r\n ", "").split("\r\n")
        assertTrue("METHOD:PUBLISH" in lines, publish)
        assertTrue("UID:$uid" in lines && "SEQUENCE:0" in lines)
        assertTrue(lines.none { it.startsWith("ATTENDEE") }, publish)
        assertTrue("ORGANIZER:mailto:ada.lovelace@example.org" in lines, publish)
        assertTrue("DESCRIPTION:Bring the numbers.\\n\\nInvited: Sushila Rao\\, bo@example.net" in lines, publish)
        assertTrue(lines.any { it.startsWith("BEGIN:VTIMEZONE") } && "DTSTART;TZID=Australia/Sydney:20261222T080000" in lines)
        assertEquals(404, http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/organised/${enc("$acct:o:nothing")}/calendar")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode())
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

    @Test
    fun `a reply counts as it arrives, its own banner never opened, however many calendar parts come after it (#244)`() {
        val sendId = "late-000000000-1"
        assertEquals(200, invite(sendId).first)
        val uid = "$sendId@example.org"
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
        message("r1", 2_000_000_100_000, "Sushila Rao <sushila.rao@example.com>", reply(uid, "sushila.rao@example.com" to "DECLINED"))
        // More invitations after it than a banner's look ever read (the latest 200).
        for (i in 1..210) message("x$i", 2_000_000_200_000 + i * 1000L, "someone@example.com", reply("other-$i@example.com", "ada.lovelace@example.org" to "NEEDS-ACTION").replace("METHOD:REPLY", "METHOD:REQUEST"))
        waitFor { answers(copy) == listOf("declined", null) }
    }

    @Test
    fun `the pass at start waits for the window's first pages, so the accounts have started and the window goes first (#244)`() {
        val sendId = "start-00000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        // As an older Mail kept it: stored, no one told.
        message("r1", 2_000_000_100_000, "sushila.rao@example.com", reply("$sendId@example.org", "sushila.rao@example.com" to "ACCEPTED"), tell = false)
        fun answers() = Organised(store, { null }).guests(store.organisedEvent(eventId)!!).map { it.answer }
        val firstPages = FirstPages(fallbackMillis = 60_000)
        val restarted = ApiServer(store, null, ServerSocket(0).use { it.localPort }, files = files, secret = secret, firstPages = firstPages)
        try {
            restarted.start()
            Thread.sleep(500)
            assertEquals(listOf(null, null), answers())
            firstPages.open()
            waitFor { answers() == listOf("accepted", null) }
        } finally {
            restarted.stop()
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a guest who passes it on isn't counted, nor is the one they passed it to, and the banners say so (#244)`() {
        val sendId = "passed-0000000-1"
        assertEquals(200, invite(sendId).first)
        val uid = "$sendId@example.org"
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
        val passed = message("r1", 2_000_000_100_000, "bo@example.net", reply(uid, "bo@example.net" to "DELEGATED").replace("PARTSTAT=DELEGATED;", "PARTSTAT=DELEGATED;DELEGATED-TO=\"mailto:kai@example.com\";"))
        assertEquals(mapOf("email" to "bo@example.net", "name" to "Someone", "answer" to null, "passedTo" to mapOf("email" to "kai@example.com", "name" to null), "answeredFor" to null), banner(passed)!!["reply"])
        val forBo = message("r2", 2_000_000_200_000, "kai@example.com", reply(uid, "kai@example.com" to "ACCEPTED").replace("PARTSTAT=ACCEPTED;", "PARTSTAT=ACCEPTED;DELEGATED-FROM=\"mailto:bo@example.net\";"))
        val said = banner(forBo)!!
        assertEquals("reply", said["method"])
        assertEquals(mapOf("email" to "kai@example.com", "name" to "Someone", "answer" to "accepted", "passedTo" to null, "answeredFor" to mapOf("email" to "bo@example.net", "name" to null)), said["reply"])
        val guests = banner(copy)!!["guestAnswers"] as List<Map<String, Any?>>
        assertEquals(listOf(null, null), guests.map { it["answer"] })
        // As the delegate's own reply names them.
        assertEquals(listOf(null, mapOf("email" to "kai@example.com", "name" to "Someone")), guests.map { it["passedTo"] })
    }

    @Test
    fun `refused in words - no guests, only oneself, no title, an end before the start, and never a calendar of the page own`() {
        // An invitation has no To or Cc to name: its guests are what it has no one in (#248).
        assertEquals(400 to mapOf<String, Any?>("error" to "Add someone to invite."), invite("refused-0000000-1", to = ""))
        assertEquals(400 to mapOf<String, Any?>("error" to "Add someone to invite."), invite("refused-0000000-11", to = " , "))
        assertEquals(400 to mapOf<String, Any?>("error" to "Add someone to invite."), invite("refused-0000000-2", to = "ada.lovelace@example.org"))
        assertEquals("Add what the meeting is, so nothing was sent.", invite("refused-0000000-3", event = meeting.replace("\"Planning\"", "\"  \""))  .second["error"])
        assertEquals("The meeting ends before it starts, so nothing was sent.", invite("refused-0000000-4", event = meeting.replace("\"09:00\"", "\"07:30\"")).second["error"])
        // Named as the window names it: an invitation has Guests, not To (#245).
        assertEquals("Guests has something that isn't an email address: bo", invite("refused-0000000-5", to = "bo").second["error"])
        assertEquals("Guests has something that isn't an email address: Bo Smith", invite("refused-0000000-12", to = "ada@example.com, Bo Smith").second["error"])
        assertEquals(400, invite("refused-0000000-6", extra = ""","calendarMethod":"REQUEST"""").first)
        assertEquals(400, invite("refused-0000000-7", extra = ""","calendarFile":true""").first)
        assertEquals(400, invite("refused-0000000-8", extra = ""","inReplyTo":"$acct:m:x"""").first)
        assertEquals(400, invite("refused-0000000-9", extra = ""","cc":"x@example.com"""").first)
        assertTrue(sent.isEmpty())
        // An all-day one over two days, from the page's zone or none.
        assertEquals(200, invite("refused-0000000-10", event = """{"summary":"Picnic","date":"2026-12-26","endDate":"2026-12-27","allDay":true}""").first)
        assertTrue("DTSTART;VALUE=DATE:20261226\r\nDTEND;VALUE=DATE:20261228\r\n" in sent.single().second.calendar!!)
    }

    @Test
    fun `a guest typed twice, in another case, is invited once`() {
        val (status, body) = invite("twice-00000000-1", to = "Bo <bo@example.net>, BO@Example.net, sushila.rao@example.com")
        assertEquals(200, status, body.toString())
        val request = sent.single().second
        assertEquals("\"Bo\" <bo@example.net>, sushila.rao@example.com", request.to)
        val invite = assertNotNull(Invitation.read(request.calendar!!.toByteArray(), ZoneId.of("UTC")))
        assertEquals(listOf("ada.lovelace@example.org", "bo@example.net", "sushila.rao@example.com"), invite.attendees.map { it.party.email })
    }

    @Test
    fun `changed after a try that went - not sent again, and the event kept as it went`() {
        val sendId = "edited-0000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val went = assertNotNull(store.organisedEvent(eventId))
        // Taken back from the Outbox's failed list and its time changed, then sent again with the same send id.
        val (status, body) = invite(sendId, event = meeting.replace("\"08:00\"", "\"07:00\""), extra = ""","retry":true""")
        assertEquals(200 to mapOf<String, Any?>("id" to "sent1", "already" to true), status to body)
        assertEquals(1, sent.size)
        assertEquals(went, store.organisedEvent(eventId))
    }
}
