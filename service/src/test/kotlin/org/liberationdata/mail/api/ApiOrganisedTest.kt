package org.liberationdata.mail.api

import org.liberationdata.mail.aside
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.accounts.KeyringNotOpenException
import org.liberationdata.mail.accounts.KeyringState
import org.liberationdata.mail.accounts.diskFull
import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Look
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.gmail.SignInEndedException
import org.liberationdata.mail.gmail.message
import org.liberationdata.mail.gmail.recipients
import org.liberationdata.mail.invites.Guest
import org.liberationdata.mail.invites.GuestJson
import org.liberationdata.mail.invites.ICalendar
import org.liberationdata.mail.invites.Invitation
import org.liberationdata.mail.invites.EventVersion
import org.liberationdata.mail.invites.NewEvent
import org.liberationdata.mail.invites.Organised
import org.liberationdata.mail.invites.Repeat
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.Changes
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
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    @Volatile private var refuse: (SendRequest) -> Boolean = { false }
    @Volatile private var lose: (SendRequest) -> Boolean = { false }
    @Volatile private var offline: (SendRequest) -> Boolean = { false }
    @Volatile private var lock: (SendRequest) -> Boolean = { false }
    @Volatile private var signedOut = false
    private val inner = object : Outbox {
        override fun send(account: String, request: SendRequest): String {
            if (refuse(request)) throw NotSentException("Turned down.", turnedDown = true)
            if (offline(request)) throw NotSentException("Nothing was sent: the server couldn't be reached.")
            if (signedOut) throw SignInEndedException("invalid_grant")
            if (lose(request)) throw SendUncertainException("the connection was lost")
            if (lock(request)) throw KeyringNotOpenException(KeyringState.LOCKED)
            // Written as every account's outbox writes it: what can't be written doesn't go.
            val mail = Outgoing.raw(request.message(Address(Ids.emailOf(account), null), request.recipients(), messageId = null))
            assertTrue("; method=${request.calendarMethod}\r\n" in String(Base64.getUrlDecoder().decode(mail)))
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

    private fun post(body: String, port: Int = this.port): Pair<Int, Map<String, Any?>> {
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
    fun `an answer from Zoho Calendar, which never says which version it is to, is to the one at its time (#804)`() {
        val eventId = OrganisedEventNode.idOf(acct, "zoho-000000000-1@example.org")
        assertEquals(200, invite("zoho-000000000-1", to = "bo@example.net").first)
        /** Bo's answer once [calendar] has come [from]: read as its banner is. */
        fun after(id: String, at: Long, calendar: String, from: String = "noreply@zohocalendar.com"): String? {
            banner(message(id, at, from, calendar))
            return answersOf(eventId).single().second
        }
        // Its times in UTC, no SEQUENCE.
        fun zoho(partstat: String, vararg times: String) = reply("zoho-000000000-1@example.org", "bo@example.net" to partstat).replace("SEQUENCE:0", times.joinToString("\r\n"))
        val at8 = arrayOf("DTSTART:20261221T210000Z", "DTEND:20261221T220000Z")
        val at10 = arrayOf("DTSTART:20261221T230000Z", "DTEND:20261222T000000Z")
        assertEquals("accepted", after("z1", 2_000_000_100_000, zoho("ACCEPTED", *at8)))
        // Moved to 10:00: everyone is asked again, and an answer to the 8:00 it was, come late, isn't one to that; nor one that gives no time.
        assertEquals(200, change("zoho-000000000-2", eventId, 0, "bo@example.net", meeting.replace("09:00", "11:00").replace("08:00", "10:00")).first)
        assertEquals(null, after("z2", 2_000_000_200_000, zoho("ACCEPTED", *at8)))
        assertEquals(null, after("z3", 2_000_000_300_000, zoho("ACCEPTED", "PRIORITY:5")))
        assertEquals("declined", after("z4", 2_000_000_400_000, zoho("DECLINED", *at10)))
        // One that does say which it is to, the version before, is to that.
        assertEquals("declined", after("z5", 2_000_000_500_000, zoho("ACCEPTED", "SEQUENCE:0", *at10), from = "bo@example.net"))
    }

    /** What Bo's banner says of a reply that has no SEQUENCE, from Zoho Calendar, [lines] in its place: the answer, or null for none that counts. */
    private fun zohoSays(id: String, at: Long, uid: String, partstat: String, vararg lines: String, guest: String = "bo@example.net"): Any? =
        (banner(message(id, at, "noreply@zohocalendar.com", reply(uid, guest to partstat).replace("SEQUENCE:0", lines.joinToString("\r\n"))))?.get("reply") as Map<*, *>?)?.get("answer")

    @Test
    fun `an answer that never says which version it is to - its time in any zone, by a DURATION or in days, and once the event is cancelled (#804)`() {
        val uid = "zohotime-000000-1@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        assertEquals(200, invite("zohotime-000000-1", to = "bo@example.net").first)
        assertEquals(200, change("zohotime-000000-2", eventId, 0, "bo@example.net", meeting.replace("09:00", "11:00").replace("08:00", "10:00")).first)
        assertEquals("accepted", zohoSays("d1", 2_000_000_100_000, uid, "ACCEPTED", "DTSTART;TZID=Asia/Kolkata:20261222T043000", "DTEND;TZID=Asia/Kolkata:20261222T053000"))
        assertEquals("declined", zohoSays("d2", 2_000_000_200_000, uid, "DECLINED", "DTSTART:20261221T230000Z", "DURATION:PT1H"))
        // Another length, no end, and one past any date there is.
        assertNull(zohoSays("d3", 2_000_000_300_000, uid, "ACCEPTED", "DTSTART:20261221T230000Z", "DURATION:PT2H"))
        assertNull(zohoSays("d4", 2_000_000_300_000, uid, "ACCEPTED", "DTSTART:20261221T230000Z"))
        assertNull(zohoSays("d5", 2_000_000_300_000, uid, "ACCEPTED", "DTSTART:20261221T230000Z", "DURATION:P99999999999W"))
        assertEquals(listOf("bo@example.net" to "declined"), answersOf(eventId))
        // Cancelled, no one is asked again: still an answer to what they were asked, as one with a SEQUENCE is.
        assertEquals(200, cancel("zohotime-000000-3", eventId, 1).first)
        assertEquals("accepted", zohoSays("d6", 2_000_000_400_000, uid, "ACCEPTED", "DTSTART:20261221T230000Z", "DTEND:20261222T000000Z"))

        // All day, then a day longer.
        val days = "zohodays-000000-1@example.org"
        val fair = """{"summary":"Fair","date":"2026-12-26","allDay":true}"""
        assertEquals(200, invite("zohodays-000000-1", to = "bo@example.net", event = fair).first)
        assertEquals(200, change("zohodays-000000-2", OrganisedEventNode.idOf(acct, days), 0, "bo@example.net", fair.replace("\"allDay", "\"endDate\":\"2026-12-27\",\"allDay")).first)
        assertNull(zohoSays("d7", 2_000_000_100_000, days, "ACCEPTED", "DTSTART;VALUE=DATE:20261226", "DTEND;VALUE=DATE:20261227"))
        assertEquals("accepted", zohoSays("d8", 2_000_000_200_000, days, "ACCEPTED", "DTSTART;VALUE=DATE:20261226", "DTEND;VALUE=DATE:20261228"))
    }

    @Test
    fun `an answer that never says which version it is to, of a repeating event - for all of it by how it repeats too, for one date by that date's own time (#804)`() {
        val uid = "zohoweek-000000-1@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        assertEquals(200, invite("zohoweek-000000-1", to = "bo@example.net", event = weekly).first)
        val rule = "RRULE:FREQ=WEEKLY;BYDAY=TU;UNTIL="
        val first = arrayOf("DTSTART:20261221T210000Z", "DTEND:20261221T220000Z")
        // Ending sooner, at the same time: everyone is asked again. One to it as it was, or that doesn't say, isn't to this.
        assertEquals(200, change("zohoweek-000000-2", eventId, 0, "bo@example.net", weekly.replace("2027-06-29", "2027-03-30")).first)
        assertNull(zohoSays("w1", 2_000_000_100_000, uid, "ACCEPTED", *first, "${rule}20270629T135959Z"))
        assertNull(zohoSays("w2", 2_000_000_100_000, uid, "ACCEPTED", *first))
        assertEquals("accepted", zohoSays("w3", 2_000_000_100_000, uid, "ACCEPTED", *first, "${rule}20270330T125959Z"))
        // One date, not the first; and at another time than it is at.
        val jan12 = "RECURRENCE-ID:20270111T210000Z"
        assertEquals("declined", zohoSays("w4", 2_000_000_200_000, uid, "DECLINED", jan12, "DTSTART:20270111T210000Z", "DTEND:20270111T220000Z"))
        assertNull(zohoSays("w5", 2_000_000_300_000, uid, "ACCEPTED", jan12, "DTSTART:20270111T200000Z", "DTEND:20270111T210000Z"))
        // A day where a time is meant: no date of it, and nothing breaks.
        assertNull(zohoSays("w6", 2_000_000_300_000, uid, "ACCEPTED", "RECURRENCE-ID;VALUE=DATE:20270112", "DTSTART;VALUE=DATE:20270112"))
        // 5 January moved to the 6th at 10:00, Cy invited to it alone: only an answer to it there counts, for either.
        assertEquals(200, guestsOn("zohoweek-000000-3", eventId, 1, "2027-01-05", "bo@example.net, cy@example.net", moved).first)
        val jan5 = "RECURRENCE-ID:20270104T210000Z"
        val was = arrayOf(jan5, "DTSTART:20270104T210000Z", "DTEND:20270104T220000Z")
        val now = arrayOf(jan5, "DTSTART:20270105T230000Z", "DTEND:20270106T000000Z")
        for (guest in listOf("bo@example.net", "cy@example.net")) {
            assertNull(zohoSays("w7$guest", 2_000_000_400_000, uid, "ACCEPTED", *was, guest = guest), guest)
            assertEquals("tentative", zohoSays("w8$guest", 2_000_000_500_000, uid, "TENTATIVE", *now, guest = guest), guest)
        }
        // Cancelled: none to it.
        assertEquals(200, cancelDate("zohoweek-000000-4", eventId, 2, "2027-01-05").first)
        assertNull(zohoSays("w9", 2_000_000_600_000, uid, "ACCEPTED", *now))
    }

    @Test
    fun `an answer that never says which version it is to, for a date a repeating event no longer has, is to none of it (#804)`() {
        val uid = "zohogone-000000-1@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        assertEquals(200, invite("zohogone-000000-1", to = "bo@example.net", event = weekly).first)
        // At the same time and on the same weekday, but from 5 January.
        assertEquals(200, change("zohogone-000000-2", eventId, 0, "bo@example.net", weekly.replace("2026-12-22", "2027-01-05")).first)
        assertNull(zohoSays("g1", 2_000_000_100_000, uid, "DECLINED", "RECURRENCE-ID:20261228T210000Z", "DTSTART:20261228T210000Z", "DTEND:20261228T220000Z"))
        // One named by another time than it has, as when all were at 7:00 and it alone had been moved to 8:00.
        assertNull(zohoSays("g2", 2_000_000_100_000, uid, "DECLINED", "RECURRENCE-ID:20270111T200000Z", "DTSTART:20270111T210000Z", "DTEND:20270111T220000Z"))
        assertEquals("declined", zohoSays("g3", 2_000_000_100_000, uid, "DECLINED", "RECURRENCE-ID:20270111T210000Z", "DTSTART:20270111T210000Z", "DTEND:20270111T220000Z"))
        assertEquals(listOf("2027-01-11T21:00:00Z"), Organised(store, { null }).guests(store.organisedEvent(eventId)!!).single().dates.map { it.date })
    }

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

    private val weekly = meeting.replace("}", ""","repeat":{"every":"weekly","until":"2027-06-29"}}""")

    /** A guest's answer for one date of a repeating event: [id] its RECURRENCE-ID line. */
    private fun dated(uid: String, email: String, partstat: String, id: String) = reply(uid, email to partstat).replace("SEQUENCE:0", "$id\r\nSEQUENCE:0")

    @Suppress("UNCHECKED_CAST")
    private fun dates(copy: String) = (banner(copy)!!["guestAnswers"] as List<Map<String, Any?>>).map { g -> (g["dates"] as List<Map<String, String>>?).orEmpty().map { it["date"] to it["answer"] } }

    @Test
    fun `a repeating event - its REQUEST and copies say how it repeats, and it is changed and cancelled as one (#242)`() {
        val sendId = "weekly-0000000-1"
        val (status, body) = invite(sendId, event = weekly)
        assertEquals(200, status, body.toString())
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val first = sent.single().second
        assertTrue("\r\nRRULE:FREQ=WEEKLY;BYDAY=TU;UNTIL=20270629T135959Z\r\n" in first.calendar!!, first.calendar)
        assertTrue(first.subject.endsWith("(Sydney time), every week on Tuesday"), first.subject)
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", first.calendar!!, listOf("SENT"))
        val repeat = mapOf("every" to "weekly", "until" to "2027-06-29")
        val shown = banner(copy)!!
        assertEquals(listOf(repeat, repeat, true), listOf(shown["repeat"], (shown["planned"] as Map<*, *>)["repeat"], shown["recurring"]))
        // Asked again: the same version, sent once.
        assertEquals(true, invite(sendId, event = weekly, extra = ""","retry":true""").second["already"])
        message("r1", 2_000_000_100_000, "bo@example.net", reply("$sendId@example.org", "bo@example.net" to "ACCEPTED"))
        waitFor { answersOf(eventId).last().second == "accepted" }
        // Ending sooner: everyone is asked again.
        assertEquals(200, change("weekly-0000000-2", eventId, 0, "bo@example.net", weekly.replace("2027-06-29", "2027-03-30")).first)
        assertEquals(listOf("bo@example.net" to null), answersOf(eventId))
        assertEquals(200, cancel("weekly-0000000-3", eventId, 1).first)
        val gone = sent.last().second
        assertTrue("METHOD:CANCEL" in gone.calendar!! && "RRULE:FREQ=WEEKLY;BYDAY=TU;UNTIL=20270330T125959Z" in gone.calendar!!, gone.calendar)
        assertEquals(true to repeat, banner(copy)!!.let { it["cancelled"] to it["repeat"] })
        // Refused in words, nothing sent.
        val sends = sent.size
        assertEquals("The meeting stops repeating before it starts, so nothing was sent.", invite("weekly-0000000-4", event = weekly.replace("2027-06-29", "2026-12-01")).second["error"])
        assertEquals(sends, sent.size)
    }

    /** The VEVENTs of [calendar], their lines unfolded, DTSTAMP and the guests' left out. */
    private fun events(calendar: String) = calendar.replace("\r\n ", "").split("BEGIN:VEVENT\r\n").drop(1).map { e ->
        e.substringBefore("END:VEVENT").trim().split("\r\n").filter { !it.startsWith("DTSTAMP") && !it.startsWith("ATTENDEE") && !it.startsWith("ORGANIZER") && !it.startsWith("TRANSP") }
    }

    /** What [calendar]'s guests' lines say each has answered, a map for each VEVENT. */
    private fun partstats(calendar: String) = calendar.replace("\r\n ", "").split("BEGIN:VEVENT\r\n").drop(1).map { e ->
        e.lines().filter { it.startsWith("ATTENDEE") }.associate { it.trim().substringAfterLast("mailto:") to it.substringAfter("PARTSTAT=").substringBefore(';') } - "ada.lovelace@example.org"
    }

    private fun changeDate(sendId: String, eventId: String, sequence: Long, date: String, event: String, extra: String = "") =
        post("""{"to":"","subject":"","text":"","html":"","sendId":"$sendId","event":$event,"change":{"event":"$eventId","sequence":$sequence,"date":"$date"}$extra}""")

    private fun cancelDate(sendId: String, eventId: String, sequence: Long, date: String, extra: String = "") =
        post("""{"to":"","subject":"","text":"","html":"","sendId":"$sendId","cancel":{"event":"$eventId","sequence":$sequence,"date":"$date"}$extra}""")

    private val moved = """{"summary":"Planning","date":"2027-01-06","start":"10:00","end":"11:00","zone":"Australia/Sydney","location":"Room 4","note":"Bring the numbers."}"""

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `one date of a repeating event is changed, another cancelled, and the others stay as they are (#567)`() {
        val sushila = "sushila.rao@example.com"
        val bo = "bo@example.net"
        val sendId = "onedate-000000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
        message("r1", 2_000_000_100_000, bo, reply(uid, bo to "ACCEPTED"))
        message("r2", 2_000_000_110_000, sushila, dated(uid, sushila, "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000"))
        waitFor { answers(copy).last() == "accepted" && dates(copy).first().isNotEmpty() }

        // Moved: a REQUEST for that date alone, everyone asked again for it.
        assertEquals(200, changeDate("onedate-000000-2", eventId, 0, "2027-01-05", moved).first)
        val change = sent.last().second
        assertEquals("REQUEST", change.calendarMethod)
        assertEquals("\"Sushila Rao\" <$sushila>, $bo", change.to)
        assertEquals("Updated invitation: Planning @ Wed 6 Jan 2027 10:00 - 11:00 (AEDT)", change.subject)
        assertEquals("ada.lovelace@example.org has changed one date of: Planning\n\nInstead of: Tue 5 Jan 2027 8:00 - 9:00 (AEDT)\n\nWhen: Wed 6 Jan 2027 10:00 - 11:00 (AEDT)\n\nThe other dates stay as they are.\n\nWhere: Room 4\n\nGuests: ada.lovelace@example.org, Sushila Rao, $bo\n\nBring the numbers.", change.text)
        assertEquals(listOf(listOf("UID:$uid", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000", "SEQUENCE:1", "DTSTART;TZID=Australia/Sydney:20270106T100000", "DTEND;TZID=Australia/Sydney:20270106T110000",
            "SUMMARY:Planning", "LOCATION:Room 4", "DESCRIPTION:Bring the numbers.", "STATUS:CONFIRMED")), events(change.calendar!!))
        assertEquals(listOf(mapOf(sushila to "NEEDS-ACTION", bo to "NEEDS-ACTION")), partstats(change.calendar!!))
        // Asked again: the same version, sent once.
        assertEquals(true, changeDate("onedate-000000-2", eventId, 0, "2027-01-05", moved, ""","retry":true""").second["already"])
        assertEquals(2, sent.size)

        // The whole event's copy can still be changed, and says which dates are their own; answers to all of it still count.
        val whole = banner(copy)!!
        assertEquals(listOf(1, eventId, null), listOf(whole["sequence"], whole["organised"], whole["why"]))
        assertEquals("2026-12-22", (whole["planned"] as Map<*, *>)["date"])
        val own = (whole["dates"] as List<Map<String, Any?>>).filter { it["event"] != null || it["cancelled"] != null }
        assertEquals(listOf("2027-01-05", "2027-01-04T21:00:00Z", "2027-01-05T23:00:00Z", "2027-01-06T00:00:00Z"), own.single().let { listOf(it["day"], it["date"], it["start"], it["end"]) })
        assertEquals(listOf(null, "accepted"), answers(copy))
        assertEquals(emptyList(), dates(copy).first())

        // The change's own copy: that date, its answers, and the day to change again.
        val copy2 = message("s2", 2_000_000_200_000, "Ada Lovelace <ada.lovelace@example.org>", change.calendar!!, listOf("SENT"))
        val date = banner(copy2)!!
        assertEquals(listOf("2027-01-05", eventId, 1, "2027-01-05T23:00:00Z", null), listOf(date["day"], date["organised"], date["sequence"], date["start"], date["why"]))
        assertEquals(listOf(null, null), answers(copy2))
        // An answer to it as it was doesn't count; one to it as it is does, for that date alone.
        val late = message("r3", 2_000_000_300_000, bo, dated(uid, bo, "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000"))
        assertNull(banner(late))
        val maybe = message("r4", 2_000_000_310_000, bo, dated(uid, bo, "TENTATIVE", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000").replace("SEQUENCE:0", "SEQUENCE:1"))
        waitFor { answers(copy2) == listOf(null, "tentative") }
        assertEquals(listOf(null, "accepted"), answers(copy))
        // Its own banner says when that date is now, not when the series has it.
        assertEquals("2027-01-05T23:00:00Z", (banner(maybe)!!["reply"] as Map<*, *>)["date"])

        // Only its words changed: nobody is asked again, and each guest's line has their answer.
        assertEquals(200, changeDate("onedate-000000-3", eventId, 1, "2027-01-05", moved.replace("Room 4", "Room 9")).first)
        assertEquals(listOf(mapOf(sushila to "NEEDS-ACTION", bo to "TENTATIVE")), partstats(sent.last().second.calendar!!))
        assertEquals("You’ve changed this date since. The newest one is in Sent.", banner(copy2)!!["why"])
        val copy3 = message("s3", 2_000_000_400_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))
        assertEquals(listOf(null, "tentative"), answers(copy3))

        // Another cancelled: a CANCEL for it alone.
        assertEquals(200, cancelDate("onedate-000000-4", eventId, 2, "2027-01-12").first)
        val gone = sent.last().second
        assertEquals("CANCEL", gone.calendarMethod)
        assertEquals("Cancelled: Planning @ Tue 12 Jan 2027 8:00 - 9:00 (AEDT)", gone.subject)
        assertEquals("ada.lovelace@example.org has cancelled one date of: Planning\n\nWhen: Tue 12 Jan 2027 8:00 - 9:00 (AEDT)\n\nThe other dates stay as they are.\n\nWhere: Room 4", gone.text)
        assertEquals(listOf("RECURRENCE-ID;TZID=Australia/Sydney:20270112T080000", "SEQUENCE:3", "STATUS:CANCELLED"), events(gone.calendar!!).single().filter { it.startsWith("REC") || it.startsWith("SEQ") || it.startsWith("STATUS") })
        assertEquals(true, cancelDate("onedate-000000-4", eventId, 2, "2027-01-12", ""","retry":true""").second["already"])
        val copy4 = message("s4", 2_000_000_500_000, "Ada Lovelace <ada.lovelace@example.org>", gone.calendar!!, listOf("SENT"))
        assertEquals(listOf(true, eventId), banner(copy4)!!.let { listOf(it["cancelled"], it["organised"]) })
        assertEquals(false, banner(copy)!!["cancelled"])

        // Refused in words: cancelled already, no date of it, set another way, or from an older version.
        val sends = sent.size
        assertEquals("That date was cancelled, so nothing was sent.", changeDate("onedate-000000-5", eventId, 3, "2027-01-12", moved).second["error"])
        assertEquals("That isn’t a date of this event any more, so nothing was sent.", cancelDate("onedate-000000-6", eventId, 3, "2027-01-13").second["error"])
        assertEquals("One date can’t be set in another way than the event’s others, so nothing was sent.", changeDate("onedate-000000-7", eventId, 3, "2027-01-19", moved.replace("Sydney", "Perth")).second["error"])
        assertEquals("This invitation has been changed since, so nothing more was sent. Open the newest one in Sent and change it there.", cancelDate("onedate-000000-8", eventId, 0, "2027-01-19").second["error"])
        assertEquals(sends, sent.size)

        // The calendar's copy has them: the series without the one, and the other as it is now.
        val res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/organised/${enc(eventId)}/calendar")).GET().build(), HttpResponse.BodyHandlers.ofString())
        val (series, one) = events(res.body())
        assertTrue("EXDATE;TZID=Australia/Sydney:20270112T080000" in series && series.any { it.startsWith("RRULE:") } && "SEQUENCE:0" in series, "$series")
        assertTrue("RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000" in one && "LOCATION:Room 9" in one && "SEQUENCE:2" in one, "$one")

        // The whole changed in its words: the dates go along as they are.
        assertEquals(200, change("onedate-000000-9", eventId, 3, "Sushila Rao <$sushila>, $bo", weekly.replace("Bring the numbers.", "Bring lunch.")).first)
        val all = sent.last().second
        val (series2, one2) = events(all.calendar!!)
        assertTrue("EXDATE;TZID=Australia/Sydney:20270112T080000" in series2 && "DESCRIPTION:Bring lunch." in series2 && "SEQUENCE:4" in series2, "$series2")
        assertTrue("DESCRIPTION:Bring the numbers." in one2 && "DTSTART;TZID=Australia/Sydney:20270106T100000" in one2 && "SEQUENCE:4" in one2, "$one2")
        assertEquals(listOf(mapOf(sushila to "NEEDS-ACTION", bo to "ACCEPTED"), mapOf(sushila to "NEEDS-ACTION", bo to "TENTATIVE")), partstats(all.calendar!!))
        assertTrue("\n\nExcept:\nTue 5 Jan 2027: now Wed 6 Jan 2027 10:00 - 11:00 (AEDT)\nTue 12 Jan 2027: cancelled\n\n" in all.text, all.text)
        assertEquals("You’ve changed this invitation since. The newest one is in Sent.", banner(copy)!!["why"])
        val copy5 = message("s5", 2_000_000_600_000, "Ada Lovelace <ada.lovelace@example.org>", all.calendar!!, listOf("SENT"))
        assertEquals(listOf(null, "accepted"), answers(copy5))
        assertEquals(listOf(null, "tentative"), answers(copy3))

        // Moved as a whole: every date follows, and everyone is asked again.
        assertEquals(200, change("onedate-00000-10", eventId, 4, "Sushila Rao <$sushila>, $bo", weekly.replace("08:00", "08:30")).first)
        val last = sent.last().second
        assertEquals(1, events(last.calendar!!).size)
        assertTrue("EXDATE" !in last.calendar!! && "Except" !in last.text, last.calendar)
        assertEquals("You’ve changed the whole event since. The newest invitation is in Sent.", banner(copy3)!!["why"])
        assertNull(store.organisedEvent(eventId)!!.dates)
    }

    private fun endFrom(sendId: String, eventId: String, sequence: Long, date: String, extra: String = "") =
        post("""{"to":"","subject":"","text":"","html":"","sendId":"$sendId","cancel":{"event":"$eventId","sequence":$sequence,"date":"$date","after":true}$extra}""")

    @Test
    fun `a repeating event cancelled from a date on - it ends the date before, nobody is asked again, and what was said of the dates left stays (#617)`() {
        val sushila = "sushila.rao@example.com"
        val bo = "bo@example.net"
        val sendId = "endfrom-000000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
        // 29 December and 26 January changed on their own, 5 January and 2 February cancelled.
        assertEquals(200, changeDate("endfrom-000000-2", eventId, 0, "2026-12-29", moved.replace("2027-01-06", "2026-12-30")).first)
        val early = message("s2", 2_000_000_010_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))
        assertEquals(200, changeDate("endfrom-000000-3", eventId, 1, "2027-01-26", moved.replace("2027-01-06", "2027-01-27")).first)
        val late = message("s3", 2_000_000_020_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))
        assertEquals(200, cancelDate("endfrom-000000-4", eventId, 2, "2027-01-05").first)
        assertEquals(200, cancelDate("endfrom-000000-5", eventId, 3, "2027-02-02").first)
        message("r1", 2_000_000_100_000, bo, reply(uid, bo to "ACCEPTED"))
        message("r2", 2_000_000_110_000, sushila, dated(uid, sushila, "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270112T080000"))
        message("r3", 2_000_000_120_000, bo, dated(uid, bo, "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270119T080000"))
        waitFor { answers(copy).last() == "accepted" && dates(copy).all { it.isNotEmpty() } }

        assertEquals(200, endFrom("endfrom-000000-6", eventId, 4, "2027-01-19").first)
        val ended = sent.last().second
        assertEquals("REQUEST" to "\"Sushila Rao\" <$sushila>, $bo", ended.calendarMethod to ended.to)
        assertEquals("Cancelled from Tue 19 Jan 2027: Planning @ Tue 22 Dec 2026 8:00 - 9:00 (Sydney time), every week on Tuesday", ended.subject)
        assertEquals("ada.lovelace@example.org has cancelled, from Tue 19 Jan 2027 on: Planning\n\nWhen: Tue 22 Dec 2026 8:00 - 9:00 (Sydney time)\n\nRepeats: every week on Tuesday, until Tue 12 Jan 2027\n\n" +
            "Except:\nTue 29 Dec 2026: now Wed 30 Dec 2026 10:00 - 11:00 (AEDT)\nTue 5 Jan 2027: cancelled\n\nThe dates before that stay as they are.\n\nWhere: Room 4\n\nGuests: ada.lovelace@example.org, Sushila Rao, $bo\n\nBring the numbers.", ended.text)
        val (series, one) = events(ended.calendar!!).also { assertEquals(2, it.size) }
        assertTrue("RRULE:FREQ=WEEKLY;BYDAY=TU;UNTIL=20270112T125959Z" in series && "SEQUENCE:5" in series && "EXDATE;TZID=Australia/Sydney:20270105T080000" in series && series.count { it.startsWith("EXDATE") } == 1, "$series")
        assertTrue("RECURRENCE-ID;TZID=Australia/Sydney:20261229T080000" in one, "$one")
        assertEquals("ACCEPTED", partstats(ended.calendar!!).first()[bo])
        // Asked again: the same version, sent once.
        val went = sent.size
        assertEquals(true, endFrom("endfrom-000000-6", eventId, 4, "2027-01-19", ""","retry":true""").second["already"])
        assertEquals(went, sent.size)

        // Its copy in Sent: the answers for the dates left, and no date after.
        val copy2 = message("s4", 2_000_000_200_000, "Ada Lovelace <ada.lovelace@example.org>", ended.calendar!!, listOf("SENT"))
        assertEquals(listOf(null, "accepted"), answers(copy2))
        assertEquals(listOf(listOf("2027-01-11T21:00:00Z" to "declined"), emptyList()), dates(copy2))
        val offered = (banner(copy2)!!["dates"] as List<*>).map { (it as Map<*, *>)["day"] as String }
        assertTrue(offered.containsAll(listOf("2026-12-29", "2027-01-05")) && offered.all { it <= "2027-01-12" }, "$offered")
        assertEquals("You’ve changed this invitation since. The newest one is in Sent.", banner(copy)!!["why"])
        // The copies of single dates' own changes: the one left as it was, the one gone cancelled.
        assertEquals(listOf(false, "2026-12-29"), banner(early)!!.let { listOf(it["cancelled"], it["day"]) })
        assertEquals(true, banner(late)!!["cancelled"])
        // An answer for a date gone doesn't count; one for all of it, to an earlier version, does.
        assertNull(banner(message("r4", 2_000_000_300_000, sushila, dated(uid, sushila, "ACCEPTED", "RECURRENCE-ID;TZID=Australia/Sydney:20270126T080000"))))
        message("r5", 2_000_000_310_000, sushila, reply(uid, sushila to "TENTATIVE"))
        waitFor { answers(copy2) == listOf("tentative", "accepted") }
        assertEquals("That isn’t a date of this event any more, so nothing was sent.", endFrom("endfrom-000000-7", eventId, 5, "2027-01-19").second["error"])
        // The next change isn't said as this was.
        assertEquals(200, change("endfrom-000000-8", eventId, 5, "Sushila Rao <$sushila>, $bo", weekly.replace("2027-06-29", "2027-01-12").replace("Room 4", "Room 9")).first)
        assertTrue(sent.last().second.subject.startsWith("Updated invitation: ") && sent.last().second.text.startsWith("ada.lovelace@example.org has changed: "), sent.last().second.text)
    }

    @Test
    fun `cancelled from its first date on, or with every date before cancelled - the whole event is cancelled (#617)`() {
        for (n in 1..2) {
            val sendId = "endall-0000000-$n"
            assertEquals(200, invite(sendId, event = weekly).first)
            val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
            if (n == 2) assertEquals(200, cancelDate("endall-0000-1st-$n", eventId, 0, "2026-12-22").first)
            val (from, sequence) = if (n == 1) "2026-12-22" to 0L else "2026-12-29" to 1L
            assertEquals(200, endFrom("endall-0000-end-$n", eventId, sequence, from).first)
            assertEquals("CANCEL", sent.last().second.calendarMethod)
            assertTrue(sent.last().second.text.startsWith("ada.lovelace@example.org has cancelled: Planning"), sent.last().second.text)
            val went = sent.size
            assertEquals(true, endFrom("endall-0000-end-$n", eventId, sequence, from, ""","retry":true""").second["already"])
            assertEquals(went, sent.size)
            assertEquals("This event was cancelled, so nothing was sent.", endFrom("endall-0000-too-$n", eventId, sequence + 1, "2027-01-05").second["error"])
        }
    }

    @Test
    fun `an all-day event that ends after so many times, cancelled from a date on (#617)`() {
        val sendId = "endday-0000000-1"
        assertEquals(200, invite(sendId, event = """{"summary":"Stocktake","date":"2026-12-31","allDay":true,"repeat":{"every":"monthlyLast","times":4}}""").first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, endFrom("endday-0000000-2", eventId, 0, "2027-02-25").first)
        val rule = events(sent.last().second.calendar!!).single().single { it.startsWith("RRULE") }
        assertTrue("UNTIL=20270128" in rule && "COUNT" !in rule, rule)
        assertEquals(0, store.organisedEvent(eventId)!!.askedAt)
    }

    @Test
    fun `cancelled from a date on, and it may have gone, or after a version that may have - said as all of it, and everyone asked again (#617)`() {
        val sendId = "endlost-000000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        lose = { true }
        assertEquals(true, endFrom("endlost-000000-2", eventId, 0, "2027-01-19").second["uncertain"])
        lose = { false }
        // The same press again is the same version.
        assertEquals(200, endFrom("endlost-000000-2", eventId, 0, "2027-01-19", ""","retry":true,"anyway":true""").first)
        assertTrue(sent.last().second.subject.startsWith("Cancelled from Tue 19 Jan 2027: ") && "SEQUENCE:1" in events(sent.last().second.calendar!!).single())
        assertEquals(1L to 0L, store.organisedEvent(eventId)!!.let { it.sequence to it.askedAt })
        // Another that may have gone, then a later date chosen instead: those who had that one have more dates again.
        lose = { true }
        assertEquals(true, endFrom("endlost-000000-3", eventId, 1, "2026-12-29").second["uncertain"])
        lose = { false }
        assertEquals(200, endFrom("endlost-000000-4", eventId, 1, "2027-01-12").first)
        val all = sent.last().second
        assertTrue(all.text.startsWith("ada.lovelace@example.org has changed: Planning") && "until Tue 5 Jan 2027" in all.text, all.text)
        assertEquals(3L to 3L, store.organisedEvent(eventId)!!.let { it.sequence to it.askedAt })
    }

    @Test
    fun `cancelled from a date on after a change of the place that may have gone - said as all of it, as that one's place isn't this one's, answers kept (#617)`() {
        val sendId = "endplace-00000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        lose = { true }
        assertEquals(true, change("endplace-00000-2", eventId, 0, "Sushila Rao <sushila.rao@example.com>, bo@example.net", weekly.replace("Room 4", "Room 9")).second["uncertain"])
        lose = { false }
        assertEquals(200, endFrom("endplace-00000-3", eventId, 0, "2027-01-19").first)
        val all = sent.last().second
        assertTrue(all.subject.startsWith("Updated invitation: ") && all.text.startsWith("ada.lovelace@example.org has changed: Planning") && "stay as they are" !in all.text && "Where: Room 4" in all.text, all.text)
        assertEquals(2L to 0L, store.organisedEvent(eventId)!!.let { it.sequence to it.askedAt })
    }

    @Test
    fun `cancelled from a date on, one of those gone having been moved to before it - its words say that one is cancelled too, the same on every try (#617)`() {
        val sendId = "endmoved-00000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        // 19 January now on the 11th; 26 January on the 27th; 12 January, which stays, on the 28th.
        for ((n, days) in listOf("2027-01-19" to "2027-01-11", "2027-01-26" to "2027-01-27", "2027-01-12" to "2027-01-28").withIndex()) {
            assertEquals(200, changeDate("endmoved-0000$n-2", eventId, n.toLong(), days.first, moved.replace("2027-01-06", days.second)).first)
        }
        val tried = mutableListOf<SendRequest>()
        lose = { tried += it; true }
        assertEquals(true, endFrom("endmoved-00000-3", eventId, 3, "2027-01-19").second["uncertain"])
        lose = { false }
        assertEquals(200, endFrom("endmoved-00000-3", eventId, 3, "2027-01-19", ""","retry":true,"anyway":true""").first)
        val ended = sent.last().second
        assertTrue("\n\nExcept:\nTue 12 Jan 2027: now Thu 28 Jan 2027 10:00 - 11:00 (AEDT)\n\nCancelled too:\nTue 19 Jan 2027: was moved to Mon 11 Jan 2027 10:00 - 11:00 (AEDT)\n\nThe dates before that stay as they are.\n\n" in ended.text, ended.text)
        assertEquals(tried.single().let { listOf(it.subject, it.text, it.html, it.calendar) }, ended.let { listOf(it.subject, it.text, it.html, it.calendar) })
        assertEquals(2, events(ended.calendar!!).size)
    }

    @Test
    fun `cancelled from a date on after a version that may have gone, one of those gone having been moved to before it - said as all of it, and that one cancelled (#617)`() {
        val sendId = "endlostmv-0000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, changeDate("endlostmv-0000-2", eventId, 0, "2027-01-19", moved.replace("2027-01-06", "2027-01-11")).first)
        lose = { true }
        assertEquals(true, change("endlostmv-0000-3", eventId, 1, "Sushila Rao <sushila.rao@example.com>, bo@example.net", weekly.replace("Room 4", "Room 9")).second["uncertain"])
        lose = { false }
        assertEquals(200, endFrom("endlostmv-0000-4", eventId, 1, "2027-01-19").first)
        val all = sent.last().second
        assertTrue(all.text.startsWith("ada.lovelace@example.org has changed: Planning") && "\n\nCancelled:\nTue 19 Jan 2027: was moved to Mon 11 Jan 2027 10:00 - 11:00 (AEDT)\n\n" in all.text, all.text)
        assertEquals(1, events(all.calendar!!).size)
        // The next change has nothing of it.
        assertEquals(200, change("endlostmv-0000-5", eventId, 3, "Sushila Rao <sushila.rao@example.com>, bo@example.net", weekly.replace("2027-06-29", "2027-01-12").replace("Room 4", "Room 9")).first)
        assertTrue("Cancelled" !in sent.last().second.text, sent.last().second.text)
    }

    @Test
    fun `cancelled from a date on, then from an earlier one, a date left moved, and dates added again - each as it is, and one taken off and not told yet is told (#617)`() {
        val sushila = "sushila.rao@example.com"
        val sendId = "endtwice-00000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        assertEquals(200, changeDate("endtwice-00000-2", eventId, 0, "2027-01-12", moved.replace("2027-01-06", "2027-01-13")).first)
        val own = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))
        refuse = { it.calendarMethod == "CANCEL" }
        assertEquals(502, change("endtwice-00000-3", eventId, 1, "Sushila Rao <$sushila>", weekly).first)
        refuse = { false }
        assertEquals(200, endFrom("endtwice-00000-4", eventId, 2, "2027-01-19").first)
        assertEquals(listOf("REQUEST" to "\"Sushila Rao\" <$sushila>", "CANCEL" to "bo@example.net"), sent.takeLast(2).map { it.second.calendarMethod to it.second.to })
        assertNull(store.organisedEvent(eventId)!!.untold)
        message("r1", 2_000_000_100_000, sushila, reply(uid, sushila to "ACCEPTED"))
        waitFor { Organised(store, { null }).guests(store.organisedEvent(eventId)!!).single().answer == "accepted" }
        assertEquals(false, banner(own)!!["cancelled"])

        assertEquals(200, endFrom("endtwice-00000-5", eventId, 3, "2027-01-12").first)
        val again = sent.last().second
        assertTrue(again.subject.startsWith("Cancelled from Tue 12 Jan 2027: ") && "until Tue 5 Jan 2027" in again.text && "Except" !in again.text && "Cancelled too" !in again.text, again.text)
        assertEquals(listOf(mapOf(sushila to "ACCEPTED")), partstats(again.calendar!!))
        assertEquals(true, banner(own)!!["cancelled"])

        // One date left moved: that date alone, and the series still ends.
        assertEquals(200, changeDate("endtwice-00000-6", eventId, 4, "2027-01-05", moved).first)
        assertTrue(sent.last().second.text.startsWith("ada.lovelace@example.org has changed one date of: Planning"), sent.last().second.text)
        assertTrue("UNTIL=20270105T125959Z" in store.organisedEvent(eventId)!!.calendar.replace("\r\n ", ""))

        // It goes on for longer again: everyone is asked again, and an answer for a date it has again counts.
        assertEquals(200, change("endtwice-00000-7", eventId, 5, "Sushila Rao <$sushila>", weekly).first)
        assertEquals(6L to 6L, store.organisedEvent(eventId)!!.let { it.sequence to it.askedAt })
        assertEquals(listOf(mapOf(sushila to "NEEDS-ACTION")), partstats(sent.last().second.calendar!!))
        assertEquals("You’ve changed the whole event since. The newest invitation is in Sent.", banner(own)!!["why"])
        message("r2", 2_000_000_200_000, sushila, dated(uid, sushila, "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270119T080000").replace("SEQUENCE:0", "SEQUENCE:6"))
        waitFor { Organised(store, { null }).guests(store.organisedEvent(eventId)!!).single().dates.map { it.answer } == listOf("declined") }
    }

    @Test
    fun `cancelled from a date on, on the 31st of the months that have one, west of Greenwich, the clocks changed since - an answer for a date gone, come meanwhile, isn't kept (#617)`() {
        val sendId = "endmonth-00000-1"
        assertEquals(200, invite(sendId, event = """{"summary":"Close","date":"2027-01-31","start":"20:00","end":"21:00","zone":"America/New_York","repeat":{"every":"monthly"}}""").first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        fun said() = Organised(store, { null }).guests(store.organisedEvent(eventId)!!).last().dates.map { it.date }
        refuse = {
            message("r1", 2_000_000_100_000, "bo@example.net", dated(uid, "bo@example.net", "DECLINED", "RECURRENCE-ID;TZID=America/New_York:20270331T200000"))
            message("r2", 2_000_000_110_000, "bo@example.net", dated(uid, "bo@example.net", "DECLINED", "RECURRENCE-ID;TZID=America/New_York:20270531T200000"))
            waitFor { said().size == 2 }
            false
        }
        assertEquals(200, endFrom("endmonth-00000-2", eventId, 0, "2027-05-31").first)
        assertTrue("RRULE:FREQ=MONTHLY;BYMONTHDAY=31;UNTIL=20270401T035959Z" in events(sent.last().second.calendar!!).single(), sent.last().second.calendar)
        assertEquals(listOf("2027-04-01T00:00:00Z"), said())
        val copy = message("s1", 2_000_000_200_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))
        assertEquals("2027-03-31", ((banner(copy)!!["planned"] as Map<*, *>)["repeat"] as Map<*, *>)["until"])
    }

    private fun changeFrom(sendId: String, eventId: String, sequence: Long, date: String, event: String, to: String = "Sushila Rao <sushila.rao@example.com>, bo@example.net", extra: String = "") =
        post("""{"to":"$to","subject":"","text":"","html":"","sendId":"$sendId","event":$event,"change":{"event":"$eventId","sequence":$sequence,"date":"$date","after":true}$extra}""")

    /** [weekly] from [date] on. */
    private fun weeklyFrom(date: String) = weekly.replace("2026-12-22", date)

    @Test
    fun `a repeating event changed from a date on - it ends before it, and a new invitation goes on (#618)`() {
        val bo = "bo@example.net"
        val sendId = "splitat-000000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        assertEquals(200, cancelDate("splitat-000000-2", eventId, 0, "2026-12-29").first)
        assertEquals(200, changeDate("splitat-000000-3", eventId, 1, "2027-01-26", moved.replace("2027-01-06", "2027-01-27")).first)
        assertEquals(200, cancelDate("splitat-000000-4", eventId, 2, "2027-02-02").first)
        message("r1", 2_000_000_100_000, bo, reply(uid, bo to "ACCEPTED"))
        waitFor { answersOf(eventId).last().second == "accepted" }
        sent.clear()

        // Another room, for Bo alone, from 19 January.
        val (status, body) = changeFrom("splitat-000000-5", eventId, 3, "2027-01-19", weeklyFrom("2027-01-19").replace("Room 4", "Room 9"), bo)
        assertEquals(200, status, "$body")
        val (ended, new) = sent.map { it.second }.also { assertEquals(2, it.size) }
        assertEquals("REQUEST" to "\"Sushila Rao\" <sushila.rao@example.com>, $bo", ended.calendarMethod to ended.to)
        assertTrue(ended.subject.startsWith("Changed from Tue 19 Jan 2027: Planning @ Tue 22 Dec 2026"), ended.subject)
        assertTrue(ended.text.startsWith("ada.lovelace@example.org has changed, from Tue 19 Jan 2027 on: Planning\n\n") && "until Tue 12 Jan 2027\n\nExcept:\nTue 29 Dec 2026: cancelled\n\n" in ended.text &&
            "\n\nThose invited to the dates from Tue 19 Jan 2027 on get a new invitation.\n\nWhere: Room 4" in ended.text, ended.text)
        assertTrue("RRULE:FREQ=WEEKLY;BYDAY=TU;UNTIL=20270112T125959Z" in events(ended.calendar!!).single() && "UID:$uid" in events(ended.calendar!!).single(), ended.calendar)
        assertEquals("ACCEPTED", partstats(ended.calendar!!).single()[bo])
        // The new one: its own UID, everyone asked, and the dates changed on their own from there on kept.
        assertEquals("REQUEST" to bo, new.calendarMethod to new.to)
        assertTrue(new.subject.startsWith("Invitation: Planning @ Tue 19 Jan 2027"), new.subject)
        assertTrue("\n\nThis continues the earlier series “Planning”, which ends before Tue 19 Jan 2027.\n\nBring the numbers." in new.text, new.text)
        val (series, one) = events(new.calendar!!).also { assertEquals(2, it.size) }
        assertTrue("UID:splitat-000000-5@example.org" in series && "SEQUENCE:0" in series && "LOCATION:Room 9" in series && "EXDATE;TZID=Australia/Sydney:20270202T080000" in series && series.count { it.startsWith("EXDATE") } == 1, "$series")
        assertTrue("RECURRENCE-ID;TZID=Australia/Sydney:20270126T080000" in one && "SEQUENCE:0" in one, "$one")
        assertEquals(setOf("NEEDS-ACTION"), partstats(new.calendar!!).flatMap { it.values }.toSet())
        val newId = OrganisedEventNode.idOf(acct, "splitat-000000-5@example.org")
        assertEquals(newId, body["event"])

        // Asked again: both sent once.
        assertEquals(true, changeFrom("splitat-000000-5", eventId, 3, "2027-01-19", weeklyFrom("2027-01-19").replace("Room 4", "Room 9"), bo, ""","retry":true""").second["already"])
        assertEquals(2, sent.size)

        // Each says the other, and a later change of either keeps that.
        val oldCopy = message("s1", 2_000_000_200_000, "Ada Lovelace <ada.lovelace@example.org>", ended.calendar!!, listOf("SENT"))
        val newCopy = message("s2", 2_000_000_200_001, "Ada Lovelace <ada.lovelace@example.org>", new.calendar!!, listOf("SENT"))
        assertEquals(listOf(null, "2027-01-19"), banner(oldCopy)!!.let { listOf(it["goesOnFrom"], it["goesOnIn"]) })
        assertEquals(listOf("2027-01-19", null), banner(newCopy)!!.let { listOf(it["goesOnFrom"], it["goesOnIn"]) })
        assertEquals(listOf(null, "accepted"), answers(oldCopy))
        assertEquals(200, change("splitat-000000-6", newId, 0, bo, weeklyFrom("2027-01-19").replace("Room 4", "Room 2")).first)
        assertEquals("2027-01-19", store.organisedEvent(newId)!!.goesOnFrom?.substringAfter("\"day\":\"")?.substringBefore('"'))
        // A later change of the first isn't said as this was.
        assertEquals(200, change("splitat-000000-7", eventId, 4, bo, weekly.replace("2027-06-29", "2027-01-12").replace("Room 4", "Room 3")).first)
        val later = sent.dropLast(1).last().second
        assertTrue(later.text.startsWith("ada.lovelace@example.org has changed: ") && "get a new invitation" !in later.text, later.text)
    }

    @Test
    fun `changed from a date on, and only the first of its two mails went - said so, and Send again sends the other alone (#618)`() {
        for ((n, how) in listOf("refused", "lost").withIndex()) {
            val sendId = "halfway-0000-$n-1"
            assertEquals(200, invite(sendId, event = weekly).first)
            val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
            assertEquals(200, cancelDate("halfway-0000-$n-2", eventId, 0, "2027-02-02").first)
            sent.clear()
            val second = { r: SendRequest -> r.subject.startsWith("Invitation: ") }
            if (how == "refused") refuse = second else lose = second
            val event = weeklyFrom("2027-01-19").replace("08:00", "08:30")
            val (status, body) = changeFrom("halfway-0000-$n-3", eventId, 1, "2027-01-19", event)
            refuse = { false }
            lose = { false }
            assertEquals(502 to true, status to body["uncertain"], "$body")
            assertTrue((body["error"] as String).startsWith("Guests have been told that the event ends before Tue 19 Jan 2027, but the new invitation"), "$body")
            assertNull(store.organisedEvent(eventId)!!.goesOnIn)
            // Given up now, its banner still says that guests wait for one.
            val copy = message("half$n", 2_000_000_300_000 + n, "Ada Lovelace <ada.lovelace@example.org>", sent.first { it.second.subject.startsWith("Changed from ") }.second.calendar!!, listOf("SENT"))
            assertEquals("2027-01-19", banner(copy)!!["goesOnUnsent"])
            // Edited meanwhile, back to the time it was at: the date cancelled on its own is still known.
            assertEquals(200, changeFrom("halfway-0000-$n-3", eventId, 1, "2027-01-19", weeklyFrom("2027-01-19"), extra = ""","retry":true,"anyway":true""").first)
            assertEquals(1, sent.count { it.second.subject.startsWith("Changed from ") })
            assertTrue("EXDATE;TZID=Australia/Sydney:20270202T080000" in sent.last().second.calendar!!.replace("\r\n ", ""), sent.last().second.calendar)
            assertNotNull(store.organisedEvent(eventId)!!.goesOnIn)
            assertNull(banner(copy)!!["goesOnUnsent"])
        }
    }

    @Test
    fun `changed from a date on, and the first of its two mails didn't go - nothing more is sent, and the event is as it was (#618)`() {
        val sendId = "nohalf-0000000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        sent.clear()
        refuse = { true }
        val (status, body) = changeFrom("nohalf-0000000-2", eventId, 0, "2027-01-19", weeklyFrom("2027-01-19"))
        refuse = { false }
        assertEquals(502 to null, status to body["uncertain"], "$body")
        // What can't be sent is refused before either goes.
        assertEquals(400, changeFrom("nohalf-0000000-3", eventId, 0, "2027-01-19", weeklyFrom("2027-01-19").replace("09:00", "07:00")).first)
        assertEquals(0 to 0L, sent.size to store.organisedEvent(eventId)!!.sequence)
    }

    @Test
    fun `changed from a date on, one an earlier change took off still not told - the new invitation goes too, and Send again tells only them (#618)`() {
        val sushila = "Sushila Rao <sushila.rao@example.com>"
        val sendId = "splitowed-0000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        refuse = { it.calendarMethod == "CANCEL" }
        assertEquals(502, change("splitowed-0000-2", eventId, 0, sushila, weekly).first)
        sent.clear()
        val (status, body) = changeFrom("splitowed-0000-3", eventId, 1, "2027-01-19", weeklyFrom("2027-01-19"), sushila)
        refuse = { false }
        assertEquals(502 to true, status to body["uncertain"], "$body")
        assertTrue((body["error"] as String).startsWith("The change was sent, but Mail couldn't tell those you took off"), "$body")
        assertEquals(listOf("Changed from", "Invitation: "), sent.map { it.second.subject.take(12) })
        assertNotNull(store.organisedEvent(eventId)!!.goesOnIn)
        assertEquals(200, changeFrom("splitowed-0000-3", eventId, 1, "2027-01-19", weeklyFrom("2027-01-19"), sushila, ""","retry":true""").first)
        assertEquals("CANCEL" to "bo@example.net", sent.drop(2).single().second.let { it.calendarMethod to it.to })
    }

    @Test
    fun `changed from a date on, the keyring locked before its second mail, then that one lost, then edited - each said as it is (#618)`() {
        val sendId = "splitlock-0000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val press = "splitlock-0000-2"
        val newId = OrganisedEventNode.idOf(acct, "$press@example.org")
        val event = weeklyFrom("2027-01-19")
        fun again(event: String, to: String = "Sushila Rao <sushila.rao@example.com>, bo@example.net") = changeFrom(press, eventId, 0, "2027-01-19", event, to, ""","retry":true""")
        val half = "Guests have been told that the event ends before Tue 19 Jan 2027"
        val second = { r: SendRequest -> !r.subject.startsWith("Changed from ") }
        sent.clear()
        // Never held for the keyring, as one of which nothing has gone.
        lock = second
        val locked = changeFrom(press, eventId, 0, "2027-01-19", event)
        lock = { false }
        assertEquals(listOf(true, null, null), listOf("uncertain", "locked", "keyring").map { locked.second[it] })
        assertTrue((locked.second["error"] as String).let { it.startsWith(half) && it.endsWith("Unlock it, then try again. Send again sends only what is missing.") }, "$locked")
        // What can't be sent now isn't said as nothing sent.
        val refused = again(event.replace("09:00", "07:00")).second
        assertEquals("The meeting ends before it starts, so nothing more was sent." to true, refused["error"] to refused["uncertain"])
        lose = second
        assertNull(again(event).second["looked"])
        // Looked for and not found: Send again may send it twice, and nothing says otherwise.
        val looked = again(event).second
        lose = { false }
        assertEquals(true, looked["looked"])
        assertTrue((looked["error"] as String).let { it.startsWith(half) && it.endsWith("a second time if it did.") }, "$looked")
        // Edited, Bo taken off: it goes, and only telling him fails. It isn't said not to have gone.
        refuse = { it.calendarMethod == "CANCEL" }
        val edited = again(event.replace("Room 4", "Room 9"), "sushila.rao@example.com").second
        assertTrue((edited["error"] as String).startsWith("The change was sent, but "), "$edited")
        assertNotNull(store.organisedEvent(eventId)!!.goesOnIn)
        // Nor when a later edit can't go.
        refuse = second
        val later = again(event.replace("Room 4", "Room 2"), "sushila.rao@example.com").second
        assertTrue((later["error"] as String).startsWith("Your changes couldn't be sent. "), "$later")
        refuse = { false }
        assertEquals(200, again(event.replace("Room 4", "Room 2"), "sushila.rao@example.com").first)
        assertEquals(1, sent.count { !second(it.second) })
        val kept = store.organisedEvent(newId)!!
        assertTrue("LOCATION:Room 2" in kept.calendar && "This continues the earlier series" in kept.calendar && kept.goesOnFrom != null, kept.calendar)
    }

    @Test
    fun `changed from a date on, then either half again - each says what it goes on from and in, and that once (#618)`() {
        val sendId = "splittwo-00000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        fun idOf(press: String) = OrganisedEventNode.idOf(acct, "$press@example.org")
        fun days(id: String) = store.organisedEvent(id)!!.let { e -> Organised(store, { null }).let { listOf(it.linkedDay(e.goesOnFrom), it.linkedDay(e.goesOnIn)) } }
        assertEquals(200, changeFrom("splittwo-00000-2", eventId, 0, "2027-02-16", weeklyFrom("2027-02-16")).first)
        // The new one, its description as its window has it.
        val note = "This continues the earlier series “Planning”, which ends before Tue 16 Feb 2027.\\n\\nBring the numbers."
        assertEquals(200, changeFrom("splittwo-00000-3", idOf("splittwo-00000-2"), 0, "2027-03-16", weeklyFrom("2027-03-16").replace("Bring the numbers.", note)).first)
        val third = sent.last().second.text
        assertTrue("\n\nThis continues the earlier series “Planning”, which ends before Tue 16 Mar 2027.\n\nBring the numbers." in third && "16 Feb" !in third, third)
        // The first one, from an earlier date: what goes on from there goes on in the one there was.
        assertEquals(200, changeFrom("splittwo-00000-4", eventId, 1, "2027-01-19", weeklyFrom("2027-01-19").replace("2027-06-29", "2027-02-09")).first)
        assertEquals(listOf(null, "2027-01-19"), days(eventId))
        assertEquals(listOf("2027-01-19", "2027-02-16"), days(idOf("splittwo-00000-4")))
        assertEquals(listOf("2027-02-16", "2027-03-16"), days(idOf("splittwo-00000-2")))
        assertEquals(listOf("2027-03-16", null), days(idOf("splittwo-00000-3")))
    }

    private fun sentCopy(id: String, at: Long) = message(id, 2_000_000_000_000 + at, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))

    @Test
    fun `changed from a date on, the copies of single dates' own changes - one that goes on in the new invitation isn't called cancelled (#618)`() {
        val sendId = "splitcopy-0000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, changeDate("splitcopy-0000-2", eventId, 0, "2027-01-12", moved.replace("2027-01-06", "2027-01-13")).first)
        val before = sentCopy("s1", 1)
        assertEquals(200, changeDate("splitcopy-0000-3", eventId, 1, "2027-01-26", moved.replace("2027-01-06", "2027-01-27")).first)
        val after = sentCopy("s2", 2)
        assertEquals(200, cancelDate("splitcopy-0000-4", eventId, 2, "2027-02-02").first)
        val cancelled = sentCopy("s3", 3)
        fun said() = listOf(before, after, cancelled).map { banner(it)!!["cancelled"] }
        refuse = { it.subject.startsWith("Invitation: ") }
        assertEquals(502, changeFrom("splitcopy-0000-5", eventId, 3, "2027-01-19", weeklyFrom("2027-01-19")).first)
        refuse = { false }
        assertEquals(listOf<Any?>(false, false, true), said())
        assertEquals(200, changeFrom("splitcopy-0000-5", eventId, 3, "2027-01-19", weeklyFrom("2027-01-19"), extra = ""","retry":true""").first)
        assertEquals(listOf<Any?>(false, false, true), said())
        assertEquals("You’ve changed the whole event since. The newest invitation is in Sent.", banner(after)!!["why"])
        // One before it is, cancelled with all after an earlier date since.
        assertEquals(200, endFrom("splitcopy-0000-6", eventId, 4, "2027-01-05").first)
        assertEquals(listOf<Any?>(true, false, true), said())
    }

    @Test
    fun `changed from a date on after a version that may have gone - said as a change of the whole, with the new invitation to come and a date moved to before it (#618)`() {
        val sendId = "splitunsure-00-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, changeDate("splitunsure-00-2", eventId, 0, "2027-01-26", moved).first)
        lose = { true }
        assertEquals(true, change("splitunsure-00-3", eventId, 1, "bo@example.net", weekly.replace("Room 4", "Room 9")).second["uncertain"])
        lose = { false }
        sent.clear()
        assertEquals(200, changeFrom("splitunsure-00-4", eventId, 1, "2027-01-19", weeklyFrom("2027-01-19")).first)
        val (ended, new) = sent.map { it.second }.also { assertEquals(2, it.size) }
        assertTrue(ended.subject.startsWith("Updated invitation: Planning") && ended.text.startsWith("ada.lovelace@example.org has changed: Planning"), ended.text)
        assertTrue("\n\nNo longer in this series:\nTue 26 Jan 2027: was moved to Wed 6 Jan 2027 10:00 - 11:00 (AEDT)\n\n" in ended.text && "\n\nThose invited to the dates from Tue 19 Jan 2027 on get a new invitation.\n\n" in ended.text, ended.text)
        assertTrue("SEQUENCE:3" in events(ended.calendar!!).single(), ended.calendar)
        assertTrue("RECURRENCE-ID;TZID=Australia/Sydney:20270126T080000" in events(new.calendar!!).last(), new.calendar)
    }

    @Test
    fun `changed from a date on, then given dates past it again - it isn't said to go on elsewhere, nor when changed from there again and the new invitation doesn't go (#618)`() {
        val sendId = "splitlonger-00-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        fun said(id: String) = banner(id)!!.let { listOf(it["goesOnIn"], it["goesOnUnsent"]) }
        assertEquals(200, changeFrom("splitlonger-00-2", eventId, 0, "2027-01-19", weeklyFrom("2027-01-19")).first)
        assertEquals(200, change("splitlonger-00-3", eventId, 1, "bo@example.net", weekly).first)
        // Bo alone is left: the last mail tells the other.
        sent.removeLast()
        assertEquals(listOf(null, null), said(sentCopy("s1", 1)))
        refuse = { it.subject.startsWith("Invitation: ") }
        assertEquals(502, changeFrom("splitlonger-00-4", eventId, 2, "2027-01-19", weeklyFrom("2027-01-19"), "bo@example.net").first)
        refuse = { false }
        assertEquals(listOf<Any?>(null, "2027-01-19"), said(sentCopy("s2", 2)))
    }

    @Test
    fun `changed from a date on, then edited once both mails had gone - the dates changed on their own go by what it says now, as its window does (#618)`() {
        val sendId = "splitedit-0000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, cancelDate("splitedit-0000-2", eventId, 0, "2027-02-02").first)
        val event = weeklyFrom("2027-01-19")
        // The answer to the first never came, so it is sent again: with another end, at another time, and back at its own.
        val kept = listOf(event, event.replace("2027-06-29", "2027-05-25"), event.replace("08:00", "08:30"), event).mapIndexed { n, e ->
            val (status, body) = changeFrom("splitedit-0000-3", eventId, 1, "2027-01-19", e, extra = if (n == 0) "" else ""","retry":true""")
            assertEquals(200, status, "$body")
            "EXDATE;TZID=Australia/Sydney:20270202T080000" in events(sent.last().second.calendar!!).single()
        }
        assertEquals(listOf(true, true, false, true), kept)
        assertEquals(1, sent.count { it.second.subject.startsWith("Changed from ") })
    }

    @Test
    fun `changed from a date on, then the first half set at another time, in another zone or once only - that date's own copy still isn't called cancelled (#618)`() {
        val allDay = """{"summary":"Fair","date":"2026-12-22","allDay":true,"repeat":{"every":"weekly","until":"2027-06-29"}}"""
        val la = weekly.replace("Australia/Sydney", "America/Los_Angeles")
        // Of one each day, the date it was changed from is the very next after its last.
        val daily = weekly.replace("weekly", "daily")
        for ((n, series) in listOf(weekly to weekly.replace("08:00", "08:30"), allDay to la, daily to daily.replace("08:00", "08:30"),
            daily to daily.replace("Australia/Sydney", "America/Los_Angeles"), daily to daily.replace(Regex(""","repeat":\{.*?}"""), ""), weekly to weekly.replace(""""until":"2027-06-29"""", """"times":3""")).withIndex()) {
            val (was, now) = series
            val sendId = "splitlater-000$n-1"
            assertEquals(200, invite(sendId, event = was).first)
            val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
            assertEquals(200, changeDate("splitlater-000$n-2", eventId, 0, "2027-01-19", was.replace("2026-12-22", "2027-01-19").replace(Regex(""","repeat":\{.*?}"""), "").replace(Regex("Planning|Fair"), "Review")).first)
            val copy = sentCopy("later$n", n + 1L)
            assertEquals(200, changeFrom("splitlater-000$n-3", eventId, 1, "2027-01-19", was.replace("2026-12-22", "2027-01-19")).first)
            assertEquals(false, banner(copy)!!["cancelled"])
            assertEquals(200, change("splitlater-000$n-4", eventId, 2, "Sushila Rao <sushila.rao@example.com>, bo@example.net", now.replace("2027-06-29", if (was == daily) "2027-01-18" else "2027-01-12")).first)
            assertEquals(false, banner(copy)!!["cancelled"], now)
            assertEquals(200, cancel("splitlater-000$n-5", eventId, 3).first)
            assertEquals(false, banner(copy)!!["cancelled"], "cancelled, $now")
        }
    }

    @Test
    fun `a repeating event moved to a later weekday, then changed from a date on - the copy of a single date it had before isn't called cancelled (#618)`() {
        val sendId = "splitmoved-000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, changeDate("splitmoved-000-2", eventId, 0, "2027-01-12", moved.replace("2027-01-06", "2027-01-13")).first)
        val before = sentCopy("s1", 1)
        assertEquals(200, changeDate("splitmoved-000-3", eventId, 1, "2027-01-19", moved.replace("2027-01-06", "2027-01-21")).first)
        val after = sentCopy("s2", 2)
        assertEquals(200, change("splitmoved-000-4", eventId, 2, "Sushila Rao <sushila.rao@example.com>, bo@example.net", weeklyFrom("2026-12-23")).first)
        // That week's is on the 20th now, the first of the new invitation's.
        assertEquals(200, changeFrom("splitmoved-000-5", eventId, 3, "2027-01-20", weeklyFrom("2027-01-20")).first)
        assertEquals(listOf<Any?>(false, false), listOf(before, after).map { banner(it)!!["cancelled"] })
        assertEquals(200, cancel("splitmoved-000-6", eventId, 4).first)
        assertEquals(listOf<Any?>(true, false), listOf(before, after).map { banner(it)!!["cancelled"] })
    }

    @Test
    fun `changed from a date on, then the first half changed again or cancelled - the copy of a date the new invitation may have still isn't called cancelled (#618)`() {
        for ((n, sentBoth) in listOf(true, false).withIndex()) {
            val sendId = "splitgone-0000-$n-1"
            assertEquals(200, invite(sendId, event = weekly).first)
            val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
            assertEquals(200, changeDate("splitgone-0000-$n-2", eventId, 0, "2027-01-05", moved).first)
            val before = sentCopy("gone$n-1", 10L * n + 1)
            assertEquals(200, changeDate("splitgone-0000-$n-3", eventId, 1, "2027-01-26", moved.replace("2027-01-06", "2027-01-27")).first)
            val after = sentCopy("gone$n-2", 10L * n + 2)
            // Not sent, it is given up: the person may have sent one with New invitation instead.
            if (!sentBoth) refuse = { it.subject.startsWith("Invitation: ") }
            assertEquals(if (sentBoth) 200 else 502, changeFrom("splitgone-0000-$n-4", eventId, 2, "2027-01-19", weeklyFrom("2027-01-19")).first)
            refuse = { false }
            fun said() = listOf(before, after).map { banner(it)!!["cancelled"] }
            assertEquals(200, cancelDate("splitgone-0000-$n-5", eventId, 3, "2027-01-12").first)
            assertEquals(listOf<Any?>(false, false), said(), "changed again, $sentBoth")
            assertEquals(200, cancel("splitgone-0000-$n-6", eventId, 4).first)
            assertEquals(listOf<Any?>(true, false), said(), "cancelled, $sentBoth")
        }
    }

    @Test
    fun `changed from a date on, only its first mail gone, and changed again - its banner no longer waits for the other (#618)`() {
        val sendId = "splitgiven-000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        refuse = { it.subject.startsWith("Invitation: ") }
        assertEquals(502, changeFrom("splitgiven-000-2", eventId, 0, "2027-01-19", weeklyFrom("2027-01-19")).first)
        refuse = { false }
        val copy = sentCopy("s1", 1)
        assertEquals("2027-01-19", banner(copy)!!["goesOnUnsent"])
        assertEquals(200, cancelDate("splitgiven-000-3", eventId, 1, "2027-01-05").first)
        assertNull(banner(copy)!!["goesOnUnsent"])
        // The new invitation can't be sent for what it was any more; its first mail did go.
        val (status, body) = changeFrom("splitgiven-000-2", eventId, 0, "2027-01-19", weeklyFrom("2027-01-19"), extra = ""","retry":true""")
        assertEquals(400, status)
        assertTrue("changed since, so nothing more was sent" in body["error"] as String, "$body")
        // Nor one Mail doesn't have.
        val gone = changeFrom("splitgiven-000-4", "none", 0, "2027-01-19", weeklyFrom("2027-01-19"))
        assertEquals(400 to "This invitation is no longer in Mail, so nothing more was sent.", gone.first to gone.second["error"])
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `the dates to change from - how many are left from each, and the first still on, from which it is all of it (#618)`() {
        val sendId = "splitfirst-000-1"
        val days = """{"summary":"Fair","date":"2099-12-22","allDay":true,"repeat":{"every":"weekly","times":4}}"""
        assertEquals(200, invite(sendId, event = days).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, cancelDate("splitfirst-000-2", eventId, 0, "2099-12-22").first)
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.first().second.calendar!!, listOf("SENT"))
        assertEquals(listOf(listOf("2099-12-22", 4, null, null), listOf("2099-12-29", 3, true, null), listOf("2100-01-05", 2, null, null), listOf("2100-01-12", 1, null, true)),
            (banner(copy)!!["dates"] as List<Map<String, Any?>>).map { d -> listOf(d["day"], d["times"], d["first"], d["last"]) })
        // From the last: one alone, which doesn't repeat.
        assertEquals(200, changeFrom("splitfirst-000-3", eventId, 1, "2100-01-12", """{"summary":"Fair","date":"2100-01-12","allDay":true}""").first)
        val (ended, new) = sent.takeLast(2).map { events(it.second.calendar!!).single() }
        assertTrue("RRULE:FREQ=WEEKLY;BYDAY=TU;UNTIL=21000105" in ended && "EXDATE;VALUE=DATE:20991222" in ended, "$ended")
        assertTrue("DTSTART;VALUE=DATE:21000112" in new && new.none { it.startsWith("RRULE") }, "$new")
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `the last date there is - marked where the end is a later day, never on one that goes on, nor on the last listed of a longer one (#625)`() {
        fun last(n: Int, repeat: String): List<Any?> {
            sent.clear()
            assertEquals(200, invite("lastmark-0000$n-1", event = """{"summary":"Fair","date":"2099-12-22","allDay":true,"repeat":{$repeat}}""").first)
            val copy = message("last$n", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
            return (banner(copy)!!["dates"] as List<Map<String, Any?>>).filter { it["last"] == true }.map { it["day"] }
        }
        assertEquals(listOf<Any?>("2100-01-12"), last(1, """"every":"weekly","until":"2100-01-15""""))
        assertEquals(emptyList<Any?>(), last(2, """"every":"weekly""""))
        assertEquals(emptyList<Any?>(), last(3, """"every":"daily","until":"2999-12-31""""))
    }

    @Test
    fun `changed from its last date on, that one changed on its own before, and repeating again - it is as its window says, not as it was (#618)`() {
        // The end may be a later day than the last date (#625).
        for ((n, series) in listOf(weekly, weekly.replace(""""until":"2027-06-29"""", """"times":28"""), weekly.replace("2027-06-29", "2027-07-02")).withIndex()) {
            val sendId = "splitlast-000$n-1"
            assertEquals(200, invite(sendId, event = series).first)
            val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
            val last = weeklyFrom("2027-06-29").replace(Regex(""","repeat":\{.*?}"""), "")
            assertEquals(200, changeDate("splitlast-000$n-2", eventId, 0, "2027-06-29", last.replace("Room 4", "Room 9")).first)
            assertEquals(200, changeFrom("splitlast-000$n-3", eventId, 1, "2027-06-29", weeklyFrom("2027-06-29").replace("Room 4", "Room 2").replace(""""until":"2027-06-29"""", """"until":"2027-07-13"""")).first)
            assertTrue("LOCATION:Room 2" in events(sent.last().second.calendar!!).single(), sent.last().second.calendar)
        }
    }

    @Test
    fun `changed from its first date on - all of it is changed, with one mail (#618)`() {
        val sendId = "wholly-0000000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        sent.clear()
        repeat(2) { assertEquals(200, changeFrom("wholly-0000000-2", eventId, 0, "2026-12-22", weekly.replace("Room 4", "Room 9"), extra = if (it == 0) "" else ""","retry":true""").first) }
        assertTrue(sent.single().second.subject.startsWith("Updated invitation: "))
        assertEquals(1, store.organisedEvent(eventId)!!.sequence)
    }

    private val sushila = "Sushila Rao <sushila.rao@example.com>"

    /** The date on [date] with the guests [to]. */
    private fun guestsOn(sendId: String, eventId: String, sequence: Long, date: String, to: String, event: String = onDate(date), extra: String = "") =
        post("""{"to":"$to","subject":"","text":"","html":"","sendId":"$sendId","event":$event,"change":{"event":"$eventId","sequence":$sequence,"date":"$date"}$extra}""")

    /** [weekly]'s own date on [date], as the window has it when nothing but its guests is changed. */
    private fun onDate(date: String) = weeklyFrom(date).replace(Regex(""","repeat":\{.*?}"""), "")

    /** What was sent since it was last cleared: to whom, what kind, and the words' first line. */
    private fun mails() = sent.map { (_, m) -> Triple(m.to.replace("\"", ""), m.calendarMethod, m.text.substringBefore("\n").substringAfter("ada.lovelace@example.org ")) }

    private fun weeklyEvent(sendId: String): String = OrganisedEventNode.idOf(acct, "$sendId@example.org").also {
        assertEquals(200, invite(sendId, event = weekly).first)
        sent.clear()
    }

    @Test
    fun `someone invited to one date alone, and one taken off it - each is told of that date only, the others hear nothing (#619)`() {
        val id = weeklyEvent("alone-0000000000-1")
        assertEquals(200, guestsOn("alone-0000000000-2", id, 0, "2027-01-05", "$sushila, cy@example.net").first)
        assertEquals(listOf(Triple("cy@example.net", "REQUEST", "has invited you to: Planning"), Triple("bo@example.net", "CANCEL", "has taken you off the guest list for one date of: Planning")), mails())
        val (new, off) = sent.map { it.second }
        assertTrue("other dates" !in new.text && "Instead of" !in new.text && "The other dates stay as they are." in off.text, new.text)
        assertTrue("RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000" in events(new.calendar!!).single(), new.calendar)
        assertEquals(setOf("sushila.rao@example.com", "cy@example.net"), partstats(new.calendar!!).single().keys)
        assertEquals(setOf("bo@example.net"), partstats(off.calendar!!).single().keys)
        // Asked again: each once.
        assertEquals(true, guestsOn("alone-0000000000-2", id, 0, "2027-01-05", "$sushila, cy@example.net", extra = ""","retry":true""").second["already"])
        assertEquals(2, sent.size)
        assertNull(store.organisedEvent(id)!!.dateMails)

        // Their answer counts for that date; Bo's for it no longer does.
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", new.calendar!!, listOf("SENT"))
        val uid = "alone-0000000000-1@example.org"
        val cy = message("r1", 2_000_000_100_000, "cy@example.net", dated(uid, "cy@example.net", "ACCEPTED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000").replace("SEQUENCE:0", "SEQUENCE:1"))
        message("r2", 2_000_000_110_000, "bo@example.net", dated(uid, "bo@example.net", "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000").replace("SEQUENCE:0", "SEQUENCE:1"))
        waitFor { answers(copy) == listOf(null, "accepted") }
        assertEquals("cy@example.net", (banner(cy)!!["reply"] as Map<*, *>)["email"])
        @Suppress("UNCHECKED_CAST")
        val dates = banner(copy)!!["dates"] as List<Map<String, Any?>>
        assertEquals(listOf("sushila.rao@example.com", "cy@example.net"), (dates.first { it["day"] == "2027-01-05" }["guests"] as List<Map<String, *>>).map { it["email"] })
        val offCopy = message("s2", 2_000_000_000_001, "Ada Lovelace <ada.lovelace@example.org>", off.calendar!!, listOf("SENT"))
        assertEquals(false to "You took bo@example.net off this date.", banner(offCopy)!!.let { it["cancelled"] to it["why"] })

        // The whole in other words: they keep their date, and hear nothing; Bo's own invitation has it without Bo.
        sent.clear()
        assertEquals(200, change("alone-0000000000-3", id, 1, "$sushila, bo@example.net", weekly.replace("Room 4", "Room 9")).first)
        assertEquals(listOf("$sushila, bo@example.net"), mails().map { it.first })
        assertEquals(listOf(setOf("sushila.rao@example.com", "bo@example.net"), setOf("sushila.rao@example.com", "cy@example.net")), partstats(sent.single().second.calendar!!).map { it.keys })
        assertEquals("ACCEPTED", partstats(sent.single().second.calendar!!).last()["cy@example.net"])
        // At another time: that date is the series' again, so theirs is cancelled.
        sent.clear()
        assertEquals(200, change("alone-0000000000-4", id, 2, "$sushila, bo@example.net", weekly.replace("08:00", "08:30")).first)
        assertEquals(listOf(Triple("$sushila, bo@example.net", "REQUEST", "has changed: Planning"), Triple("cy@example.net", "CANCEL", "has cancelled: Planning")), mails())
        assertTrue("RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000" in events(sent.last().second.calendar!!).single())
    }

    @Test
    fun `the copies in Sent of one date's own guests - one still says who is invited once others are only taken off, and a cancellation says whose (#619)`() {
        fun copyOf(id: String, calendar: String) = message(id, 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", calendar, listOf("SENT"))
        fun emails(copy: String) = (banner(copy)!!["guestAnswers"] as List<*>?)?.map { (it as Map<*, *>)["email"] }
        val id = weeklyEvent("alonecopy-000000-1")
        assertEquals(200, guestsOn("alonecopy-000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        val first = copyOf("s1", sent.last().second.calendar!!)
        assertEquals(200, guestsOn("alonecopy-000000-3", id, 1, "2027-01-05", "$sushila, bo@example.net, cy@example.net, di@example.net").first)
        val second = copyOf("s2", sent.last().second.calendar!!)
        assertEquals("You’ve changed this date since. The newest one is in Sent.", banner(first)!!["why"])
        // Cy off it: only Cy is written to, so the last invitation to that date is still the one that shows who is.
        assertEquals(200, guestsOn("alonecopy-000000-4", id, 2, "2027-01-05", "$sushila, bo@example.net, di@example.net").first)
        assertEquals("CANCEL", sent.last().second.calendarMethod)
        assertEquals(listOf("sushila.rao@example.com", "bo@example.net", "di@example.net"), emails(second))
        assertEquals(3, (banner(second)!!["sequence"] as Number).toInt())
        // In other words, that one has the date's guests, and those before it don't.
        assertEquals(200, guestsOn("alonecopy-000000-5", id, 3, "2027-01-05", "$sushila, bo@example.net, di@example.net", onDate("2027-01-05").replace("Room 4", "Room 9")).first)
        assertEquals("You’ve changed this date since. The newest one is in Sent.", banner(second)!!["why"])
        // The whole at another time: Di's date is cancelled by that very change.
        assertEquals(200, change("alonecopy-000000-6", id, 4, "$sushila, bo@example.net", weekly.replace("08:00", "08:30")).first)
        assertEquals("di@example.net" to "CANCEL", sent.last().second.let { it.to to it.calendarMethod })
        assertEquals(false to "You took di@example.net off this date.", banner(copyOf("s3", sent.last().second.calendar!!))!!.let { it["cancelled"] to it["why"] })
    }

    @Test
    fun `taken off one date, then invited to the whole - the copy of that cancellation doesn't say the date is cancelled (#619)`() {
        val id = weeklyEvent("alonewhole-00000-1")
        assertEquals(200, guestsOn("alonewhole-00000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        assertEquals(200, guestsOn("alonewhole-00000-3", id, 1, "2027-01-05", "$sushila, bo@example.net").first)
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.also { assertEquals("CANCEL", it.calendarMethod) }.calendar!!, listOf("SENT"))
        fun said() = banner(copy)!!.let { it["cancelled"] to it["why"] }
        assertEquals(false to "You took cy@example.net off this date.", said())
        assertEquals(200, change("alonewhole-00000-4", id, 2, "$sushila, bo@example.net, cy@example.net", weekly).first)
        assertEquals(false to "You’ve changed the whole event since. The newest invitation is in Sent.", said())
    }

    @Test
    fun `off one date and not told yet, that date then reworded or cancelled - they are told they are off it, once (#619)`() {
        for (cancelled in listOf(false, true)) {
            val n = if (cancelled) 1 else 2
            val id = weeklyEvent("aloneunsaid-000$n-1")
            refuse = { it.to == "bo@example.net" }
            assertEquals(502, guestsOn("aloneunsaid-000$n-2", id, 0, "2027-01-05", "$sushila, cy@example.net").first)
            refuse = { false }
            sent.clear()
            val answer = if (cancelled) cancelDate("aloneunsaid-000$n-3", id, 1, "2027-01-05") else guestsOn("aloneunsaid-000$n-3", id, 1, "2027-01-05", "$sushila, cy@example.net", onDate("2027-01-05").replace("Room 4", "Room 9"))
            assertEquals(200, answer.first, "${answer.second}")
            val how = if (cancelled) "cancelled" else "changed"
            assertEquals(
                listOf(sushila to "has $how one date of: Planning", "cy@example.net" to "has $how: Planning", "bo@example.net" to "has taken you off the guest list for one date of: Planning"),
                mails().map { it.first to it.third },
            )
            assertNull(store.organisedEvent(id)!!.dateMails)
        }
    }

    @Test
    fun `the organiser's own copy says of one date with guests of its own who is invited to it (#619)`() {
        val id = weeklyEvent("alonecal-0000000-1")
        assertEquals(200, guestsOn("alonecal-0000000-2", id, 0, "2027-01-05", "$sushila, cy@example.net").first)
        val said = events(Organised(store, { null }).publish(store.organisedEvent(id)!!)).map { e -> e.first { it.startsWith("DESCRIPTION:") }.substringAfter("Invited: ") }
        assertEquals(listOf("Sushila Rao\\, bo@example.net", "Sushila Rao\\, cy@example.net"), said)
    }

    @Test
    fun `one date with guests of its own moved, cancelled, or cancelled with all of it (#619)`() {
        for ((n, how) in listOf("date", "whole", "from").withIndex()) {
            val id = weeklyEvent("alonegone-00000$n-1")
            assertEquals(200, guestsOn("alonegone-00000$n-2", id, 0, "2027-01-05", "$sushila, cy@example.net").first)
            sent.clear()
            // Moved, Bo back and Di new: those who stay are told of the change, each in words for what they have.
            assertEquals(200, guestsOn("alonegone-00000$n-3", id, 1, "2027-01-05", "bo@example.net, cy@example.net, di@example.net", moved).first)
            assertEquals(
                listOf(Triple("cy@example.net", "REQUEST", "has changed: Planning"), Triple("bo@example.net, di@example.net", "REQUEST", "has invited you to: Planning"), Triple(sushila, "CANCEL", "has taken you off the guest list for one date of: Planning")),
                mails(),
            )
            sent.clear()
            val (status, body) = when (how) {
                "date" -> cancelDate("alonegone-00000$n-4", id, 2, "2027-01-05")
                "whole" -> cancel("alonegone-00000$n-4", id, 2)
                else -> endFrom("alonegone-00000$n-4", id, 2, "2027-01-05")
            }
            assertEquals(200, status, "$body")
            val singles = Triple("cy@example.net, di@example.net", "CANCEL", "has cancelled: Planning")
            assertEquals(
                when (how) {
                    "date" -> listOf(Triple("bo@example.net", "CANCEL", "has cancelled one date of: Planning"), singles)
                    "whole" -> listOf(Triple("$sushila, bo@example.net", "CANCEL", "has cancelled: Planning"), singles)
                    else -> listOf(Triple("$sushila, bo@example.net", "REQUEST", "has cancelled, from Tue 5 Jan 2027 on: Planning"), singles)
                },
                mails(),
            )
            assertTrue("When: Wed 6 Jan 2027 10:00 - 11:00" in sent.last().second.text, sent.last().second.text)
        }
    }

    @Test
    fun `guests of one date who couldn't be told - said so, and Send again, or the next change, tells them once (#619)`() {
        for (again in listOf(true, false)) {
            val n = if (again) 1 else 2
            val id = weeklyEvent("alonelate-00000$n-1")
            refuse = { it.to == "bo@example.net" }
            val (status, body) = guestsOn("alonelate-00000$n-2", id, 0, "2027-01-05", "$sushila, cy@example.net")
            refuse = { false }
            assertEquals(502 to true, status to body["uncertain"])
            assertTrue("couldn't write to bo@example.net about their date" in body["error"] as String, "$body")
            if (again) assertEquals(200, guestsOn("alonelate-00000$n-2", id, 0, "2027-01-05", "$sushila, cy@example.net", extra = ""","retry":true""").first)
            else assertEquals(200, guestsOn("alonelate-00000$n-2b", id, 1, "2027-01-12", "$sushila, bo@example.net, di@example.net").first)
            assertEquals(listOf("cy@example.net") + (if (again) listOf("bo@example.net") else listOf("di@example.net", "bo@example.net")), mails().map { it.first })
            assertNull(store.organisedEvent(id)!!.dateMails)
        }
    }

    @Test
    fun `one guest who can't be written to - the others are told all the same, and only that one is named (#628)`() {
        val id = weeklyEvent("eachtold-000000-1")
        refuse = { it.to == "bo@example.net" }
        // Bo off the date, Cy and Di given it: Bo's is the last of them; then off the whole, and theirs off it too.
        assertEquals(502, guestsOn("eachtold-000000-2", id, 0, "2027-01-05", "$sushila, cy@example.net").first)
        sent.clear()
        val whole = """{"summary":"Planning","date":"2026-12-29","start":"08:00","end":"09:00","zone":"Australia/Sydney","location":"Room 4","repeat":{"every":"weekly"}}"""
        val (status, body) = change("eachtold-000000-3", id, 1, sushila, whole.replace("08:00", "07:00"))
        assertEquals(502 to true, status to body["uncertain"])
        assertEquals("The change was sent, but Mail couldn't tell those you took off the invitation (bo@example.net). Send again tells them, and sends nothing twice to the others.", body["error"])
        assertEquals(listOf(sushila to "REQUEST", "cy@example.net" to "CANCEL"), sent.map { it.second.to.replace("\"", "") to it.second.calendarMethod })
        refuse = { false }
        sent.clear()
        assertEquals(200, change("eachtold-000000-3", id, 1, sushila, whole.replace("08:00", "07:00"), extra = ""","retry":true""").first)
        assertEquals(listOf("bo@example.net"), sent.map { it.second.to })
        assertNull(store.organisedEvent(id)!!.untold)
        assertNull(store.organisedEvent(id)!!.dateMails)
    }

    @Test
    fun `nothing goes after the change - the first is tried and no other, and everyone not told is named (#628)`() {
        val id = weeklyEvent("nonetold-000000-1")
        assertEquals(200, guestsOn("nonetold-000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        val tried = mutableListOf<String>()
        offline = { r -> (r.calendarMethod == "CANCEL").also { if (it) tried += r.to } }
        val (status, body) = change("nonetold-000000-3", id, 1, sushila, weekly.replace("08:00", "07:00"))
        offline = { false }
        assertEquals(502 to listOf("bo@example.net"), status to tried)
        assertEquals("The change was sent, but Mail couldn't tell those you took off the invitation (bo@example.net) or write to cy@example.net about their date. Send again does, and sends nothing twice to the others.", body["error"])
        sent.clear()
        assertEquals(200, change("nonetold-000000-3", id, 1, sushila, weekly.replace("08:00", "07:00"), extra = ""","retry":true""").first)
        assertEquals(listOf("bo@example.net", "cy@example.net"), sent.map { it.second.to })
    }

    @Test
    fun `a mail after the change whose answer was lost - looked for, not found, and the others go meanwhile (#628)`() {
        val id = weeklyEvent("lostafter-000000-1")
        assertEquals(200, guestsOn("lostafter-000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        sent.clear()
        fun press(extra: String = "") = change("lostafter-000000-3", id, 1, sushila, weekly.replace("08:00", "07:00"), extra = extra)
        lose = { it.to == "bo@example.net" }
        // The connection went: Cy's isn't tried, so Send again isn't yet the word to send Bo's a second time.
        val (first, said) = press()
        assertEquals(listOf(502, null), listOf(first, said["looked"]))
        assertEquals(listOf(sushila), sent.map { it.second.to.replace("\"", "") })
        val (second, then) = press(""","retry":true""")
        lose = { false }
        assertEquals(listOf(502, true), listOf(second, then["looked"]))
        assertTrue("bo@example.net" in then["error"] as String && "cy@example.net" !in then["error"] as String, "$then")
        assertEquals("cy@example.net", sent.last().second.to)
        assertEquals(200, press(""","retry":true,"anyway":true""").first)
        assertEquals(listOf("cy@example.net", "bo@example.net"), sent.drop(1).map { it.second.to })
    }

    @Test
    fun `the cancellation of the whole not gone, for a guest of one date - its invitation waits for it, which would undo it (#628)`() {
        val id = weeklyEvent("inorder-0000000-1")
        assertEquals(200, guestsOn("inorder-0000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        // Cy invited to all of it, by a change that may have gone; then not.
        lose = { true }
        assertEquals(502, change("inorder-0000000-3", id, 1, "$sushila, bo@example.net, cy@example.net", weekly.replace("Room 4", "Room 8")).first)
        lose = { false }
        sent.clear()
        refuse = { it.to == "cy@example.net" && it.calendarMethod == "CANCEL" }
        val (status, body) = change("inorder-0000000-4", id, 1, "$sushila, bo@example.net", weekly.replace("Room 4", "Room 9"))
        refuse = { false }
        assertEquals(502, status)
        assertTrue("(cy@example.net) or write to cy@example.net about their date" in body["error"] as String, "$body")
        assertEquals(listOf("REQUEST"), sent.map { it.second.calendarMethod })
        sent.clear()
        assertEquals(200, change("inorder-0000000-4", id, 1, "$sushila, bo@example.net", weekly.replace("Room 4", "Room 9"), extra = ""","retry":true""").first)
        assertEquals(listOf("cy@example.net" to "CANCEL", "cy@example.net" to "REQUEST"), sent.map { it.second.to to it.second.calendarMethod })
    }

    @Test
    fun `the cancellation of the whole lost, its guest's invitation to one date waiting for it - Send again sends both, in order (#628)`() {
        val id = weeklyEvent("lostorder-000000-1")
        assertEquals(200, guestsOn("lostorder-000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        lose = { true }
        assertEquals(502, change("lostorder-000000-3", id, 1, "$sushila, bo@example.net, cy@example.net", weekly.replace("Room 4", "Room 8")).first)
        sent.clear()
        fun press(extra: String = "") = change("lostorder-000000-4", id, 1, "$sushila, bo@example.net", weekly.replace("Room 4", "Room 9"), extra = extra)
        lose = { it.to == "cy@example.net" && it.calendarMethod == "CANCEL" }
        assertNull(press().second["looked"])
        // The one that waits surely hasn't gone: it doesn't keep Send again from being the word to send the other.
        assertEquals(true, press(""","retry":true""").second["looked"])
        lose = { false }
        assertEquals(200, press(""","retry":true,"anyway":true""").first)
        assertEquals(listOf("cy@example.net" to "CANCEL", "cy@example.net" to "REQUEST"), sent.drop(1).map { it.second.to to it.second.calendarMethod })
    }

    @Test
    fun `one mail looked for and another turned down - Send again is the word to send both (#628)`() {
        val id = weeklyEvent("lostandno-000000-1")
        assertEquals(200, guestsOn("lostandno-000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        sent.clear()
        fun press(extra: String = "") = change("lostandno-000000-3", id, 1, sushila, weekly.replace("08:00", "07:00"), extra = extra)
        lose = { it.to == "bo@example.net" }
        refuse = { it.to == "cy@example.net" }
        assertNull(press().second["looked"])
        val (_, body) = press(""","retry":true""")
        assertTrue(body["looked"] == true && "(bo@example.net) or write to cy@example.net about their date" in body["error"] as String, "$body")
        lose = { false }
        refuse = { false }
        assertEquals(200, press(""","retry":true,"anyway":true""").first)
        assertEquals(listOf("bo@example.net", "cy@example.net"), sent.drop(1).map { it.second.to })
    }

    @Test
    fun `taken off with one whose address was read wrongly - only the one Send again tells is named (#628, #599)`() {
        val wrong = String("bo@exämple.net".toByteArray(), Charsets.ISO_8859_1)
        assertEquals(200, invite("wrongname-000000-1", "$sushila, bo@example.net, cy@example.net", meeting).first)
        val e = store.organisedEvent(OrganisedEventNode.idOf(acct, "wrongname-000000-1@example.org"))!!
        store.saveOrganisedEvent(e.copy(calendar = e.calendar.replace("bo@example.net", wrong), guests = e.guests.replace("bo@example.net", wrong)))
        refuse = { it.to == "cy@example.net" }
        val (status, body) = change("wrongname-000000-2", e.id, 0, sushila)
        refuse = { false }
        assertEquals(502, status)
        assertTrue("those you took off the invitation (cy@example.net)." in body["error"] as String, "$body")
        assertEquals(200, change("wrongname-000000-2", e.id, 0, sushila, extra = ""","retry":true""").first)
        assertEquals("cy@example.net" to "CANCEL", sent.last().second.let { it.to to it.calendarMethod })
    }

    @Test
    fun `changed from a date on, a guest of each half who can't be written to - both are named (#628)`() {
        val id = weeklyEvent("bothhalf-000000-1")
        assertEquals(200, guestsOn("bothhalf-000000-2", id, 0, "2027-01-26", "$sushila, bo@example.net, cy@example.net").first)
        assertEquals(200, guestsOn("bothhalf-000000-3", id, 1, "2027-02-02", "$sushila, bo@example.net, di@example.net").first)
        sent.clear()
        // Cy's date can't be cancelled in the first event, nor Di invited to theirs in the second.
        refuse = { it.to == "cy@example.net" && it.calendarMethod == "CANCEL" || it.to == "di@example.net" && it.calendarMethod == "REQUEST" }
        val (status, body) = changeFrom("bothhalf-000000-4", id, 2, "2027-01-19", weeklyFrom("2027-01-19"))
        refuse = { false }
        assertEquals(502, status)
        assertTrue("couldn't write to cy@example.net, di@example.net about their date" in body["error"] as String, "$body")
        assertEquals(listOf("REQUEST", "CANCEL", "REQUEST", "REQUEST"), sent.map { it.second.calendarMethod })
        sent.clear()
        assertEquals(200, changeFrom("bothhalf-000000-4", id, 2, "2027-01-19", weeklyFrom("2027-01-19"), extra = ""","retry":true""").first)
        assertEquals(listOf("cy@example.net" to "CANCEL", "di@example.net" to "REQUEST"), sent.map { it.second.to to it.second.calendarMethod })
    }

    @Test
    fun `changed from a date on, a guest of the first half not told and the new invitation not gone either - both are said (#628)`() {
        val id = weeklyEvent("halfboth-000000-1")
        assertEquals(200, guestsOn("halfboth-000000-2", id, 0, "2027-01-26", "$sushila, bo@example.net, cy@example.net").first)
        sent.clear()
        fun press(extra: String = "", expected: Int = 502): Map<String, Any?> = changeFrom("halfboth-000000-3", id, 1, "2027-01-19", weeklyFrom("2027-01-19"), extra = extra).let { (status, body) ->
            assertEquals(expected, status)
            assertTrue((body["error"] as String).startsWith("Guests have been told that the event ends before Tue 19 Jan 2027"), "$body")
            assertTrue("Mail also couldn't write to cy@example.net about their date." in body["error"] as String, "$body")
            body
        }
        val cy = { r: SendRequest -> r.to == "cy@example.net" }
        val second = { r: SendRequest -> !cy(r) && sent.isNotEmpty() }
        // The keyring locks once the first has gone: never held for it, as one of which nothing has.
        lock = { sent.isNotEmpty() }
        assertNull(press(expected = 503)["locked"])
        lock = { false }
        // Cy's turned down, the new invitation's answer lost.
        refuse = cy
        lose = second
        assertTrue((press(""","retry":true""")["error"] as String).endsWith("Send again sends only what is missing."))
        // Cy's lost now, the new invitation looked for: Send again isn't yet the word to send Cy's a second time.
        refuse = { false }
        lose = cy
        val lost = press(""","retry":true""")
        assertNull(lost["looked"])
        assertTrue("a second time" !in lost["error"] as String, "$lost")
        // Both looked for.
        assertEquals(true, press(""","retry":true""")["looked"])
        lose = { false }
        assertEquals(200, changeFrom("halfboth-000000-3", id, 1, "2027-01-19", weeklyFrom("2027-01-19"), extra = ""","retry":true,"anyway":true""").first)
        assertEquals(listOf("REQUEST", "CANCEL", "REQUEST", "REQUEST"), sent.map { it.second.calendarMethod })
    }

    @Test
    fun `a guest of two dates, told of neither - the mail about one doesn't keep the other's (#628)`() {
        val id = weeklyEvent("twodates-000000-1")
        assertEquals(200, guestsOn("twodates-000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        assertEquals(200, guestsOn("twodates-000000-3", id, 1, "2027-01-12", "$sushila, bo@example.net, cy@example.net").first)
        sent.clear()
        refuse = { it.to == "cy@example.net" && "20270105T080000" in it.calendar!! }
        assertEquals(502, change("twodates-000000-4", id, 2, "$sushila, bo@example.net", weekly.replace("08:00", "07:00")).first)
        refuse = { false }
        assertEquals(listOf("cy@example.net" to true), sent.drop(1).map { it.second.to to ("20270112T080000" in it.second.calendar!!) })
    }

    @Test
    fun `the only mail left looked for, and sent again without a connection - Send again still sends it (#628)`() {
        val id = weeklyEvent("onlyone-0000000-1")
        fun press(extra: String = "") = change("onlyone-0000000-2", id, 0, sushila, weekly.replace("Room 4", "Room 5"), extra = extra)
        lose = { it.to == "bo@example.net" }
        assertNull(press().second["looked"])
        assertEquals(true, press(""","retry":true""").second["looked"])
        lose = { false }
        offline = { it.to == "bo@example.net" }
        assertEquals(true, press(""","retry":true,"anyway":true""").second["looked"])
        offline = { false }
        assertEquals(200, press(""","retry":true,"anyway":true""").first)
        assertEquals("bo@example.net", sent.last().second.to)
    }

    @Test
    fun `an invitation to one date that didn't go, the date then changed - it goes as it is now, once (#619)`() {
        val id = weeklyEvent("alonewait-000000-1")
        refuse = { it.to == "cy@example.net" }
        // Its words changed too, so the others' mail goes first.
        assertEquals(502, guestsOn("alonewait-000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net", onDate("2027-01-05").replace("Room 4", "Room 9")).first)
        refuse = { false }
        sent.clear()
        assertEquals(200, guestsOn("alonewait-000000-3", id, 1, "2027-01-05", "$sushila, bo@example.net, cy@example.net", onDate("2027-01-05").replace("Room 4", "Room 2")).first)
        assertEquals(listOf("has changed one date of: Planning", "has invited you to: Planning"), mails().map { it.third })
        assertTrue("LOCATION:Room 2" in events(sent.last().second.calendar!!).single())
        assertNull(store.organisedEvent(id)!!.dateMails)
    }

    @Test
    fun `guests of one date not told yet, then the whole event changed - each hears once what is so now (#619)`() {
        val rid = "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000"
        fun off(n: Int, to: String, failing: String): String {
            val id = weeklyEvent("alonestale-0000$n-1")
            if ("bo@" in to) assertEquals(200, guestsOn("alonestale-0000$n-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net, di@example.net").first)
            refuse = { failing in it.to && it.calendarMethod == "CANCEL" }
            assertEquals(502, guestsOn("alonestale-0000$n-3", id, store.organisedEvent(id)!!.sequence, "2027-01-05", to.replace(", nobody", "") + ", ed@example.net").first)
            refuse = { false }
            sent.clear()
            return id
        }
        // Bo, off it, is sent the whole: the cancellation of that date is above it (#631).
        val one = off(1, sushila, "bo@")
        assertEquals(200, change("alonestale-00001-4", one, 1, "$sushila, bo@example.net", weekly.replace("Room 4", "Room 9")).first)
        assertEquals(listOf("$sushila, bo@example.net" to "REQUEST", "bo@example.net" to "CANCEL"), mails().map { it.first to it.second })
        assertTrue(rid in events(sent.last().second.calendar!!).single() && "SEQUENCE:3" in events(sent.last().second.calendar!!).single(), sent.last().second.calendar)
        // Bo off all of it: the one cancellation says so.
        val two = off(2, sushila, "bo@")
        assertEquals(200, change("alonestale-00002-4", two, 1, sushila, weekly).first)
        assertEquals(listOf(sushila to "has changed: Planning", "bo@example.net" to "has taken you off the guest list for: Planning"), mails().map { it.first to it.third })
        // Cy and Di, off it: Cy is invited to the whole, that date too, and only Di is told he is off.
        val three = off(3, "$sushila, bo@example.net", "cy@")
        assertEquals(200, change("alonestale-00003-4", three, 2, "$sushila, bo@example.net, cy@example.net", weekly).first)
        assertEquals(listOf("$sushila, bo@example.net, cy@example.net" to "has changed: Planning", "di@example.net" to "has taken you off the guest list for: Planning"), mails().map { it.first to it.third })
        for (id in listOf(one, two, three)) assertNull(store.organisedEvent(id)!!.dateMails)
    }

    @Test
    fun `an invitation to one date that didn't go, then the whole changed - it goes as the event is now, or not at all to one invited to the whole (#619)`() {
        for (whole in listOf(false, true)) {
            val n = if (whole) 1 else 2
            val id = weeklyEvent("alonenew-000000$n-1")
            refuse = { it.to == "cy@example.net" }
            assertEquals(502, guestsOn("alonenew-000000$n-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net", moved).first)
            refuse = { false }
            sent.clear()
            assertEquals(200, change("alonenew-000000$n-3", id, 1, "$sushila, ${if (whole) "cy@example.net" else "di@example.net"}", weekly).first)
            assertEquals(listOf("has changed: Planning", "has taken you off the guest list for: Planning") + if (whole) emptyList() else listOf("has invited you to: Planning"), mails().map { it.third })
            if (!whole) {
                assertEquals(setOf("sushila.rao@example.com", "di@example.net", "cy@example.net"), partstats(sent.last().second.calendar!!).single().keys)
                // Its copy, sent after the whole's, is the newest of that date.
                assertEquals(listOf("2027-01-05", null), banner(sentCopy("s1", 0))!!.let { listOf(it["day"], it["why"]) })
            }
        }
    }

    @Test
    fun `told of a change of one date that didn't go - the next one says it changed, not that they are invited (#619)`() {
        val id = weeklyEvent("aloneowed-000000-1")
        assertEquals(200, guestsOn("aloneowed-000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        refuse = { it.to == "cy@example.net" }
        assertEquals(502, guestsOn("aloneowed-000000-3", id, 1, "2027-01-05", "$sushila, bo@example.net, cy@example.net", moved).first)
        refuse = { false }
        sent.clear()
        assertEquals(200, guestsOn("aloneowed-000000-4", id, 2, "2027-01-05", "$sushila, bo@example.net, cy@example.net, di@example.net", moved).first)
        assertEquals(listOf(Triple("cy@example.net", "REQUEST", "has changed: Planning"), Triple("di@example.net", "REQUEST", "has invited you to: Planning")), mails())
    }

    @Test
    fun `a guest of one date alone invited to the whole, then taken off it - their answer kept, and nothing left of that date (#619)`() {
        val id = weeklyEvent("alonejoin-000000-1")
        assertEquals(200, guestsOn("alonejoin-000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        message("r1", 2_000_000_100_000, "cy@example.net", dated("alonejoin-000000-1@example.org", "cy@example.net", "ACCEPTED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000").replace("SEQUENCE:0", "SEQUENCE:1"))
        waitFor { "accepted" in store.organisedEvent(id)!!.dates!! }
        sent.clear()
        assertEquals(200, change("alonejoin-000000-3", id, 1, "$sushila, bo@example.net, cy@example.net", weekly).first)
        assertEquals(listOf("$sushila, bo@example.net, cy@example.net"), mails().map { it.first })
        assertEquals(listOf("NEEDS-ACTION", "ACCEPTED"), partstats(sent.single().second.calendar!!).map { it["cy@example.net"] })
        val copy = sentCopy("s1", 0)
        assertEquals(listOf("2027-01-04T21:00:00Z" to "accepted"), dates(copy).last())
        sent.clear()
        assertEquals(200, change("alonejoin-000000-4", id, 2, "$sushila, bo@example.net", weekly).first)
        assertEquals(listOf("$sushila, bo@example.net" to "REQUEST", "cy@example.net" to "CANCEL"), mails().map { it.first to it.second })
        assertTrue("cy@example.net" !in store.organisedEvent(id)!!.calendar && "cy@example.net" !in store.organisedEvent(id)!!.dates!!)
    }

    @Test
    fun `taken off one date, then off the whole - no one is left to tell of that date, and invited again they are its guest (#619)`() {
        val id = weeklyEvent("aloneback-000000-1")
        assertEquals(200, guestsOn("aloneback-000000-2", id, 0, "2027-01-05", "bo@example.net").first)
        assertEquals(200, change("aloneback-000000-3", id, 1, sushila, weekly).first)
        sent.clear()
        val (status, body) = cancelDate("aloneback-000000-4", id, 2, "2027-01-05")
        assertEquals(400 to "No one is invited to that date, so there is no one to tell and nothing was sent.", status to body["error"])
        assertEquals(200, change("aloneback-000000-5", id, 2, "$sushila, bo@example.net", weekly).first)
        assertEquals(setOf("bo@example.net"), partstats(sent.first().second.calendar!!).last().keys)
        assertEquals(listOf("$sushila, bo@example.net"), mails().map { it.first })
    }

    @Test
    fun `off the whole and not told yet, then invited to one date - told that first, so it doesn't cancel the date (#619)`() {
        val id = weeklyEvent("aloneorder-00000-1")
        refuse = { it.calendarMethod == "CANCEL" }
        assertEquals(502, change("aloneorder-00000-2", id, 0, sushila, weekly).first)
        refuse = { false }
        sent.clear()
        assertEquals(200, guestsOn("aloneorder-00000-3", id, 1, "2027-01-05", "$sushila, bo@example.net").first)
        assertEquals(listOf(Triple("bo@example.net", "CANCEL", "has taken you off the guest list for: Planning"), Triple("bo@example.net", "REQUEST", "has invited you to: Planning")), mails())
        assertTrue(store.organisedEvent(id)!!.let { it.untold == null && it.dateMails == null })
    }

    @Test
    fun `an answer for all of it from someone off one date doesn't count for that date (#619)`() {
        val id = weeklyEvent("aloneoff-0000000-1")
        val uid = "aloneoff-0000000-1@example.org"
        fun bo() = Organised(store, { null }).guests(store.organisedEvent(id)!!).first { it.email == "bo@example.net" }
        message("r1", 2_000_000_100_000, "bo@example.net", dated(uid, "bo@example.net", "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000"))
        waitFor { bo().dates.isNotEmpty() }
        assertEquals(200, guestsOn("aloneoff-0000000-2", id, 0, "2027-01-05", sushila, moved).first)
        assertEquals(emptyList(), bo().dates)
        message("r2", 2_000_000_200_000, "bo@example.net", reply(uid, "bo@example.net" to "ACCEPTED").replace("SEQUENCE:0", "SEQUENCE:1"))
        waitFor { bo().answer == "accepted" }
        assertEquals(emptyList(), bo().dates)
    }

    @Test
    fun `taken off one date, nothing else of it changed - what they had said of it is gone, should they be invited again (#619)`() {
        val id = weeklyEvent("alonesaid-000000-1")
        fun bo() = Organised(store, { null }).guests(store.organisedEvent(id)!!).first { it.email == "bo@example.net" }
        message("r1", 2_000_000_100_000, "bo@example.net", dated("alonesaid-000000-1@example.org", "bo@example.net", "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000"))
        waitFor { bo().dates.isNotEmpty() }
        assertEquals(200, guestsOn("alonesaid-000000-2", id, 0, "2027-01-05", sushila).first)
        assertEquals(emptyList(), bo().dates)
        assertEquals(200, guestsOn("alonesaid-000000-3", id, 1, "2027-01-05", "$sushila, bo@example.net").first)
        assertEquals("NEEDS-ACTION", partstats(sent.last().second.calendar!!).single()["bo@example.net"])
    }

    @Test
    fun `answers for one date that come as a change is sent, or after it - kept unless they are asked again, or off it (#619)`() {
        val id = weeklyEvent("alonewhile-00000-1")
        fun answer(name: String, who: String, partstat: String, sequence: Int) =
            message(name, 2_000_000_100_000, who, dated("alonewhile-00000-1@example.org", who, partstat, "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000").replace("SEQUENCE:0", "SEQUENCE:$sequence"))
        fun cy() = Organised(store, { null }).dates(store.organisedEvent(id)!!).single().extra.single { it.guest.email == "cy@example.net" }.guest.answer
        fun bo() = Organised(store, { null }).guests(store.organisedEvent(id)!!).first { it.email == "bo@example.net" }.dates.map { it.answer }
        /** [who]'s answer counted while the next mail to [to] is on its way. */
        fun meanwhile(to: String, name: String, who: String, partstat: String, sequence: Int, counted: () -> Boolean) {
            refuse = { r -> if (to in r.to) { refuse = { false }; answer(name, who, partstat, sequence); waitFor(counted) }; false }
        }
        assertEquals(200, guestsOn("alonewhile-00000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
        // The whole in other words: Cy, who isn't asked again, has answered.
        meanwhile("sushila.rao", "r1", "cy@example.net", "ACCEPTED", 1) { cy() == "accepted" }
        assertEquals(200, change("alonewhile-00000-3", id, 1, "$sushila, bo@example.net", weekly.replace("Room 4", "Room 9")).first)
        assertEquals(2L to "accepted", store.organisedEvent(id)!!.sequence to cy())
        // Bo taken off that date: what he says of it as he is told doesn't count.
        meanwhile("bo@", "r2", "bo@example.net", "DECLINED", 2) { bo() == listOf("declined") }
        assertEquals(200, guestsOn("alonewhile-00000-4", id, 2, "2027-01-05", "$sushila, cy@example.net").first)
        assertEquals(3L to emptyList(), store.organisedEvent(id)!!.sequence to bo())
        // The date moved: Cy's answer to it as it was doesn't count, come meanwhile or later; one to it as it is does.
        meanwhile("sushila.rao", "r3", "cy@example.net", "TENTATIVE", 1) { cy() == "tentative" }
        assertEquals(200, guestsOn("alonewhile-00000-5", id, 3, "2027-01-05", "$sushila, cy@example.net", moved).first)
        assertNull(cy())
        assertNull(banner(answer("r4", "cy@example.net", "DECLINED", 3)))
        assertNull(cy())
        assertNotNull(banner(answer("r5", "cy@example.net", "DECLINED", 4)))
        assertEquals("declined", cy())
    }

    @Test
    fun `a guest of one date who answered, then a version that may have gone moved it, or invited them to the whole - asked again as it is now (#619)`() {
        for (whole in listOf(false, true)) {
            val n = if (whole) 1 else 2
            val id = weeklyEvent("aloneagain-0000$n-1")
            assertEquals(200, guestsOn("aloneagain-0000$n-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").first)
            message("r$n", 2_000_000_100_000, "cy@example.net", dated("aloneagain-0000$n-1@example.org", "cy@example.net", "ACCEPTED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000").replace("SEQUENCE:0", "SEQUENCE:1"))
            waitFor { "accepted" in store.organisedEvent(id)!!.dates!! }
            lose = { true }
            val (_, body) = if (whole) change("aloneagain-0000$n-3", id, 1, "$sushila, bo@example.net, cy@example.net", weekly) else guestsOn("aloneagain-0000$n-3", id, 1, "2027-01-05", "$sushila, bo@example.net, cy@example.net", moved)
            assertEquals(true, body["uncertain"])
            lose = { false }
            sent.clear()
            assertEquals(200, change("aloneagain-0000$n-4", id, 1, "$sushila, bo@example.net", weekly.replace("Room 4", "Room 9")).first)
            // Off the whole, their calendar has none of it: the date after that.
            assertEquals(
                listOf("$sushila, bo@example.net" to "has changed: Planning") +
                    if (whole) listOf("cy@example.net" to "has taken you off the guest list for: Planning", "cy@example.net" to "has invited you to: Planning") else listOf("cy@example.net" to "has changed: Planning"),
                mails().map { it.first to it.third },
            )
            assertEquals("NEEDS-ACTION", partstats(sent.last().second.calendar!!).single()["cy@example.net"])
            assertEquals(3L, Organised(store, { null }).dates(store.organisedEvent(id)!!).single().extra.single().askedAt)
        }
    }

    @Test
    fun `guests of one date after a version that may have gone - one who had it is told it changed, a new one invited, each once (#619)`() {
        val id = weeklyEvent("alonemix-0000000-1")
        assertEquals(200, guestsOn("alonemix-0000000-2", id, 0, "2027-01-05", "$sushila, cy@example.net").first)
        lose = { true }
        assertEquals(true, guestsOn("alonemix-0000000-3", id, 1, "2027-01-05", "$sushila, cy@example.net", moved).second["uncertain"])
        lose = { false }
        sent.clear()
        assertEquals(200, guestsOn("alonemix-0000000-4", id, 1, "2027-01-05", "$sushila, cy@example.net, di@example.net").first)
        assertEquals(
            listOf("cy@example.net" to "has changed: Planning", "di@example.net" to "has invited you to: Planning", "bo@example.net" to "has taken you off the guest list for one date of: Planning"),
            mails().drop(1).map { it.first to it.third },
        )
    }

    @Test
    fun `invited to one date by a version whose first mail may have gone, theirs never sent - they are told only what is so now (#619)`() {
        val words = onDate("2027-01-05").replace("Room 4", "Room 9")
        fun tried(n: Int): String {
            val id = weeklyEvent("alonenever-0000$n-1")
            // Its words changed too: the series' guests are first, Cy and Bo after them.
            lose = { true }
            assertEquals(true, guestsOn("alonenever-0000$n-2", id, 0, "2027-01-05", "$sushila, cy@example.net", words).second["uncertain"])
            lose = { false }
            sent.clear()
            return id
        }
        // Not invited after all: nothing to cancel.
        assertEquals(200, change("alonenever-00001-3", tried(1), 0, "$sushila, bo@example.net", weekly).first)
        assertEquals(listOf("$sushila, bo@example.net" to "has changed: Planning"), mails().map { it.first to it.third })
        // Invited still: for the first time.
        assertEquals(200, guestsOn("alonenever-00002-3", tried(2), 0, "2027-01-05", "$sushila, cy@example.net", words).first)
        assertEquals(
            listOf("$sushila, bo@example.net" to "has changed: Planning", "cy@example.net" to "has invited you to: Planning", "bo@example.net" to "has taken you off the guest list for one date of: Planning"),
            mails().map { it.first to it.third },
        )
    }

    @Test
    fun `one date's guests after other words of the whole that may have gone - the mail to the series' guests names the date's (#619)`() {
        val id = weeklyEvent("alonewords-00000-1")
        lose = { true }
        assertEquals(true, change("alonewords-00000-2", id, 0, "$sushila, bo@example.net", weekly.replace("Room 4", "Room 9")).second["uncertain"])
        lose = { false }
        assertEquals(200, guestsOn("alonewords-00000-3", id, 0, "2027-01-05", "$sushila, cy@example.net").first)
        val first = sent.first().second
        assertEquals("REQUEST" to "$sushila, bo@example.net", mails().first().let { it.second to it.first })
        assertTrue("has changed one date of: Planning" in first.text && "Guests: ada.lovelace@example.org, Sushila Rao, cy@example.net" in first.text, first.text)
        assertTrue("Guests: ada.lovelace@example.org, Sushila Rao, cy@example.net" in first.html!!, first.html)
    }

    @Test
    fun `a change of one date tried by an older Mail, which kept no mail with it - Send again says the same (#619)`() {
        val id = weeklyEvent("aloneolder-00000-1")
        val tried = mutableListOf<SendRequest>()
        lose = { tried += it; true }
        assertEquals(true, changeDate("aloneolder-00000-2", id, 0, "2027-01-05", moved).second["uncertain"])
        lose = { false }
        val attempt = store.eventTries(id).last()
        val next = json.readValue<Map<String, Any?>>(attempt.next)
        assertNotNull(next["dateMail"])
        store.saveEventTry(attempt.copy(next = json.writeValueAsString(next - "dateMail" - "dateMails")))
        assertEquals(200, changeDate("aloneolder-00000-2", id, 0, "2027-01-05", moved, ""","retry":true,"anyway":true""").first)
        assertEquals(tried.single().let { listOf(it.to, it.subject, it.text, it.html, it.calendar) }, sent.single().second.let { listOf(it.to, it.subject, it.text, it.html, it.calendar) })
    }

    @Test
    fun `the account's own address among one date's guests isn't one of them (#262, #619)`() {
        val id = weeklyEvent("aloneown-0000000-1")
        assertEquals(400 to "Add someone to invite.", guestsOn("aloneown-0000000-2", id, 0, "2027-01-05", "ada.lovelace@example.org").let { it.first to it.second["error"] })
        assertEquals(200, guestsOn("aloneown-0000000-3", id, 0, "2027-01-05", "$sushila, bo@example.net, ada.lovelace@example.org, cy@example.net").first)
        assertEquals(listOf("cy@example.net"), mails().map { it.first })
    }

    @Test
    fun `changed from a date on, the new invitation lost and then edited - guests of one date in it are invited, once (#619)`() {
        val id = weeklyEvent("alonehalf-000000-1")
        assertEquals(200, guestsOn("alonehalf-000000-2", id, 0, "2027-01-26", "$sushila, cy@example.net").first)
        lose = { "has invited you to" in it.text }
        assertEquals(true, changeFrom("alonehalf-000000-3", id, 1, "2027-01-19", weeklyFrom("2027-01-19").replace("Room 4", "Room 9")).second["uncertain"])
        lose = { false }
        sent.clear()
        repeat(2) {
            assertEquals(200, changeFrom("alonehalf-000000-3", id, 1, "2027-01-19", weeklyFrom("2027-01-19").replace("Room 4", "Room 2"), extra = ""","retry":true""").first)
        }
        assertEquals(
            listOf("$sushila, bo@example.net" to "has changed: Planning", "cy@example.net" to "has invited you to: Planning", "bo@example.net" to "has taken you off the guest list for one date of: Planning"),
            mails().map { it.first to it.third },
        )
    }

    @Test
    fun `a repeating event changed from a date on, with guests of one date alone - they are invited to it in the new one (#619)`() {
        val id = weeklyEvent("alonesplit-00000-1")
        assertEquals(200, guestsOn("alonesplit-00000-2", id, 0, "2027-01-26", "$sushila, cy@example.net").first)
        sent.clear()
        assertEquals(200, changeFrom("alonesplit-00000-3", id, 1, "2027-01-19", weeklyFrom("2027-01-19").replace("Room 4", "Room 9")).first)
        assertEquals(
            listOf(
                "$sushila, bo@example.net" to "has changed, from Tue 19 Jan 2027 on: Planning", "cy@example.net" to "has cancelled: Planning",
                "$sushila, bo@example.net" to "has invited you to: Planning", "cy@example.net" to "has invited you to: Planning", "bo@example.net" to "has taken you off the guest list for one date of: Planning",
            ),
            mails().map { it.first to it.third },
        )
    }

    @Test
    fun `changed from a date on, one guest's cancellation of a date after it - its copy says that date is off only where the new invitation doesn't have it (#619)`() {
        val id = weeklyEvent("alonesaidoff-000-1")
        fun copyOf(name: String, calendar: String) = message(name, 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", calendar, listOf("SENT"))
        fun said(copy: String) = banner(copy)!!.let { it["cancelled"] to it["why"] }
        val whole = "You’ve changed the whole event since. The newest invitation is in Sent."
        assertEquals(200, guestsOn("alonesaidoff-000-2", id, 0, "2027-01-26", "$sushila, cy@example.net").first)
        val bo = copyOf("s1", sent.last().second.calendar!!)
        assertEquals(200, cancelDate("alonesaidoff-000-3", id, 1, "2027-02-02").first)
        val all = copyOf("s2", sent.last().second.calendar!!)
        sent.clear()
        // The new invitation not gone: nobody has those dates.
        refuse = { it.subject.startsWith("Invitation: ") }
        assertEquals(502, changeFrom("alonesaidoff-000-4", id, 2, "2027-01-19", weeklyFrom("2027-01-19")).first)
        refuse = { false }
        val cy = copyOf("s3", sent.first { it.second.to == "cy@example.net" }.second.calendar!!)
        assertEquals(List(3) { true to null }, listOf(bo, all, cy).map(::said))
        assertEquals(200, changeFrom("alonesaidoff-000-4", id, 2, "2027-01-19", weeklyFrom("2027-01-19"), extra = ""","retry":true""").first)
        assertEquals(listOf(false to "You took bo@example.net off this date.", true to null, false to whole), listOf(bo, all, cy).map(::said))
        // The new one changed from a later date on in its turn, then that one cancelled.
        val new = OrganisedEventNode.idOf(acct, "alonesaidoff-000-4@example.org")
        assertEquals(200, changeFrom("alonesaidoff-000-5", new, 0, "2027-01-26", weeklyFrom("2027-01-26")).first)
        assertEquals(listOf(false to "You took bo@example.net off this date.", true to null, false to whole), listOf(bo, all, cy).map(::said))
        assertEquals(200, cancel("alonesaidoff-000-6", OrganisedEventNode.idOf(acct, "alonesaidoff-000-5@example.org"), 0).first)
        assertEquals(List(3) { true to null }, listOf(bo, all, cy).map(::said))
    }

    @Test
    fun `changed from a date on, to another time, day or no repeat - a copy of a cancellation says that date is off where the new invitation has none on that day, or has it off (#619)`() {
        val whole = "You’ve changed the whole event since. The newest invitation is in Sent."
        for ((n, event) in listOf(weeklyFrom("2027-01-19").replace("08:00", "08:30"), weeklyFrom("2027-01-20"), onDate("2027-01-19")).withIndex()) {
            val id = weeklyEvent("alonemoved-0000$n-1")
            fun copyOf(name: String, calendar: String) = message("$name$n", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", calendar, listOf("SENT"))
            fun said(copy: String) = banner(copy)!!.let { it["cancelled"] to it["why"] }
            assertEquals(200, guestsOn("alonemoved-0000$n-2", id, 0, "2027-01-26", "$sushila, cy@example.net").first)
            val bo = copyOf("bo", sent.last().second.calendar!!)
            assertEquals(200, changeFrom("alonemoved-0000$n-3", id, 1, "2027-01-19", event).first)
            val cy = copyOf("cy", sent.first { it.second.to == "cy@example.net" && it.second.calendarMethod == "CANCEL" }.second.calendar!!)
            assertEquals(if (n == 0) listOf(false to whole, false to "You took cy@example.net off this date.") else List(2) { true to null }, listOf(bo, cy).map(::said))
            if (n > 0) continue
            assertEquals(200, cancelDate("alonemoved-0000$n-4", OrganisedEventNode.idOf(acct, "alonemoved-0000$n-3@example.org"), 0, "2027-01-26").first)
            assertEquals(List(2) { true to null }, listOf(bo, cy).map(::said))
        }
    }

    @Test
    fun `changed from a date on, then the first half from an earlier one - the copy of one guest's cancellation still finds the date in the first new invitation (#619)`() {
        val id = weeklyEvent("alonetwice-0000-1")
        assertEquals(200, guestsOn("alonetwice-0000-2", id, 0, "2027-03-02", "$sushila, cy@example.net").first)
        val bo = sentCopy("bo", 1)
        assertEquals(200, changeFrom("alonetwice-0000-3", id, 1, "2027-02-16", weeklyFrom("2027-02-16")).first)
        fun said() = banner(bo)!!.let { it["cancelled"] to it["why"] }
        val off = false to "You took bo@example.net off this date."
        assertEquals(off, said())
        // What goes on from there ends where the first new one begins, and goes on in that.
        assertEquals(200, changeFrom("alonetwice-0000-4", id, 2, "2027-01-19", weeklyFrom("2027-01-19").replace("2027-06-29", "2027-02-09")).first)
        assertEquals(off, said())
        assertEquals(200, cancel("alonetwice-0000-5", OrganisedEventNode.idOf(acct, "alonetwice-0000-4@example.org"), 0).first)
        assertEquals(off, said())
        assertEquals(200, cancelDate("alonetwice-0000-6", OrganisedEventNode.idOf(acct, "alonetwice-0000-3@example.org"), 0, "2027-03-02").first)
        assertEquals(true to null, said())
    }

    @Test
    fun `a repeating event changed from a date on that ends with that date, changed on its own before - it is as the window has it (#625)`() {
        val id = weeklyEvent("keptcut-000000-1")
        assertEquals(200, guestsOn("keptcut-000000-2", id, 0, "2027-01-19", "$sushila, cy@example.net", onDate("2027-01-19").replace("Room 4", "Room 9")).first)
        sent.clear()
        val cut = weeklyFrom("2027-01-19").replace(Regex(""""repeat":\{.*?}"""), """"repeat":{"every":"weekly","until":"2027-01-25"}""").replace("Room 4", "Room 2")
        assertEquals(200, changeFrom("keptcut-000000-3", id, 1, "2027-01-19", cut).first)
        val new = sent.map { it.second }.single { it.text.startsWith("ada.lovelace@example.org has invited you to") }
        assertEquals("$sushila, bo@example.net", new.to.replace("\"", ""))
        assertTrue("LOCATION:Room 2" in events(new.calendar!!).single(), new.calendar)
        assertTrue("Except" !in new.text, new.text)
        // Cy, who had that date alone, is told it is off.
        assertEquals(listOf("CANCEL"), sent.filter { it.second.to == "cy@example.net" }.map { it.second.calendarMethod })
    }

    @Test
    fun `off one date, sent the whole and then told of that date - above the whole, the next change above both, for everyone (#631)`() {
        fun sequences() = sent.map { (_, m) -> m.to.replace("\"", "") to events(m.calendar!!).map { e -> e.single { it.startsWith("SEQUENCE:") }.substringAfter(":").toInt() }.max() }
        val id = weeklyEvent("abovewhole-000-1")
        assertEquals(200, guestsOn("abovewhole-000-2", id, 0, "2027-01-26", "$sushila, cy@example.net").first)
        sent.clear()
        // A new invitation from the date before: nothing has been sent of it yet.
        assertEquals(200, changeFrom("abovewhole-000-3", id, 1, "2027-01-19", weeklyFrom("2027-01-19")).first)
        assertEquals(listOf("$sushila, bo@example.net" to 0, "cy@example.net" to 0, "bo@example.net" to 1), sequences().takeLast(3))
        val off = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))
        assertEquals(false to "You took bo@example.net off this date.", banner(off)!!.let { it["cancelled"] to it["why"] })
        val new = OrganisedEventNode.idOf(acct, "abovewhole-000-3@example.org")
        sent.clear()
        // Above what Bo has: a change that may have gone counts the same.
        lose = { true }
        assertEquals(502, change("abovewhole-000-4", new, 0, "$sushila, bo@example.net", weeklyFrom("2027-01-19").replace("Room 4", "Room 8")).first)
        lose = { false }
        assertEquals(200, change("abovewhole-000-5", new, 0, "$sushila, bo@example.net", weeklyFrom("2027-01-19").replace("Room 4", "Room 9")).first)
        assertEquals("$sushila, bo@example.net" to 4, sequences().last { it.first == "$sushila, bo@example.net" })
        assertEquals(false to "You took bo@example.net off this date.", banner(off)!!.let { it["cancelled"] to it["why"] })
        // One date's own change tells nobody else: it takes the next number, and so does the one after it.
        val at = store.organisedEvent(new)!!.sequence
        assertEquals(200, guestsOn("abovewhole-000-6", new, at, "2027-02-02", "$sushila, bo@example.net, cy@example.net").first)
        assertEquals(200, guestsOn("abovewhole-000-7", new, store.organisedEvent(new)!!.sequence, "2027-02-02", sushila).first)
        assertEquals(1, store.organisedEvent(new)!!.sequence - sent.first { it.second.to == "cy@example.net" }.second.let { m -> events(m.calendar!!).single().single { it.startsWith("SEQUENCE:") }.substringAfter(":").toLong() })
    }

    @Test
    fun `guests of one date by a version that may have gone - told of what it is now (#619)`() {
        val id = weeklyEvent("alonelost-000000-1")
        lose = { true }
        assertEquals(true, guestsOn("alonelost-000000-2", id, 0, "2027-01-05", "$sushila, bo@example.net, cy@example.net").second["uncertain"])
        lose = { false }
        sent.clear()
        assertEquals(200, change("alonelost-000000-3", id, 0, "$sushila, bo@example.net", weekly.replace("Room 4", "Room 9")).first)
        assertEquals(listOf(Triple("$sushila, bo@example.net", "REQUEST", "has changed: Planning"), Triple("cy@example.net", "CANCEL", "has cancelled: Planning")), mails())
    }

    @Test
    fun `one date after a version that may have gone - the guests are sent the whole event as it is, whatever that one said (#567)`() {
        val sendId = "unsure-0000000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        lose = { true }
        assertEquals(true, changeDate("unsure-0000000-2", eventId, 0, "2027-01-05", moved).second["uncertain"])
        lose = { false }
        assertEquals(200, cancelDate("unsure-0000000-3", eventId, 0, "2027-01-12").first)
        val whole = sent.last().second
        assertEquals("REQUEST", whole.calendarMethod)
        // Those who had the first have more than one date changed by this.
        assertTrue(whole.text.startsWith("ada.lovelace@example.org has changed: Planning") && "\n\nExcept:\nTue 12 Jan 2027: cancelled\n\n" in whole.text, whole.text)
        val series = events(whole.calendar!!).single()
        assertTrue("SEQUENCE:2" in series && "EXDATE;TZID=Australia/Sydney:20270112T080000" in series && series.any { it.startsWith("RRULE:") }, "$series")
        assertEquals(2, store.organisedEvent(eventId)!!.sequence)
        // The whole cancelled after: nothing of its dates is left to say.
        assertEquals(200, cancel("unsure-0000000-4", eventId, 2).first)
        assertEquals("CANCEL" to 1, sent.last().second.let { it.calendarMethod to events(it.calendar!!).size })
    }

    @Test
    fun `a moved date's answers are its own - one for all of the event, to a version before the move, leaves them, and to one since is for that date too (#567)`() {
        val sushila = "sushila.rao@example.com"
        val bo = "bo@example.net"
        val sendId = "ownanswer-0000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
        assertEquals(200, changeDate("ownanswer-0000-2", eventId, 0, "2027-01-05", moved).first)
        val copy2 = message("s2", 2_000_000_100_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))
        fun forDate(from: String, answer: String) = dated(uid, from, answer, "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000").replace("SEQUENCE:0", "SEQUENCE:1")
        // Bo: the date, then the first invitation. Sushila the same, hers read the other way about.
        message("r1", 2_000_000_200_000, bo, forDate(bo, "ACCEPTED"))
        waitFor { answers(copy2) == listOf(null, "accepted") }
        message("r2", 2_000_000_300_000, bo, reply(uid, bo to "DECLINED"))
        message("r3", 2_000_000_300_000, sushila, reply(uid, sushila to "ACCEPTED"))
        waitFor { answers(copy) == listOf("accepted", "declined") }
        assertEquals(listOf(null, "accepted"), answers(copy2))
        message("r4", 2_000_000_200_000, sushila, forDate(sushila, "TENTATIVE"))
        waitFor { answers(copy2) == listOf("tentative", "accepted") }
        // All of it sent again, the date in it as it is: an answer to that is for the date too.
        assertEquals(200, change("ownanswer-0000-3", eventId, 1, "Sushila Rao <$sushila>, $bo", weekly.replace("Bring the numbers.", "Bring lunch.")).first)
        message("r5", 2_000_000_400_000, sushila, reply(uid, sushila to "DECLINED").replace("SEQUENCE:0", "SEQUENCE:2"))
        waitFor { answers(copy2) == listOf("declined", "accepted") }
    }

    @Test
    fun `a moved date cancelled - at the time the guests have it, and the same on a retry (#567)`() {
        val sendId = "movedgone-0000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, changeDate("movedgone-0000-2", eventId, 0, "2027-01-05", moved).first)
        val tried = mutableListOf<SendRequest>()
        lose = { tried += it; true }
        assertEquals(true, cancelDate("movedgone-0000-3", eventId, 1, "2027-01-05").second["uncertain"])
        lose = { false }
        assertEquals(200, cancelDate("movedgone-0000-3", eventId, 1, "2027-01-05", ""","retry":true,"anyway":true""").first)
        val gone = sent.last().second
        assertEquals("Cancelled: Planning @ Wed 6 Jan 2027 10:00 - 11:00 (AEDT)", gone.subject)
        assertTrue(events(gone.calendar!!).single().containsAll(listOf("RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000", "DTSTART;TZID=Australia/Sydney:20270106T100000", "STATUS:CANCELLED")), gone.calendar)
        assertEquals(tried.single().let { listOf(it.subject, it.text, it.to, it.calendar) }, gone.let { listOf(it.subject, it.text, it.to, it.calendar) })
    }

    @Test
    fun `one date's change that may have gone, found in Sent - it isn't said that the whole was changed since (#567)`() {
        val sendId = "foundsent-0000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        var went: String? = null
        lose = { went = it.calendar; true }
        assertEquals(true, changeDate("foundsent-0000-2", eventId, 0, "2027-01-05", moved).second["uncertain"])
        val copy = message("s2", 2_000_000_100_000, "Ada Lovelace <ada.lovelace@example.org>", went!!, listOf("SENT"))
        assertEquals("You organised this event.", banner(copy)!!["why"])
    }

    @Test
    fun `a moved date's second change that may have gone, then another date's - its copy doesn't say that date is as it was tried (#567)`() {
        for ((n, press) in listOf<(String, String) -> Pair<Int, Map<String, Any?>>>(
            { id, event -> changeDate(id, event, 1, "2027-01-05", moved.replace("10:00", "10:30")) },
            { id, event -> cancelDate(id, event, 1, "2027-01-05") },
        ).withIndex()) {
            val sendId = "triedcopy-0000-$n-1"
            assertEquals(200, invite(sendId, event = weekly).first)
            val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
            assertEquals(200, changeDate("triedcopy-0000-$n-2", eventId, 0, "2027-01-05", moved).first)
            val kept = message("s$n-1", 2_000_000_100_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))
            var went: String? = null
            lose = { went = it.calendar; true }
            assertEquals(true, press("triedcopy-0000-$n-3", eventId).second["uncertain"])
            lose = { false }
            assertEquals(200, cancelDate("triedcopy-0000-$n-4", eventId, 1, "2027-01-12").first)
            val tried = banner(message("s$n-2", 2_000_000_200_000, "Ada Lovelace <ada.lovelace@example.org>", went!!, listOf("SENT")))!!
            assertEquals(listOf(false, null, "You’ve changed the whole event since. The newest invitation is in Sent."), listOf(tried["cancelled"], tried["planned"], tried["why"]))
            // The copy of what that date still is can be changed.
            assertEquals(listOf("2027-01-05", 3, null), banner(kept)!!.let { listOf(it["day"], it["sequence"], it["why"]) })
        }
    }

    @Test
    fun `one taken off and not told yet is told after a change of one date (#567)`() {
        val sendId = "stilltold-0000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        refuse = { it.calendarMethod == "CANCEL" }
        assertEquals(502, change("stilltold-0000-2", eventId, 0, "Sushila Rao <sushila.rao@example.com>", weekly).first)
        refuse = { false }
        assertEquals(200, changeDate("stilltold-0000-3", eventId, 1, "2027-01-05", moved).first)
        assertEquals(listOf("REQUEST" to "\"Sushila Rao\" <sushila.rao@example.com>", "CANCEL" to "bo@example.net"), sent.takeLast(2).map { it.second.calendarMethod to it.second.to })
        assertNull(store.organisedEvent(eventId)!!.untold)
    }

    @Test
    fun `one date after a move of the whole that may have gone - it is kept, all said as it is, and everyone asked again (#567)`() {
        val sendId = "maymove-000000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        lose = { true }
        assertEquals(true, change("maymove-000000-2", eventId, 0, "Sushila Rao <sushila.rao@example.com>, bo@example.net", weekly.replace("08:00", "08:30")).second["uncertain"])
        lose = { false }
        assertEquals(200, changeDate("maymove-000000-3", eventId, 0, "2027-01-05", moved).first)
        val (series, one) = events(sent.last().second.calendar!!)
        assertTrue("DTSTART;TZID=Australia/Sydney:20261222T080000" in series && "SEQUENCE:2" in series, "$series")
        assertTrue("RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000" in one && "DTSTART;TZID=Australia/Sydney:20270106T100000" in one, "$one")
        assertTrue(partstats(sent.last().second.calendar!!).all { it.values.toSet() == setOf("NEEDS-ACTION") })
    }

    @Test
    fun `one date after a move or a cancellation of the whole that may have gone - the words say all of it, as everyone is asked again (#567)`() {
        for ((n, press) in listOf<(String, String) -> Pair<Int, Map<String, Any?>>>(
            { id, event -> change(id, event, 0, "Sushila Rao <sushila.rao@example.com>, bo@example.net", weekly.replace("08:00", "08:30")) },
            { id, event -> cancel(id, event, 0) },
        ).withIndex()) {
            val sendId = "allwords-0000-$n-1"
            assertEquals(200, invite(sendId, event = weekly).first)
            val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
            lose = { true }
            assertEquals(true, press("allwords-0000-$n-2", eventId).second["uncertain"])
            val tried = mutableListOf<SendRequest>()
            lose = { tried += it; true }
            assertEquals(true, cancelDate("allwords-0000-$n-3", eventId, 0, "2027-01-12").second["uncertain"])
            lose = { false }
            assertEquals(200, cancelDate("allwords-0000-$n-3", eventId, 0, "2027-01-12", ""","retry":true,"anyway":true""").first)
            val whole = sent.last().second
            assertEquals("REQUEST", whole.calendarMethod)
            assertEquals("Updated invitation: Planning @ Tue 22 Dec 2026 8:00 - 9:00 (Sydney time), every week on Tuesday", whole.subject)
            assertTrue(whole.text.startsWith("ada.lovelace@example.org has changed: Planning\n\nWhen: Tue 22 Dec 2026 8:00") && "\n\nExcept:\nTue 12 Jan 2027: cancelled\n\n" in whole.text, whole.text)
            assertEquals(tried.single().let { listOf(it.subject, it.text, it.calendar) }, whole.let { listOf(it.subject, it.text, it.calendar) })
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a date moved twice, and back - asked again each time, and never said to have been at the series' time (#567)`() {
        val sendId = "movetwice-0000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, changeDate("movetwice-0000-2", eventId, 0, "2027-01-05", moved).first)
        assertEquals(200, changeDate("movetwice-0000-3", eventId, 1, "2027-01-05", moved.replace("10:00", "10:30")).first)
        assertTrue("\n\nInstead of: Tue 5 Jan 2027 8:00 - 9:00 (AEDT)\n\nWhen: Wed 6 Jan 2027 10:30 - 11:00 (AEDT)\n\n" in sent.last().second.text && "Was:" !in sent.last().second.text, sent.last().second.text)
        assertEquals(200, changeDate("movetwice-0000-4", eventId, 2, "2027-01-05", meeting.replace("2026-12-22", "2027-01-05")).first)
        assertTrue("Instead of" !in sent.last().second.text, sent.last().second.text)
        assertEquals(3, json.readValue<List<Map<String, Any?>>>(store.organisedEvent(eventId)!!.dates!!).single()["askedAt"])
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `the dates offered to change are the next to come, 52 at most (#567)`() {
        fun offered(sendId: String, event: String): List<String> {
            assertEquals(200, invite(sendId, event = event).first)
            val copy = message(sendId, 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))
            return (banner(copy)!!["dates"] as List<Map<String, Any?>>).map { it["day"] as String }
        }
        val ahead = offered("offered-000000-1", meeting.replace("2026-12-22", "2099-12-22").replace("}", ""","repeat":{"every":"weekly"}}"""))
        assertEquals(52, ahead.size)
        assertEquals(listOf("2099-12-22", "2099-12-29"), ahead.take(2))
        // Begun years ago: none gone by.
        val begun = offered("offered-000000-2", meeting.replace("2026-12-22", "2020-01-07").replace("}", ""","repeat":{"every":"daily"}}"""))
        assertEquals(52, begun.size)
        assertTrue(begun.first() >= LocalDate.now(ZoneId.of("Australia/Sydney")).minusDays(1).toString(), begun.first())
    }

    @Test
    fun `the whole changed after one date's change that may have gone - everyone is asked again, for that date too (#567)`() {
        val bo = "bo@example.net"
        val sendId = "maydate-000000-1"
        assertEquals(200, invite(sendId, to = bo, event = weekly).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        message("r1", 2_000_000_100_000, bo, reply("$sendId@example.org", bo to "ACCEPTED"))
        waitFor { answersOf(eventId).single().second == "accepted" }
        lose = { true }
        assertEquals(true, cancelDate("maydate-000000-2", eventId, 0, "2027-01-05").second["uncertain"])
        lose = { false }
        assertEquals(200, change("maydate-000000-3", eventId, 0, bo, weekly.replace("Room 4", "Room 9")).first)
        assertEquals(listOf(mapOf(bo to "NEEDS-ACTION")), partstats(sent.last().second.calendar!!))
        assertEquals(listOf(bo to null), answersOf(eventId))
    }

    @Test
    fun `one day of an all-day repeating event, moved and cancelled by its days (#567)`() {
        val sendId = "alldays-000000-1"
        val stocktake = """{"summary":"Stocktake","date":"2026-12-31","allDay":true}"""
        assertEquals(200, invite(sendId, event = stocktake.replace("}", ""","repeat":{"every":"monthlyLast","times":4}}""")).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, changeDate("alldays-000000-2", eventId, 0, "2027-01-28", stocktake.replace("2026-12-31", "2027-01-29")).first)
        assertTrue(events(sent.last().second.calendar!!).single().containsAll(listOf("RECURRENCE-ID;VALUE=DATE:20270128", "DTSTART;VALUE=DATE:20270129", "DTEND;VALUE=DATE:20270130")), sent.last().second.calendar)
        assertEquals("One date can’t be set in another way than the event’s others, so nothing was sent.", changeDate("alldays-000000-3", eventId, 1, "2027-02-25", moved).second["error"])
        assertEquals(200, cancelDate("alldays-000000-4", eventId, 1, "2027-02-25").first)
        assertTrue("EXDATE;VALUE=DATE:20270225" in events(store.organisedEvent(eventId)!!.calendar).first())
    }

    @Test
    fun `an answer for one date of an event in a zone whose name has no slash, the zone's rules left out, or no zone named (#586)`() {
        val sendId = "slashless-date-1"
        assertEquals(200, invite(sendId, event = weekly.replace("Australia/Sydney", "CET")).first)
        val uid = "$sendId@example.org"
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
        val bo = "bo@example.net"
        message("r1", 2_000_000_100_000, bo, dated(uid, bo, "DECLINED", "RECURRENCE-ID;TZID=CET:20270105T080000"))
        message("r2", 2_000_000_200_000, bo, dated(uid, bo, "TENTATIVE", "RECURRENCE-ID:20270112T080000"))
        message("r3", 2_000_000_300_000, bo, dated(uid, bo, "ACCEPTED", "RECURRENCE-ID:20270119T070000Z"))
        waitFor { dates(copy).last().any { it.second == "accepted" } }
        assertEquals(listOf("2027-01-05T07:00:00Z" to "declined", "2027-01-12T07:00:00Z" to "tentative", "2027-01-19T07:00:00Z" to "accepted"), dates(copy).last())
    }

    @Test
    fun `an answer for one date that names no zone is for the event's own, wherever the computer is (#586)`() {
        /** The date kept of an answer to [event] with [id], counted in New York; [kept], its calendar as it is kept. */
        fun date(n: Int, event: NewEvent, id: String, kept: (String) -> String = { it }): String? {
            val organised = Organised(store, { null }, here = { ZoneId.of("America/New_York") })
            val plan = organised.plan(SendRequest(to = "bo@example.net", subject = "", text = "", html = "", sendId = "zoneless-0000$n-1"), event.copy(repeat = Repeat("weekly")), acct, null, emptySet())
            store.saveOrganisedEvent(plan.event.copy(calendar = kept(plan.event.calendar)))
            val m = message("z$n", 2_000_000_100_000L + n, "bo@example.net", dated(plan.event.uid, "bo@example.net", "DECLINED", id), tell = false)
            organised.count(store.messages(listOf(m)).single(), store.attachmentsOf(listOf(m))[m].orEmpty()) { files.file(it.localPath!!) }
            return organised.guests(store.organisedEvent(plan.event.id)!!).single().dates.singleOrNull()?.date
        }
        val at = NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "UTC")
        assertEquals("2027-01-05T08:00:00Z", date(1, at, "RECURRENCE-ID:20270105T080000"))
        assertEquals("2027-01-05T07:00:00Z", date(2, at.copy(zone = "CET"), "RECURRENCE-ID:20270105T080000"))
        assertEquals("2027-01-04T21:00:00Z", date(3, at.copy(zone = "Australia/Sydney"), "RECURRENCE-ID:20270105T080000"))
        assertEquals("2027-01-05", date(4, NewEvent("Planning", "2026-12-22", allDay = true), "RECURRENCE-ID:20270105T000000"))
        // One that repeats in a way Mail can't say: its zone is known all the same.
        assertEquals("2027-01-04T21:00:00Z", date(5, at.copy(zone = "Australia/Sydney"), "RECURRENCE-ID:20270105T080000") { it.replace("FREQ=WEEKLY", "FREQ=WEEKLY;INTERVAL=2") })
    }

    @Test
    fun `an answer for one date of a repeating event counts for that date only, until all of it is answered (#242)`() {
        val sendId = "dates-00000000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val uid = "$sendId@example.org"
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
        val bo = "bo@example.net"
        message("r1", 2_000_000_100_000, bo, reply(uid, bo to "ACCEPTED"))
        // 5 January at 8:00 in Sydney, as Google says it; 12 January in UTC.
        val no = message("r2", 2_000_000_200_000, bo, dated(uid, bo, "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000"))
        message("r3", 2_000_000_300_000, bo, dated(uid, bo, "TENTATIVE", "RECURRENCE-ID:20270111T210000Z"))
        waitFor { dates(copy).last().size == 2 }
        assertEquals(listOf(null, "accepted"), answers(copy))
        assertEquals(listOf("2027-01-04T21:00:00Z" to "declined", "2027-01-11T21:00:00Z" to "tentative"), dates(copy).last())
        assertEquals(emptyList(), dates(copy).first())
        val said = banner(no)!!["reply"] as Map<*, *>
        assertEquals("declined" to "2027-01-04T21:00:00Z", said["answer"] to said["date"])
        // The newest for a date counts, in whatever order they come; a date is the same one however it is written.
        message("r4", 2_000_000_150_000, bo, dated(uid, bo, "ACCEPTED", "RECURRENCE-ID:20270104T210000Z"))
        message("r5", 2_000_000_350_000, bo, dated(uid, bo, "ACCEPTED", "RECURRENCE-ID;TZID=Australia/Sydney:20270112T080000"))
        waitFor { dates(copy).last().last().second == "accepted" }
        assertEquals("declined", dates(copy).last().first().second)
        // Not one date (this and all after), passed on for a date, or from someone not asked: no answer.
        for ((id, from, calendar) in listOf(
            Triple("r6", bo, dated(uid, bo, "DECLINED", "RECURRENCE-ID;RANGE=THISANDFUTURE;TZID=Australia/Sydney:20270119T080000")),
            Triple("r7", bo, dated(uid, bo, "DELEGATED", "RECURRENCE-ID;TZID=Australia/Sydney:20270119T080000")),
            Triple("r8", "mallory@example.com", dated(uid, "mallory@example.com", "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270119T080000")),
            // No year a meeting is in, which the page couldn't show.
            Triple("rc", bo, dated(uid, bo, "DECLINED", "RECURRENCE-ID:00120105T080000Z")),
            Triple("rd", bo, dated(uid, bo, "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:00000101T080000")),
            Triple("re", bo, dated(uid, bo, "DECLINED", "RECURRENCE-ID;VALUE=DATE:99991231")),
        )) assertNull(banner(message(id, 2_000_000_360_000, from, calendar)), id)
        assertEquals(2, dates(copy).last().size)
        // Answered for all of it since: that is what counts, for every date; one for a date sent before it, but later to come, changes nothing.
        message("r9", 2_000_000_400_000, bo, reply(uid, bo to "DECLINED"))
        waitFor { answers(copy).last() == "declined" }
        message("ra", 2_000_000_390_000, bo, dated(uid, bo, "ACCEPTED", "RECURRENCE-ID:20270118T210000Z"))
        message("rb", 2_000_000_500_000, bo, dated(uid, bo, "ACCEPTED", "RECURRENCE-ID:20270125T210000Z"))
        waitFor { dates(copy).last().isNotEmpty() }
        assertEquals(listOf("2027-01-25T21:00:00Z" to "accepted"), dates(copy).last())
        assertEquals(listOf(null, "declined"), answers(copy))
    }

    @Test
    fun `a reply that answers all of a repeating event and single dates too - each counts, as in replies of their own (#576)`() {
        val sendId = "several-000000-1"
        assertEquals(200, invite(sendId, event = weekly).first)
        val uid = "$sendId@example.org"
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
        val bo = "bo@example.net"
        fun events(calendar: String) = calendar.substring(calendar.indexOf("BEGIN:VEVENT"), calendar.indexOf("END:VCALENDAR"))
        /** One calendar with the events of [all]. */
        fun together(vararg all: String) = all.first().replace("END:VCALENDAR", all.drop(1).joinToString("") { events(it) } + "END:VCALENDAR")
        val no = dated(uid, bo, "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000")
        val maybe = dated(uid, bo, "TENTATIVE", "RECURRENCE-ID:20270111T210000Z")
        // The whole's answer first or not, it is the dates' own that count for them.
        val r1 = message("r1", 2_000_000_100_000, bo, together(no, reply(uid, bo to "ACCEPTED"), maybe, dated("other@example.org", bo, "DECLINED", "RECURRENCE-ID:20270118T210000Z")))
        waitFor { answers(copy).last() == "accepted" }
        val both = listOf("2027-01-04T21:00:00Z" to "declined", "2027-01-11T21:00:00Z" to "tentative")
        assertEquals(both, dates(copy).last())
        fun said(id: String) = (banner(id)!!["reply"] as Map<*, *>).let { r -> Triple(r["answer"], r["date"], (r["dates"] as List<*>?).orEmpty().map { d -> (d as Map<*, *>)["date"] to d["answer"] }) }
        assertEquals(Triple("accepted", null, both), said(r1))
        assertEquals(both, dates(copy).last(), "read again, it is counted once")
        // Dates alone, no answer to the whole.
        val r2 = message("r2", 2_000_000_200_000, bo, together(dated(uid, bo, "ACCEPTED", "RECURRENCE-ID:20270118T210000Z"), dated(uid, bo, "DECLINED", "RECURRENCE-ID:20270125T210000Z")))
        waitFor { dates(copy).last().size == 4 }
        assertEquals(Triple("accepted", "2027-01-18T21:00:00Z", listOf("2027-01-25T21:00:00Z" to "declined")), said(r2))
        assertEquals("accepted", answers(copy).last())
        // All of it not answered yet, or passed on: the dates' own answers count still.
        val r3 = message("r3", 2_000_000_300_000, bo, together(reply(uid, bo to "NEEDS-ACTION"), dated(uid, bo, "DECLINED", "RECURRENCE-ID:20270201T210000Z")))
        assertEquals(Triple("declined", "2027-02-01T21:00:00Z", emptyList()), said(r3))
        val passed = reply(uid, bo to "DELEGATED").replace("PARTSTAT=DELEGATED;", "PARTSTAT=DELEGATED;DELEGATED-TO=\"mailto:kai@example.com\";")
        val r4 = message("r4", 2_000_000_400_000, bo, together(passed, dated(uid, bo, "TENTATIVE", "RECURRENCE-ID:20270208T210000Z")))
        assertEquals(Triple(null, null, listOf("2027-02-08T21:00:00Z" to "tentative")), said(r4))
        assertEquals(6, dates(copy).last().size)
        assertEquals("accepted", answers(copy).last())
    }

    @Test
    fun `a reply with several answers - a moved date's own counts over the whole's, and opened again nothing is written (#576)`() {
        val bo = "bo@example.net"
        val sendId = "severalmoved-0-1"
        assertEquals(200, invite(sendId, to = bo, event = weekly).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        assertEquals(200, changeDate("severalmoved-0-2", eventId, 0, "2027-01-05", moved).first)
        val copy = message("s2", 2_000_000_100_000, "Ada Lovelace <ada.lovelace@example.org>", sent.last().second.calendar!!, listOf("SENT"))
        val no = dated(uid, bo, "DECLINED", "RECURRENCE-ID;TZID=Australia/Sydney:20270105T080000")
        val both = reply(uid, bo to "ACCEPTED").replace("END:VCALENDAR", no.substring(no.indexOf("BEGIN:VEVENT"))).replace("SEQUENCE:0", "SEQUENCE:1")
        val r1 = message("r1", 2_000_000_200_000, bo, both)
        waitFor { answersOf(eventId) == listOf(bo to "accepted") }
        assertEquals(listOf("declined"), answers(copy))
        val told = AtomicInteger()
        store.changes.listen { kind, _ -> if (kind == Changes.Kind.ANSWERS) told.incrementAndGet() }.use {
            repeat(2) { assertEquals("accepted", (banner(r1)!!["reply"] as Map<*, *>)["answer"]) }
        }
        assertEquals(0, told.get())
        assertEquals(listOf("declined"), answers(copy))
    }

    @Test
    fun `an event that doesn't repeat has one answer in a reply, the whole's, whatever dates come with it (#576)`() {
        val bo = "bo@example.net"
        val sendId = "oneanswer-0000-1"
        assertEquals(200, invite(sendId, to = bo).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        val no = dated(uid, bo, "DECLINED", "RECURRENCE-ID:20270104T210000Z")
        val r1 = message("r1", 2_000_000_100_000, bo, reply(uid, bo to "ACCEPTED").replace("END:VCALENDAR", no.substring(no.indexOf("BEGIN:VEVENT"))))
        waitFor { answersOf(eventId).single().second != null }
        assertEquals(listOf(bo to "accepted"), answersOf(eventId))
        assertEquals("accepted", (banner(r1)!!["reply"] as Map<*, *>)["answer"])
        // Nor does a date's stand in for the whole's when that says nothing.
        val r2 = message("r2", 2_000_000_200_000, bo, reply(uid, bo to "NEEDS-ACTION").replace("END:VCALENDAR", no.substring(no.indexOf("BEGIN:VEVENT"))))
        assertNull(banner(r2))
        assertEquals(listOf(bo to "accepted"), answersOf(eventId))
    }

    @Test
    fun `an answer for one day of an all-day repeating event is that day's (#242)`() {
        val sendId = "days-000000000-1"
        assertEquals(200, invite(sendId, event = """{"summary":"Stocktake","date":"2026-12-31","allDay":true,"repeat":{"every":"monthlyLast","times":4}}""").first)
        assertTrue("\r\nRRULE:FREQ=MONTHLY;BYDAY=-1TH;COUNT=4\r\n" in sent.single().second.calendar!!, sent.single().second.calendar)
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
        message("r1", 2_000_000_100_000, "bo@example.net", dated("$sendId@example.org", "bo@example.net", "DECLINED", "RECURRENCE-ID;VALUE=DATE:20270128"))
        waitFor { dates(copy).last().isNotEmpty() }
        assertEquals(listOf("2027-01-28" to "declined"), dates(copy).last())
        // The same day, written as midnight where the guest is.
        message("r2", 2_000_000_200_000, "bo@example.net", dated("$sendId@example.org", "bo@example.net", "ACCEPTED", "RECURRENCE-ID;TZID=Australia/Sydney:20270128T000000"))
        waitFor { dates(copy).last() == listOf("2027-01-28" to "accepted") }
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

    @Test
    fun `stopped while the pass at start still waits for the first pages, it stops at once and the pass never comes (#310)`() {
        val sendId = "stops-00000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        message("r1", 2_000_000_100_000, "sushila.rao@example.com", reply("$sendId@example.org", "sushila.rao@example.com" to "ACCEPTED"), tell = false)
        val restarted = ApiServer(store, null, ServerSocket(0).use { it.localPort }, files = files, secret = secret, firstPages = FirstPages(fallbackMillis = 60_000))
        restarted.start()
        Thread.sleep(300)
        val began = System.nanoTime()
        restarted.stop()
        assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(5), "stop waited for the first pages")
        assertTrue(Thread.getAllStackTraces().keys.none { it.name == "guest-replies-start" && it.isAlive })
        Thread.sleep(300)
        assertEquals(listOf(null, null), Organised(store, { null }).guests(store.organisedEvent(eventId)!!).map { it.answer })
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
    fun `a guest typed both with the letters of their domain and as DNS has it is invited once, their answer kept by a change (#603)`() {
        val sendId = "letters-000000-1"
        val both = "info@exämple.org, info@xn--exmple-cua.org, bo@example.net"
        assertEquals(200, invite(sendId, to = both).first)
        assertEquals("info@exämple.org, bo@example.net", sent.single().second.to)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        message("r1", 2_000_000_100_000, "info@xn--exmple-cua.org", reply("$sendId@example.org", "info@xn--exmple-cua.org" to "ACCEPTED"))
        waitFor { answersOf(eventId).first().second == "accepted" }
        assertEquals(200, change("letters-000000-2", eventId, 0, both, meeting.replace("Room 4", "Room 5")).first)
        assertEquals(listOf("info@exämple.org" to "accepted", "bo@example.net" to null), answersOf(eventId))
        assertEquals(2, sent.size, "nobody is told they are off it")
    }

    @Test
    fun `an invitation to a domain with letters, tried by a Mail from before they were compared as DNS has them - asked again it is that one still (#603)`() {
        val organised = Organised(store, { null })
        fun asked() = organised.plan(SendRequest(to = "info@exämple.org, bo@example.net", subject = "", text = "", html = "", sendId = "letters-000001-1"), NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "Australia/Sydney"), acct, null, emptySet())
        // As an older Mail kept it: the guests by their addresses as typed.
        val before = asked().attempt.let { it.copy(said = it.said.replace("xn--exmple-cua", "exämple")) }
        store.saveEventTry(before)
        assertEquals(before to false, asked().let { it.attempt to it.fresh })
    }

    @Test
    fun `a guest typed both ways to a Mail from before those were one - its try asked again is that one still (#603)`() {
        val organised = Organised(store, { null })
        fun asked() = organised.plan(SendRequest(to = "info@exämple.org, info@xn--exmple-cua.org, bo@example.net", subject = "", text = "", html = "", sendId = "letters-000003-1"), NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "Australia/Sydney"), acct, null, emptySet())
        // As an older Mail kept it: each way a guest of its own.
        val before = asked().attempt.let { it.copy(said = it.said.replace(Regex(""""to":\[.*?]],"""), """"to":[["bo@example.net",null],["info@exämple.org",null],["info@xn--exmple-cua.org",null]],""")) }
        store.saveEventTry(before)
        assertEquals(before to false, asked().let { it.attempt to it.fresh })
        assertEquals("info@exämple.org, bo@example.net", asked().send.to)
    }

    @Test
    fun `an event an older Mail kept with a guest typed both ways - they are one, their last answer kept by any change (#603)`() {
        val both = listOf("info@exämple.org", "info@xn--exmple-cua.org")
        for ((i, typed) in listOf(both, both.reversed()).withIndex()) for ((j, answered) in typed.withIndex()) {
            val sendId = "older-00000-$i$j-1"
            assertEquals(200, invite(sendId, to = "${typed[0]}, other@${typed[1].substringAfter('@')}, bo@example.net", event = weekly).first)
            val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
            val kept = store.organisedEvent(eventId)!!
            val guests = (typed + "bo@example.net").map { if (it == answered) Guest(it, null, "accepted", 2_000_000_000_000, "r") else Guest(it, null) }
            store.saveOrganisedEvent(kept.copy(calendar = kept.calendar.replace("\r\n ", "").replace("other@", "info@"), guests = json.writeValueAsString(guests)))
            assertEquals(listOf(typed[0] to "accepted", "bo@example.net" to null), answersOf(eventId))
            // One date's change goes to them once, with their answer.
            assertEquals(200, changeDate("older-00000-$i$j-2", eventId, 0, "2027-01-05", moved.replace("2027-01-06", "2027-01-05").replace("10:00", "08:00").replace("11:00", "09:00").replace("Room 4", "Room 5")).first)
            assertEquals("${typed[0]}, bo@example.net", sent.last().second.to)
            assertEquals(listOf(mapOf(typed[0] to "ACCEPTED", "bo@example.net" to "NEEDS-ACTION")), partstats(sent.last().second.calendar!!))
            val sends = sent.size
            assertEquals(200, change("older-00000-$i$j-3", eventId, 1, "${both.joinToString()}, bo@example.net", weekly.replace("Room 4", "Room 6")).first)
            assertEquals(listOf(both[0] to "accepted", "bo@example.net" to null), answersOf(eventId))
            assertEquals(sends + 1, sent.size, "nobody is told they are off it")
        }
    }

    private fun change(sendId: String, eventId: String, sequence: Long, to: String, event: String = meeting, extra: String = "") =
        invite(sendId, to, event, ""","change":{"event":"$eventId","sequence":$sequence}$extra""")

    private fun cancel(sendId: String, eventId: String, sequence: Long, extra: String = "") =
        post("""{"to":"","subject":"","text":"","html":"","sendId":"$sendId","cancel":{"event":"$eventId","sequence":$sequence}$extra}""")

    private fun read(r: SendRequest) = assertNotNull(Invitation.read(r.calendar!!.toByteArray(), ZoneId.of("UTC")))
    private fun guestsOf(r: SendRequest) = read(r).attendees.drop(1).map { it.party.email to it.partstat }
    private fun answersOf(eventId: String) = Organised(store, { null }).guests(store.organisedEvent(eventId)!!).map { it.email to it.answer }

    @Test
    fun `changed after a try that went - what it says now follows as a later version, once (#241)`() {
        val sendId = "edited-0000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        // Taken back from the Outbox's failed list, its time changed and Bo taken out, then sent again with the same send id.
        fun again() = invite(sendId, to = "sushila.rao@example.com", event = meeting.replace("\"08:00\"", "\"07:00\""), extra = ""","retry":true""")
        val (status, body) = again()
        assertEquals(200, status, body.toString())
        assertEquals(eventId, body["event"])
        assertEquals(3, sent.size)
        val (update, removed) = sent.drop(1).map { it.second }
        assertEquals("REQUEST", update.calendarMethod)
        assertEquals("$sendId@example.org" to 1L, read(update).let { it.uid to it.sequence })
        assertEquals(listOf("sushila.rao@example.com" to "NEEDS-ACTION"), guestsOf(update))
        assertEquals("CANCEL" to "bo@example.net", removed.calendarMethod to removed.to)
        assertEquals(1, store.organisedEvent(eventId)!!.sequence)
        assertNull(store.organisedEvent(eventId)!!.untold)
        // The answer lost again: nothing goes twice.
        assertEquals(200, again().first)
        assertEquals(3, sent.size)
    }

    @Test
    fun `changed - everyone gets the next version, answers kept while the time is the same, a guest taken off told alone (#241)`() {
        val sendId = "change-0000000-1"
        assertEquals(200, invite(sendId).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", sent.single().second.calendar!!, listOf("SENT"))
        val shown = banner(copy)!!
        assertEquals(0, shown["sequence"])
        assertEquals("08:00" to "Australia/Sydney", (shown["planned"] as Map<*, *>).let { it["start"] to it["zone"] })
        assertEquals("Bring the numbers.", (shown["planned"] as Map<*, *>)["note"])
        message("r1", 2_000_000_100_000, "sushila.rao@example.com", reply(uid, "sushila.rao@example.com" to "ACCEPTED"))
        waitFor { answersOf(eventId).first().second == "accepted" }

        // Another room, Bo off, Kai on: the time is as it was.
        val people = "Sushila Rao <sushila.rao@example.com>, kai@example.com"
        val (status, body) = change("change-0000000-2", eventId, 0, people, meeting.replace("Room 4", "Room 5"))
        assertEquals(200 to mapOf<String, Any?>("id" to "sent2", "event" to eventId), status to body)
        val (update, removed) = sent.drop(1).map { it.second }
        assertEquals(uid to 1L, read(update).let { it.uid to it.sequence })
        assertEquals("Room 5", read(update).location)
        assertEquals(listOf("sushila.rao@example.com" to "ACCEPTED", "kai@example.com" to "NEEDS-ACTION"), guestsOf(update))
        assertTrue(update.subject.startsWith("Updated invitation: Planning @ "), update.subject)
        assertTrue(read(removed).cancelled)
        assertEquals(uid to 1L, read(removed).let { it.uid to it.sequence })
        assertEquals(listOf("bo@example.net"), guestsOf(removed).map { it.first })
        assertEquals("bo@example.net", removed.to)
        assertEquals(listOf("sushila.rao@example.com" to "accepted", "kai@example.com" to null), answersOf(eventId))
        // The first copy says there is a newer one; Bo's cancellation isn't the event's.
        val old = banner(copy)!!
        assertNull(old["organised"])
        assertEquals("You’ve changed this invitation since. The newest one is in Sent.", old["why"])
        val off = banner(message("s2", 2_000_000_200_000, "ada.lovelace@example.org", removed.calendar!!, listOf("SENT")))!!
        assertEquals(false to "You took bo@example.net off this invitation.", off["cancelled"] to off["why"])
        // An answer to the version before counts: it was to the same time.
        message("r2", 2_000_000_300_000, "sushila.rao@example.com", reply(uid, "sushila.rao@example.com" to "TENTATIVE"))
        waitFor { answersOf(eventId).first().second == "tentative" }

        // Another time: everyone asked again, and an answer to an earlier version no longer counts.
        assertEquals(200, change("change-0000000-3", eventId, 1, people, meeting.replace("08:00", "07:00")).first)
        assertEquals(4, sent.size)
        assertEquals(listOf("NEEDS-ACTION", "NEEDS-ACTION"), guestsOf(sent.last().second).map { it.second })
        val late = message("r3", 2_000_000_400_000, "sushila.rao@example.com", reply(uid, "sushila.rao@example.com" to "ACCEPTED"))
        assertNull(banner(late))
        assertEquals(listOf(null, null), answersOf(eventId).map { it.second })
        // From a page that had an older version: refused. Its calendar copy is the newest's.
        assertEquals(400, change("change-0000000-4", eventId, 1, people).first)
        assertEquals(4, sent.size)
        assertTrue("SEQUENCE:2\r\n" in Organised(store, { null }).publish(store.organisedEvent(eventId)!!))
    }

    @Test
    fun `a change edited after a try of it that went - it follows as the version after, answers kept, nobody told twice (#241)`() {
        val sendId = "again-00000000-1"
        assertEquals(200, invite(sendId).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        message("r1", 2_000_000_100_000, "sushila.rao@example.com", reply(uid, "sushila.rao@example.com" to "ACCEPTED"))
        waitFor { answersOf(eventId).first().second == "accepted" }
        val room5 = meeting.replace("Room 4", "Room 5")
        assertEquals(200, change("again-00000000-2", eventId, 0, "sushila.rao@example.com", room5).first)
        // Its answer lost, the place changed again: the same send, from the version the page had.
        fun again() = change("again-00000000-2", eventId, 0, "sushila.rao@example.com", meeting.replace("Room 4", "Room 6"), ""","retry":true""")
        assertEquals(200 to eventId, again().let { it.first to it.second["event"] })
        assertEquals(200, again().first)
        assertEquals(listOf("REQUEST" to 0L, "REQUEST" to 1L, "CANCEL" to 1L, "REQUEST" to 2L), sent.map { it.second.calendarMethod to read(it.second).sequence })
        assertEquals(uid to "Room 6", read(sent.last().second).let { it.uid to it.location })
        assertEquals(listOf("sushila.rao@example.com" to "ACCEPTED"), guestsOf(sent.last().second))
        assertEquals(2L, store.organisedEvent(eventId)!!.sequence)
        assertEquals(listOf("sushila.rao@example.com" to "accepted"), answersOf(eventId))
    }

    @Test
    fun `an answer that comes while a change of the place is going is kept (#241)`() {
        val sendId = "during-0000000-1"
        assertEquals(200, invite(sendId).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        refuse = {
            message("r1", 2_000_000_100_000, "sushila.rao@example.com", reply(uid, "sushila.rao@example.com" to "ACCEPTED"))
            waitFor { answersOf(eventId).first().second == "accepted" }
            false
        }
        assertEquals(200, change("during-0000000-2", eventId, 0, "Sushila Rao <sushila.rao@example.com>, bo@example.net", meeting.replace("Room 4", "Room 5")).first)
        // Planned before the answer came, and the event kept after it.
        assertEquals("NEEDS-ACTION", guestsOf(sent.last().second).first().second)
        assertEquals(1, store.organisedEvent(eventId)!!.sequence)
        assertEquals(listOf("accepted", null), answersOf(eventId).map { it.second })
    }

    @Test
    fun `those taken off can't be told now - Send again tells them, and sends the others nothing twice (#241)`() {
        val sendId = "untold-0000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        refuse = { it.calendarMethod == "CANCEL" }
        val (status, body) = change("untold-0000000-2", eventId, 0, "sushila.rao@example.com")
        assertEquals(502 to true, status to body["uncertain"])
        assertNotNull(store.organisedEvent(eventId)!!.untold)
        refuse = { false }
        assertEquals(200, change("untold-0000000-2", eventId, 0, "sushila.rao@example.com", extra = ""","retry":true""").first)
        assertEquals(listOf("REQUEST", "REQUEST", "CANCEL"), sent.map { it.second.calendarMethod })
        assertNull(store.organisedEvent(eventId)!!.untold)
    }

    @Test
    fun `those taken off told anyway after a change that went - the event stays the version that went (#241)`() {
        val sendId = "stays-00000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        fun again(extra: String = "") = change("stays-00000000-2", eventId, 0, "sushila.rao@example.com", extra = extra)
        lose = { it.calendarMethod == "CANCEL" }
        assertEquals(502, again().first)
        assertEquals(true, again(""","retry":true""").second["looked"])
        lose = { false }
        assertEquals(200, again(""","retry":true,"anyway":true""").first)
        assertEquals(listOf("REQUEST" to 0L, "REQUEST" to 1L, "CANCEL" to 1L), sent.map { it.second.calendarMethod to read(it.second).sequence })
        assertEquals("bo@example.net", sent.last().second.to)
        assertEquals(1L to null, store.organisedEvent(eventId)!!.let { it.sequence to it.untold })
        // So its copy in Sent is the newest still, to change or cancel.
        assertNotNull(banner(message("s2", 2_000_000_000_000, "ada.lovelace@example.org", sent[1].second.calendar!!, listOf("SENT")))!!["planned"])
    }

    @Test
    fun `the keyring locked before what was changed can follow - it waits for the keyring, then goes once (#241)`() {
        val sendId = "waits-00000000-1"
        assertEquals(200, invite(sendId).first)
        fun again() = invite(sendId, event = meeting.replace("Room 4", "Room 5"), extra = ""","retry":true""")
        lock = { true }
        assertEquals(503 to true, again().let { it.first to it.second["locked"] })
        lock = { false }
        assertEquals(200, again().first)
        assertEquals(200, again().first)
        assertEquals(listOf(0L, 1L), sent.map { read(it.second).sequence })
    }

    @Test
    fun `refused - a change with no meeting, a cancellation with one (#241)`() {
        val version = """{"event":"$acct:o:any","sequence":0}"""
        fun plain(extra: String) = post("""{"to":"bo@example.net","subject":"","text":"","html":"","sendId":"shape-00000000-1"$extra}""").first
        assertEquals(400, plain(""","change":$version"""))
        assertEquals(400, plain(""","cancel":$version,"event":$meeting"""))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `the keyring locked before those taken off are told - said as the change having gone, not as waiting to go (#241)`() {
        val sendId = "locked-0000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        lock = { it.calendarMethod == "CANCEL" }
        val (status, body) = change("locked-0000000-2", eventId, 0, "sushila.rao@example.com")
        assertEquals(listOf(502, true, null), listOf(status, body["uncertain"], body["locked"]))
        assertTrue((body["error"] as String).startsWith("The change was sent, but "), body.toString())
        assertNotNull(store.organisedEvent(eventId)!!.untold)
    }

    @Test
    fun `changed after a try that may have gone - it goes at once as the version above it, and a guest only that one had is told (#301)`() {
        val sendId = "edited-0000000-2"
        lose = { true }
        assertEquals(502 to true, invite(sendId).let { it.first to it.second["uncertain"] })
        lose = { false }
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        fun again() = invite(sendId, to = "sushila.rao@example.com", event = meeting.replace("Room 4", "Room 5"), extra = ""","retry":true""")
        val (status, body) = again()
        assertEquals(200, status, body.toString())
        val (request, removed) = sent.map { it.second }
        assertEquals("REQUEST" to 1L, request.calendarMethod to read(request).sequence)
        assertEquals("$sendId@example.org", read(request).uid)
        assertEquals("CANCEL" to "bo@example.net", removed.calendarMethod to removed.to)
        // The time is the first try's, so an answer to that one counts.
        assertEquals(1L to 0L, store.organisedEvent(eventId)!!.let { it.sequence to it.askedAt })
        assertEquals(200, again().first)
        assertEquals(2, sent.size)
        assertEquals(1, store.organisedEvent(eventId)!!.sequence)
        // What went says all the first try did.
        assertEquals(listOf(1L), store.eventTries(eventId).map { it.sequence })
    }

    @Test
    fun `asked again as it was after a try that may have gone - looked for, and sent only when the person says so (#301)`() {
        val sendId = "same-000000000-1"
        lose = { true }
        assertEquals(502, invite(sendId).first)
        lose = { false }
        assertEquals(502 to true, invite(sendId, extra = ""","retry":true""").let { it.first to it.second["looked"] })
        assertTrue(sent.isEmpty())
        assertEquals(200, invite(sendId, extra = ""","retry":true,"anyway":true""").first)
        assertEquals(200, invite(sendId, extra = ""","retry":true""").first)
        assertEquals(listOf(0L), sent.map { read(it.second).sequence })
        assertTrue(sent.single().second.subject.startsWith("Invitation: "))
    }

    @Test
    fun `an invitation says what was set, not what its calendar part reads back as, on every try (#301)`() {
        val sendId = "asset-00000000-1"
        // Iceland's time is GMT all year, written in Z; a quote can't be in a CN.
        val iceland = meeting.replace("Australia/Sydney", "Atlantic/Reykjavik")
        fun again(extra: String = "") = invite(sendId, to = """\"Bo \\\"Bee\\\" Lee\" <bo@example.net>""", event = iceland, extra = extra)
        lose = { true }
        assertEquals(502, again().first)
        lose = { false }
        assertEquals(200, again(""","retry":true,"anyway":true""").first)
        // From a time the clocks skip (Sydney, 4 October 2026, 2:00 to 3:00).
        val skipped = meeting.replace("2026-12-22", "2026-10-04").replace("08:00", "02:30").replace("09:00", "04:00")
        lose = { true }
        assertEquals(502 to true, invite("asset-00000000-2", event = skipped).let { it.first to it.second["uncertain"] })
        lose = { false }
        assertEquals(200, invite("asset-00000000-2", event = skipped, extra = ""","retry":true,"anyway":true""").first)
        assertEquals(listOf("Invitation: Planning @ Tue 22 Dec 2026 8:00 - 9:00 (GMT)", "Invitation: Planning @ Sun 4 Oct 2026 2:30 - 4:00 (AEDT)"), sent.map { it.second.subject })
        assertTrue("Bo \"Bee\" Lee" in sent.first().second.text, sent.first().second.text)
    }

    @Test
    fun `asked again with Guests only typed another way - the same version, never an update that changes nothing (#301)`() {
        val sendId = "retyped-000000-1"
        assertEquals(200, invite(sendId).first)
        val (status, body) = invite(sendId, to = "Bo@example.net,  Sushila Rao <sushila.rao@example.com>, ", extra = ""","retry":true""")
        assertEquals(200 to true, status to body["already"], body.toString())
        assertEquals(1, sent.size)
        // A name given is a change: the guests' calendars show it.
        assertEquals(200, invite(sendId, to = "Sushila Rao <sushila.rao@example.com>, Bo <bo@example.net>", extra = ""","retry":true""").first)
        assertEquals(listOf(0L, 1L), sent.map { read(it.second).sequence })
    }

    @Test
    fun `a change that went and couldn't be kept - the next one is above it still, and the guest only it had is told (#301)`() {
        val sendId = "unkept-0000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        // The disk fills as it goes.
        refuse = { diskFull(dir, true); false }
        assertEquals(200, change("unkept-0000000-2", eventId, 0, "sushila.rao@example.com, bo@example.net, kai@example.com").first)
        refuse = { false }
        diskFull(dir, false)
        assertEquals(0L, store.organisedEvent(eventId)!!.sequence)
        assertEquals(200, change("unkept-0000000-3", eventId, 0, "sushila.rao@example.com, bo@example.net").first)
        assertEquals(listOf("REQUEST" to 0L, "REQUEST" to 1L, "REQUEST" to 2L, "CANCEL" to 2L), sent.map { it.second.calendarMethod to read(it.second).sequence })
        assertEquals("kai@example.com", sent.last().second.to)
    }

    @Test
    fun `a change that may have gone, abandoned - the next one is above it, and the guest only it had is told (#301)`() {
        val sendId = "abandon-000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val copy = message("s1", 2_000_000_000_000, "ada.lovelace@example.org", sent.single().second.calendar!!, listOf("SENT"))
        assertEquals(false, banner(copy)!!["unsure"])
        lose = { true }
        assertEquals(502, change("abandon-000000-2", eventId, 0, "sushila.rao@example.com, bo@example.net, kai@example.com", meeting.replace("Room 4", "Room 5")).first)
        lose = { false }
        // The event is still what surely went; the page is told its guests may have more.
        assertEquals(0L, store.organisedEvent(eventId)!!.sequence)
        assertEquals(true to 0, banner(copy)!!.let { it["unsure"] to it["sequence"] })
        // Another press, from the same version, the meeting as it was at first.
        assertEquals(200, change("abandon-000000-3", eventId, 0, "sushila.rao@example.com, bo@example.net").first)
        val (request, removed) = sent.drop(1).map { it.second }
        assertEquals("REQUEST" to 2L, request.calendarMethod to read(request).sequence)
        assertEquals("Room 4", read(request).location)
        assertEquals(listOf("CANCEL", "kai@example.com", 2L), listOf(removed.calendarMethod, removed.to, read(removed).sequence))
        assertEquals(2L to null, store.organisedEvent(eventId)!!.let { it.sequence to it.untold })
        assertEquals(listOf(2L), store.eventTries(eventId).map { it.sequence })
    }

    @Test
    fun `a change that may have gone, abandoned, then the event cancelled - above it, and the guest only it had is told (#301)`() {
        val sendId = "abandon-000001-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        lose = { true }
        assertEquals(502, change("abandon-000001-2", eventId, 0, "sushila.rao@example.com, bo@example.net, kai@example.com").first)
        lose = { false }
        assertEquals(200, cancel("abandon-000001-3", eventId, 0).first)
        assertEquals(200 to true, cancel("abandon-000001-3", eventId, 0, ""","retry":true""").let { it.first to it.second["already"] })
        assertEquals(2, sent.size)
        assertEquals("CANCEL" to 2L, sent.last().second.let { it.calendarMethod to read(it).sequence })
        assertEquals(listOf("sushila.rao@example.com", "bo@example.net", "kai@example.com"), guestsOf(sent.last().second).map { it.first })
    }

    @Test
    fun `a cancellation that may have gone, abandoned, then a change - above it, and everyone is asked again (#301)`() {
        val sendId = "abandon-000002-1"
        assertEquals(200, invite(sendId).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        message("r1", 2_000_000_100_000, "sushila.rao@example.com", reply(uid, "sushila.rao@example.com" to "ACCEPTED"))
        waitFor { answersOf(eventId).first().second == "accepted" }
        lose = { true }
        assertEquals(502, cancel("abandon-000002-2", eventId, 0).first)
        lose = { false }
        assertEquals(200, change("abandon-000002-3", eventId, 0, "sushila.rao@example.com, bo@example.net").first)
        assertEquals("REQUEST" to 2L, sent.last().second.let { it.calendarMethod to read(it).sequence })
        // Their calendars may have dropped it, and their answers with it.
        assertEquals(listOf("NEEDS-ACTION", "NEEDS-ACTION"), guestsOf(sent.last().second).map { it.second })
        assertEquals(2L, store.organisedEvent(eventId)!!.askedAt)
    }

    @Test
    fun `a change that surely didn't go leaves nothing behind (#301)`() {
        val sendId = "refused-000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        refuse = { true }
        val (status, body) = change("refused-000000-2", eventId, 0, "bo@example.net, kai@example.com")
        assertEquals(502 to null, status to body["uncertain"])
        refuse = { false }
        lock = { true }
        assertEquals(503, change("refused-000000-2", eventId, 0, "bo@example.net, kai@example.com").first)
        lock = { false }
        assertEquals(listOf(0L), store.eventTries(eventId).map { it.sequence })
        // Edited after: the first version still, and Kai, never asked, is told nothing.
        assertEquals(200, change("refused-000000-2", eventId, 0, "sushila.rao@example.com, bo@example.net", meeting.replace("Room 4", "Room 5"), ""","retry":true""").first)
        assertEquals(listOf(0L, 1L), sent.map { read(it.second).sequence })
        // Signed out of its account, they go with it.
        store.removeAccount(acct)
        assertTrue(store.eventTries(eventId).isEmpty())
    }

    @Test
    fun `what was changed since a try that went can't follow - never told as nothing sent (#241)`() {
        val sendId = "follow-0000000-1"
        assertEquals(200, invite(sendId).first)
        fun again(extra: String = "") = invite(sendId, event = meeting.replace("Room 4", "Room 5"), extra = ""","retry":true$extra""")
        refuse = { true }
        val (status, body) = again()
        assertEquals(502 to true, status to body["uncertain"])
        assertEquals("Your changes couldn't be sent. Turned down. An earlier try may have sent this invitation as it was before you changed it. Send again sends your changes.", body["error"])
        refuse = { false }
        lose = { true }
        assertEquals(true to null, again().second.let { it["uncertain"] to it["looked"] })
        lose = { false }
        assertEquals(true, again().second["looked"])
        assertEquals(200, again(""","anyway":true""").first)
        assertEquals(listOf(0L, 1L), sent.map { read(it.second).sequence })
    }

    @Test
    fun `what was changed can't be sent, the sign-in withdrawn - it says to sign in again (#301)`() {
        val sendId = "signin-0000000-1"
        lose = { true }
        assertEquals(502, invite(sendId).first)
        lose = { false }
        signedOut = true
        val (status, body) = invite(sendId, event = meeting.replace("Room 4", "Room 5"), extra = ""","retry":true""")
        assertEquals(502 to true, status to body["uncertain"])
        assertTrue("Sign in to ada.lovelace@example.org again in Settings › Accounts. An earlier try may have sent" in body["error"] as String, body.toString())
    }

    @Test
    fun `changed after a try that may have gone, the disk full - nothing goes, and it isn't told as surely not sent (#301)`() {
        val sendId = "diskfull-00000-1"
        lose = { true }
        assertEquals(502, invite(sendId).first)
        lose = { false }
        fun again() = invite(sendId, event = meeting.replace("Room 4", "Room 5"), extra = ""","retry":true""")
        diskFull(dir, true)
        val (status, body) = again()
        assertEquals(502 to true, status to body["uncertain"])
        assertTrue((body["error"] as String).startsWith("Mail couldn't write to its store on this computer, so nothing more was sent."), body.toString())
        assertTrue(sent.isEmpty())
        diskFull(dir, false)
        assertEquals(200, again().first)
        assertEquals(listOf(1L), sent.map { read(it.second).sequence })
    }

    @Test
    fun `changed after a try that may have gone, its account not connected now - never told as surely not sent (#301)`() {
        val sendId = "offline-000000-1"
        lose = { true }
        assertEquals(502, invite(sendId).first)
        val other = ServerSocket(0).use { it.localPort }
        val unconnected = ApiServer(store, null, other, files = files, secret = secret)
        try {
            unconnected.start()
            val (status, body) = post("""{"to":"bo@example.net","subject":"","text":"","html":"","sendId":"$sendId","account":"ada.lovelace@example.org","event":$meeting,"retry":true}""", other)
            assertEquals(503 to true, status to body["uncertain"])
        } finally {
            unconnected.stop()
        }
    }

    @Test
    fun `signed out and in again since a try that went, then changed - never told as sent (#301)`() {
        val sendId = "signout-000000-1"
        assertEquals(200, invite(sendId).first)
        store.removeAccount(acct)
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "ada.lovelace@example.org"))
        fun again() = invite(sendId, event = meeting.replace("Room 4", "Room 5"), extra = ""","retry":true""")
        repeat(2) {
            val (status, body) = again()
            assertEquals(502 to true, status to body["uncertain"])
            assertTrue("so your changes weren't sent" in body["error"] as String, body.toString())
        }
        assertEquals(1, sent.size)
        assertNull(store.organisedEvent(OrganisedEventNode.idOf(acct, "$sendId@example.org")))
    }

    @Test
    fun `asked twice at once, the first surely not sent and the second maybe - it still counts (#301)`() {
        val sendId = "twotries-00000-1"
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val going = CountDownLatch(1)
        val go = CountDownLatch(1)
        val tries = java.util.concurrent.atomic.AtomicInteger()
        refuse = { if (tries.incrementAndGet() == 1) { going.countDown(); go.await(20, TimeUnit.SECONDS); true } else false }
        // The second is lost once the first has been forgotten.
        lose = { waitFor { store.eventTries(eventId).isEmpty() }; true }
        val first = aside { invite(sendId) }
        assertTrue(going.await(20, TimeUnit.SECONDS))
        val second = aside { invite(sendId, extra = ""","retry":true""") }
        Thread.sleep(300)
        go.countDown()
        assertNull(first.get(30, TimeUnit.SECONDS).second["uncertain"])
        assertEquals(true, second.get(30, TimeUnit.SECONDS).second["uncertain"])
        assertEquals(listOf(0L), store.eventTries(eventId).map { it.sequence })
    }

    @Test
    fun `asked twice at once, the second gone or maybe before the first is known not to have - its version stays (#314)`() {
        fun asked(sendId: String) = SendRequest(to = "bo@example.net", subject = "", text = "", html = "", sendId = sendId)
        val event = NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "Australia/Sydney")
        val organised = Organised(store, { null })
        fun plan(sendId: String) = organised.plan(asked(sendId), event, acct, null, emptySet())
        for ((sendId, ends) in listOf<Pair<String, (Organised.Plan) -> Unit>>("stalled-00000-1" to { organised.keep(it) }, "stalled-00000-2" to { organised.mayHaveGone(it) })) {
            val first = plan(sendId)
            organised.begin(first)
            ends(plan(sendId))
            organised.notSent(first)
            assertEquals(listOf(first.attempt), store.eventTries(first.event.id), sendId)
            // Asked once more, it is the same version: no update that changes nothing.
            assertEquals(0L to false, plan(sendId).let { it.event.sequence to it.fresh })
        }
        val alone = plan("stalled-00000-3")
        organised.begin(alone)
        organised.notSent(alone)
        assertTrue(store.eventTries(alone.event.id).isEmpty())
    }

    @Test
    fun `changed once its first try was forgotten, another try of that going still - what may have gone is kept, not the change that didn't go (#314)`() {
        val sendId = "crossed-00000-1"
        val organised = Organised(store, { null })
        fun plan(to: String) = organised.plan(SendRequest(to = to, subject = "", text = "", html = "", sendId = sendId), NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "Australia/Sydney"), acct, null, emptySet())
        val (first, second) = plan("bo@example.net") to plan("bo@example.net")
        organised.begin(first)
        organised.notSent(first)
        val changed = plan("kai@example.com")
        organised.begin(changed)
        organised.mayHaveGone(second)
        organised.notSent(changed)
        assertEquals(listOf(second.attempt), store.eventTries(second.event.id))
        // Asked again, the change follows as the version above it, and Bo is told he is off it.
        val again = plan("kai@example.com")
        assertEquals(listOf(1L, true, true), listOf(again.event.sequence, again.fresh, again.edited))
        assertEquals("bo@example.net", organised.owed(again.event, again.send).single().send.to)
    }

    @Test
    fun `asked twice at once, the second gone and not kept, the disk full - the first, known not to have, doesn't forget it (#314)`() {
        val organised = Organised(store, { null })
        fun plan() = organised.plan(SendRequest(to = "bo@example.net", subject = "", text = "", html = "", sendId = "unkept-0000001-1"), NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "Australia/Sydney"), acct, null, emptySet())
        val first = plan()
        organised.begin(first)
        val second = plan()
        diskFull(dir, true)
        assertTrue(runCatching { organised.keep(second) }.isFailure)
        diskFull(dir, false)
        organised.notSent(first)
        assertEquals(listOf(first.attempt), store.eventTries(first.event.id))
    }

    @Test
    fun `an invitation at times the clocks skip, tried before those were refused - asked again it is that one still (#314)`() {
        fun asked(end: String, zone: String) = Organised(store, { null }, here = { ZoneId.of(zone) })
            .plan(SendRequest(to = "bo@example.net", subject = "", text = "", html = "", sendId = "skipped-000001-1"), NewEvent("Planning", "2026-10-04", "02:30", end), acct, null, emptySet())
        // As an older Mail took it: planned where the clocks skip nothing.
        val before = asked("03:00", "Asia/Tokyo")
        Organised(store, { null }).begin(before)
        assertEquals(before.attempt to false, asked("03:00", "Australia/Sydney").let { it.attempt to it.fresh })
        // Changed to others like it, it is refused, never as though the first surely hadn't gone.
        val why = assertFailsWith<SendRefusedException> { asked("03:15", "Australia/Sydney") }.message!!
        assertTrue("so nothing more was sent" in why, why)
    }

    @Test
    fun `made in a zone whose name has no slash, changed on a computer in another - its times are still in its own (#577)`() {
        fun at(here: String) = Organised(store, { null }, here = { ZoneId.of(here) })
        fun send(id: String, change: EventVersion? = null) = SendRequest(to = "bo@example.net", subject = "", text = "", html = "", sendId = id, change = change)
        val weekly = NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "CET", repeat = Repeat("weekly"))
        val first = at("CET").plan(send("slashless-00001-1"), weekly, acct, null, emptySet())
        at("CET").begin(first)
        at("CET").keep(first)
        val eventId = first.event.id
        fun start(p: Organised.Plan) = events(p.send.calendar!!).first().first { it.startsWith("DTSTART") }
        assertEquals("DTSTART;TZID=CET:20261222T080000", start(first))
        // As the page gives it back: its own zone, whatever the computer's is now.
        val moved = at("Australia/Sydney")
        val one = moved.plan(send("slashless-00002-1", EventVersion(eventId, 0, date = "2026-12-29")), weekly.copy(date = "2026-12-29", start = "10:00", end = "11:00", repeat = null), acct, null, emptySet())
        assertEquals("DTSTART;TZID=CET:20261229T100000", start(one))
        moved.begin(one)
        moved.keep(one)
        val all = moved.plan(send("slashless-00003-1", EventVersion(eventId, 1)), weekly.copy(location = "Room 9"), acct, null, emptySet())
        assertEquals("DTSTART;TZID=CET:20261222T080000", start(all))
        // At the same time still: the date changed on its own stays, and nobody is asked again.
        assertTrue("RECURRENCE-ID;TZID=CET:20261229T080000" in events(all.send.calendar!!)[1], all.send.calendar)
        assertEquals(0, all.event.askedAt)
        // No zone at all, or a name that is none: the computer's.
        for (zone in listOf(null, "Nowhere")) {
            val here = moved.plan(send("slashless-1000${zone?.length ?: 0}-1"), weekly.copy(zone = zone), acct, null, emptySet())
            assertEquals("DTSTART;TZID=Australia/Sydney:20261222T080000", start(here), zone)
        }
    }

    @Test
    fun `made on a computer whose zone is a bare offset, changed on one in another - read by any calendar, at the times it had (#585)`() {
        fun at(here: String) = Organised(store, { null }, here = { ZoneId.of(here) })
        fun send(id: String, change: EventVersion? = null) = SendRequest(to = "bo@example.net", subject = "", text = "", html = "", sendId = id, change = change)
        for ((n, zone) in listOf("GMT+10:00", "GMT-05:30", "+05:30", "UTC-10:00").withIndex()) {
            val weekly = NewEvent("Planning", "2026-12-22", "08:00", "09:00", repeat = Repeat("weekly"))
            val first = at(zone).plan(send("offset-000000$n-1"), weekly, acct, null, emptySet())
            at(zone).begin(first)
            at(zone).keep(first)
            val calendar = first.send.calendar!!
            val start = LocalDateTime.of(2026, 12, 22, 8, 0).atZone(ZoneId.of(zone)).toInstant()
            assertEquals(start, Invitation.read(calendar.toByteArray(), ZoneId.of("UTC"))?.start?.instant, calendar)
            // One colon, before the value: a zone's name with another would need quotes.
            assertEquals(listOf(1, 1), events(calendar).single().filter { it.startsWith("DT") }.map { l -> l.count { it == ':' } }, calendar)
            // No place's name, for a calendar to look up.
            assertTrue("X-LIC-LOCATION" !in calendar, calendar)
            // As the page has it to change, and gives it back.
            val moved = at("Australia/Sydney")
            val had = assertNotNull(moved.event(store.organisedEvent(first.event.id)!!), zone)
            assertEquals(Triple("08:00", "09:00", zone), Triple(had.start, had.end, had.zone))
            val changed = moved.plan(send("offset-000000$n-2", EventVersion(first.event.id, 0)), had.copy(location = "Room 9"), acct, null, emptySet())
            assertEquals(start, Invitation.read(changed.send.calendar!!.toByteArray(), ZoneId.of("UTC"))?.start?.instant, changed.send.calendar)
            assertEquals(0, changed.event.askedAt, zone)
        }
    }

    @Test
    fun `an event at a bare offset - one date moved, another cancelled, and the answers for one date count for it (#585)`() {
        val sendId = "offsetdate-000-1"
        assertEquals(200, invite(sendId, event = weekly.replace("Australia/Sydney", "GMT+10:00")).first)
        val uid = "$sendId@example.org"
        val eventId = OrganisedEventNode.idOf(acct, uid)
        val first = sent.single().second.calendar!!
        val copy = message("s1", 2_000_000_000_000, "Ada Lovelace <ada.lovelace@example.org>", first, listOf("SENT"))
        val bo = "bo@example.net"
        // As the invitation has it, with its VTIMEZONE, and in UTC.
        val zone = first.substring(first.indexOf("BEGIN:VTIMEZONE"), first.indexOf("BEGIN:VEVENT"))
        message("r1", 2_000_000_100_000, bo, dated(uid, bo, "DECLINED", "RECURRENCE-ID;TZID=GMT+1000:20270112T080000").replaceFirst("BEGIN:VEVENT", "${zone}BEGIN:VEVENT"))
        message("r2", 2_000_000_200_000, bo, dated(uid, bo, "TENTATIVE", "RECURRENCE-ID:20270118T220000Z"))
        waitFor { dates(copy).last().size == 2 }
        assertEquals(listOf("2027-01-11T22:00:00Z" to "declined", "2027-01-18T22:00:00Z" to "tentative"), dates(copy).last())
        val (status, body) = changeDate("offsetdate-000-2", eventId, 0, "2027-01-05", moved.replace("Australia/Sydney", "GMT+10:00"))
        assertEquals(200, status, body.toString())
        val one = events(sent.last().second.calendar!!).single()
        assertEquals(listOf("RECURRENCE-ID;TZID=GMT+1000:20270105T080000", "DTSTART;TZID=GMT+1000:20270106T100000"), one.filter { it.startsWith("RECURRENCE-ID") || it.startsWith("DTSTART") })
        assertEquals(200, cancelDate("offsetdate-000-3", eventId, 1, "2027-01-26").first)
        assertTrue("EXDATE;TZID=GMT+1000:20270126T080000" in events(store.organisedEvent(eventId)!!.calendar).first())
    }

    @Test
    fun `an invitation that went, edited, and may have gone - its banners are told, for the next change (#314)`() {
        val sendId = "retold-0000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val copy = message("s1", 2_000_000_000_000, "ada.lovelace@example.org", sent.single().second.calendar!!, listOf("SENT"))
        assertEquals(false, banner(copy)!!["unsure"])
        val told = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
        store.changes.listen { kind, ids -> if (kind == org.liberationdata.mail.store.Changes.Kind.ANSWERS) told += ids }.use {
            lose = { true }
            assertEquals(502, invite(sendId, to = "sushila.rao@example.com", extra = ""","retry":true""").first)
        }
        assertEquals(listOf(setOf(eventId)), told.toList())
        assertEquals(true, banner(copy)!!["unsure"])
    }

    @Test
    fun `times the clocks skip that leave a meeting no length are refused, and never sent as one no calendar can read (#314)`() {
        fun at(start: String, end: String, zone: String = "Australia/Sydney", sendId: String) =
            invite(sendId, event = meeting.replace("Australia/Sydney", zone).replace("2026-12-22", "2026-10-04").replace("08:00", start).replace("09:00", end))
        val why = "The clocks go forward from 2:00 to 3:00 that day, which leaves this meeting no length, so nothing was sent. Choose a start at 3:00 or later, and an end after it."
        assertEquals(400 to why, at("02:30", "03:00", sendId = "skipped-000000-1").let { it.first to it.second["error"] })
        assertEquals(400 to why, at("02:30", "03:30", sendId = "skipped-000000-2").let { it.first to it.second["error"] })
        assertTrue(sent.isEmpty())
        assertEquals(200, at("02:30", "03:45", sendId = "skipped-000000-3").first)
        assertEquals(200, at("02:30", "03:00", "Asia/Tokyo", sendId = "skipped-000000-4").first)
        assertEquals(200, at("01:30", "03:00", sendId = "skipped-000000-5").first)
        // Each can be read back, so changed and cancelled from its copy in Sent.
        sent.forEach { assertNotNull(org.liberationdata.mail.invites.Planned.of(it.second.calendar!!)) }
    }

    @Test
    fun `changed while the first try is still going - both go, and the later one is what is kept, whichever ends first (#301)`() {
        val sendId = "overtake-00000-1"
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val going = CountDownLatch(1)
        val go = CountDownLatch(1)
        refuse = { if (read(it).sequence == 0L) { going.countDown(); go.await(20, TimeUnit.SECONDS) }; false }
        val first = aside { invite(sendId) }
        try {
            assertTrue(going.await(20, TimeUnit.SECONDS))
            assertEquals(200, invite(sendId, to = "sushila.rao@example.com", event = meeting.replace("Room 4", "Room 5"), extra = ""","retry":true""").first)
        } finally {
            go.countDown()
        }
        assertEquals(200, first.get(20, TimeUnit.SECONDS).first)
        assertEquals(listOf("REQUEST" to 1L, "CANCEL" to 1L, "REQUEST" to 0L), sent.map { it.second.calendarMethod to read(it.second).sequence })
        assertEquals(1L to null, store.organisedEvent(eventId)!!.let { it.sequence to it.untold })
        assertEquals(listOf(1L), store.eventTries(eventId).map { it.sequence })
    }

    @Test
    fun `the calendar sent is the one kept, however long passes between - invited, asked again, changed, taken off, cancelled (#328)`() {
        var clock = Instant.parse("2026-12-21T09:30:00Z")
        val organised = Organised(store, { null }, now = { clock.also { clock = clock.plusSeconds(60) } })
        val event = NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "Australia/Sydney", location = "Room 4")
        fun asked(sendId: String, to: String) = SendRequest(to = to, subject = "", text = "", html = "", sendId = sendId)
        fun plan(asked: SendRequest, e: NewEvent = event) = organised.plan(asked, e, acct, null, emptySet())

        val first = asked("stamp-00000000-1", "sushila.rao@example.com, bo@example.net")
        val invited = plan(first)
        assertEquals(invited.event.calendar, invited.send.calendar)
        organised.begin(invited)
        assertEquals(invited.event.calendar, plan(first.copy(retry = true)).send.calendar)
        val kept = organised.keep(invited)

        val change = asked("stamp-00000000-2", "sushila.rao@example.com").copy(change = EventVersion(kept.id, kept.sequence))
        val changed = plan(change, event.copy(location = "Room 5"))
        assertEquals(changed.event.calendar, changed.send.calendar)
        organised.begin(changed)
        val now = organised.keep(changed)
        assertEquals(assertNotNull(now.untold), organised.owed(now, change).single().send.calendar)

        val version = EventVersion(now.id, now.sequence)
        val cancel = asked("stamp-00000000-3", "").copy(cancel = version)
        val cancelled = organised.cancel(cancel, version)
        assertEquals("CANCEL", cancelled.send.calendarMethod)
        assertEquals(cancelled.event.calendar, cancelled.send.calendar)
        organised.begin(cancelled)
        assertEquals(cancelled.event.calendar, organised.cancel(cancel.copy(retry = true), version).send.calendar)
    }

    @Test
    fun `a version isn't handed over when another took its place, or when it can't be kept (#301)`() {
        val home = Files.createDirectory(dir.resolve("other"))
        val other = MailStore(home.resolve("mail.db"))
        try {
            other.saveAccount(AccountNode(id = acct, provider = "gmail", email = "ada.lovelace@example.org"))
            val organised = Organised(other, { null })
            fun plan(place: String) = organised.plan(SendRequest(to = "bo@example.net", subject = "", text = "", html = "", sendId = "begin-00000000-1"),
                NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "Australia/Sydney", location = place), acct, null, emptySet())
            val (a, b) = plan("Room 4") to plan("Room 5")
            organised.begin(a)
            assertFailsWith<SendUncertainException> { organised.begin(b) }
            assertEquals(listOf(a.attempt), other.eventTries(a.event.id))
            diskFull(home, true)
            assertFailsWith<NotSentException> { organised.begin(plan("Room 6")) }
            assertEquals(listOf(a.attempt), other.eventTries(a.event.id))
        } finally {
            other.close()
        }
    }

    @Test
    fun `an invitation asked again after another change of it went - never told that nothing was sent at all (#301)`() {
        val sendId = "stale-00000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        assertEquals(200, change("stale-00000000-2", eventId, 0, "sushila.rao@example.com, bo@example.net", meeting.replace("Room 4", "Room 5")).first)
        val (status, body) = invite(sendId, extra = ""","retry":true""")
        assertEquals(400 to "This invitation has been changed since, so nothing more was sent. Open the newest one in Sent and change it there.", status to body["error"])
        // It went, so it isn't told as not sent (#516).
        assertEquals(true, body["uncertain"])
        assertEquals(2, sent.size)
    }

    @Test
    fun `a change and a cancellation refused after a try that may have gone - not told as nothing sent (#516)`() {
        assertEquals(200, invite("lost-000000000-1").first)
        val eventId = OrganisedEventNode.idOf(acct, "lost-000000000-1@example.org")
        val moved = meeting.replace("Room 4", "Room 5")
        lose = { true }
        assertEquals(502, change("lost-000000000-2", eventId, 0, "bo@example.net", moved).first)
        assertEquals(502, cancel("lost-000000000-3", eventId, 0).first)
        lose = { false }
        assertEquals(200, cancel("lost-000000000-4", eventId, 0).first)
        val more = 400 to mapOf("error" to "This event was cancelled, so nothing more was sent.", "uncertain" to true)
        assertEquals(more, change("lost-000000000-2", eventId, 0, "bo@example.net", moved, ""","retry":true"""))
        assertEquals(more, cancel("lost-000000000-3", eventId, 0, ""","retry":true"""))
        assertEquals(400 to mapOf("error" to "This event was cancelled, so nothing was sent."), change("lost-000000000-5", eventId, 0, "bo@example.net", moved))
        // The event itself gone from Mail: one that may have gone may have, and one never tried hasn't, however often it is asked.
        store.removeAccount(acct)
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "ada.lovelace@example.org"))
        assertEquals(400 to true, change("lost-000000000-2", eventId, 0, "bo@example.net", moved, ""","retry":true""").let { it.first to it.second["uncertain"] })
        for (extra in listOf("", ""","retry":true""")) {
            assertEquals(400 to mapOf<String, Any?>("error" to "This invitation is no longer in Mail, so nothing more was sent."), cancel("lost-000000000-6", eventId, 0, extra))
        }
    }

    @Test
    fun `those taken off and not told yet are told by a cancellation (#241)`() {
        val sendId = "owed-000000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        refuse = { it.calendarMethod == "CANCEL" }
        assertEquals(502, change("owed-000000000-2", eventId, 0, "sushila.rao@example.com").first)
        refuse = { false }
        assertEquals(200, cancel("owed-000000000-3", eventId, 1).first)
        assertEquals(3, sent.size)
        assertEquals(listOf("sushila.rao@example.com", "bo@example.net"), guestsOf(sent.last().second).map { it.first })
        assertEquals(2, read(sent.last().second).sequence)
        // Its answer lost, asked again: Bo is owed nothing by now, so it names other guests, and still nothing goes twice.
        assertEquals(200 to true, cancel("owed-000000000-3", eventId, 1, ""","retry":true""").let { it.first to it.second["already"] })
        assertEquals(3, sent.size)
        assertEquals(2, store.organisedEvent(eventId)!!.sequence)
    }

    @Test
    fun `cancelled - a CANCEL to every guest, once, and every copy says so (#241)`() {
        val sendId = "cancel-0000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val copy = message("s1", 2_000_000_000_000, "ada.lovelace@example.org", sent.single().second.calendar!!, listOf("SENT"))
        val yes = message("r1", 2_000_000_100_000, "sushila.rao@example.com", reply("$sendId@example.org", "sushila.rao@example.com" to "ACCEPTED"))
        assertEquals("reply", banner(yes)!!["method"])
        assertEquals(400, cancel("cancel-0000000-2", eventId, 0, ""","cc":"x@example.com"""").first)
        assertEquals(400, cancel("cancel-0000000-2", "$acct:o:nothing", 0).first)
        assertEquals(200 to mapOf<String, Any?>("id" to "sent2"), cancel("cancel-0000000-2", eventId, 0))
        assertEquals(200, cancel("cancel-0000000-2", eventId, 0, ""","retry":true""").first)
        assertEquals(2, sent.size)
        val gone = sent.last().second
        assertEquals("CANCEL", gone.calendarMethod)
        assertTrue(gone.subject.startsWith("Cancelled: Planning @ "), gone.subject)
        assertEquals("\"Sushila Rao\" <sushila.rao@example.com>, bo@example.net", gone.to)
        assertTrue(read(gone).cancelled && read(gone).sequence == 1L)
        assertEquals(true to eventId, banner(copy)!!.let { it["cancelled"] to it["organised"] })
        assertNull(banner(copy)!!["planned"])
        // A guest's answer from before still says who answered what.
        assertEquals("accepted", (banner(yes)?.get("reply") as Map<*, *>?)?.get("answer"))
        // Nothing more can be made of it.
        assertEquals("This event was cancelled, so nothing was sent.", change("cancel-0000000-3", eventId, 1, "bo@example.net").second["error"])
        assertEquals("This event was cancelled, so nothing was sent.", cancel("cancel-0000000-4", eventId, 1).second["error"])
    }

    @Test
    fun `a guest whose address was read wrongly - a change to them is refused, but they can be taken off, and the event cancelled (#599)`() {
        val wrong = String("bo@exämple.net".toByteArray(), Charsets.ISO_8859_1)
        fun invited(sendId: String, to: String = "Sushila Rao <sushila.rao@example.com>, bo@example.net", event: String = meeting): String {
            assertEquals(200, invite(sendId, to, event).first)
            val e = store.organisedEvent(OrganisedEventNode.idOf(acct, "$sendId@example.org"))!!
            store.saveOrganisedEvent(e.copy(calendar = e.calendar.replace("bo@example.net", wrong), guests = e.guests.replace("bo@example.net", wrong)))
            return e.id
        }
        val changed = invited("wrong-00000000-1")
        val (status, refused) = change("wrong-00000000-2", changed, 0, "sushila.rao@example.com, $wrong")
        assertEquals(400, status)
        assertTrue("Guests has an address whose letters Mail read wrongly" in refused["error"] as String, "$refused")
        assertEquals(200, change("wrong-00000000-3", changed, 0, "sushila.rao@example.com").first)
        assertEquals("REQUEST" to "sushila.rao@example.com", sent.last().second.let { it.calendarMethod to it.to.substringAfter('<').removeSuffix(">") }, "nothing goes to them")
        assertEquals(200, cancel("wrong-00000000-5", invited("wrong-00000000-4"), 0).first)
        assertEquals("CANCEL" to "\"Sushila Rao\" <sushila.rao@example.com>", sent.last().second.let { it.calendarMethod to it.to }, "the others are told")
        assertEquals(200 to true, cancel("wrong-00000000-5", OrganisedEventNode.idOf(acct, "wrong-00000000-4@example.org"), 0, ""","retry":true""").let { it.first to it.second["already"] })
        // One date of it alone.
        assertEquals(200, cancelDate("wrong-00000000-7", invited("wrong-00000000-6", event = weekly), 0, "2026-12-29").first)
        assertEquals("CANCEL" to "\"Sushila Rao\" <sushila.rao@example.com>", sent.last().second.let { it.calendarMethod to it.to })
        // A date changed, or cancelled after a version that may have gone, asks every guest: refused, saying where to type it again.
        val series = invited("wrong-0000000-12", event = weekly)
        fun refusedDate(answer: Pair<Int, Map<String, Any?>>) = assertTrue(answer.first == 400 && "nothing was sent" in answer.second["error"] as String && "Choose Change… and All dates, type it again" in answer.second["error"] as String, "$answer")
        refusedDate(changeDate("wrong-0000000-13", series, 0, "2027-01-05", moved))
        // As the window gives it, that guest in Guests (#619): typed again there, it would be refused for the whole event's.
        refusedDate(guestsOn("wrong-0000000-20", series, 0, "2027-01-05", "$sushila, $wrong", moved))
        refusedDate(endFrom("wrong-0000000-16", series, 0, "2027-01-05"))
        lose = { true }
        assertEquals(true, cancelDate("wrong-0000000-14", series, 0, "2026-12-29").second["uncertain"])
        lose = { false }
        refusedDate(cancelDate("wrong-0000000-15", series, 0, "2027-01-12"))
        // One with a guest of its own, and no other of the series' (#619): that one is told all the same.
        val alone = OrganisedEventNode.idOf(acct, "wrong-0000000-17@example.org")
        assertEquals(200, invite("wrong-0000000-17", "bo@example.net", weekly).first)
        assertEquals(200, guestsOn("wrong-0000000-18", alone, 0, "2027-01-05", "bo@example.net, cy@example.net").first)
        store.organisedEvent(alone)!!.let { e -> store.saveOrganisedEvent(e.copy(calendar = e.calendar.replace("bo@example.net", wrong), guests = e.guests.replace("bo@example.net", wrong))) }
        assertEquals(200, cancelDate("wrong-0000000-19", alone, 1, "2027-01-05").first)
        assertEquals("CANCEL" to "cy@example.net", sent.last().second.let { it.calendarMethod to it.to })
        // With no other guest nothing goes, nor is anything kept of it; their address typed again, it can be cancelled.
        val only = invited("wrong-00000000-8", "bo@example.net")
        val before = store.organisedEvent(only)
        val went = sent.size
        repeat(2) {
            val (none, why) = cancel("wrong-00000000-9", only, 0, if (it == 0) "" else ""","retry":true""")
            assertEquals(400, none)
            assertEquals(null to true, why["uncertain"] to ("nothing was sent. Change the event and type them again" in why["error"] as String), "$why")
        }
        assertEquals(before, store.organisedEvent(only))
        assertTrue(store.eventTries(only).none { it.press == "wrong-00000000-9" })
        assertEquals(went, sent.size)
        assertEquals(200, change("wrong-0000000-10", only, 0, "bo@exämple.net").first)
        assertEquals(went + 1, sent.size, "the address read wrongly is owed nothing")
        assertEquals(200, cancel("wrong-0000000-11", only, 1).first)
        assertEquals("CANCEL" to "bo@exämple.net", sent.last().second.let { it.calendarMethod to it.to })
        // The banner says so of them alone, so that the page can before anything is sent.
        val said = json.run { listOf(wrong, "bo@exämple.net").map { readValue<Map<String, Any?>>(writeValueAsString(GuestJson(it, null, null)))["misread"] } }
        assertEquals(listOf(true, null), said)
    }

    @Test
    fun `changed back to what the first try said, a later one having gone - it follows too, and a guest put back isn't told they are off (#241)`() {
        val sendId = "back-000000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val both = "Sushila Rao <sushila.rao@example.com>, bo@example.net"
        // Its answer lost, Bo taken out: that follows, but he can't be told.
        refuse = { it.calendarMethod == "CANCEL" }
        assertEquals(502, invite(sendId, to = "sushila.rao@example.com", extra = ""","retry":true""").first)
        refuse = { false }
        // Edited: Bo put back. The guests have the one without him.
        fun again() = invite(sendId, to = both, extra = ""","retry":true""")
        assertEquals(200, again().first)
        assertEquals(listOf("REQUEST" to 0L, "REQUEST" to 1L, "REQUEST" to 2L), sent.map { it.second.calendarMethod to read(it.second).sequence })
        assertEquals(listOf("sushila.rao@example.com", "bo@example.net"), guestsOf(sent.last().second).map { it.first })
        assertEquals(2L to null, store.organisedEvent(eventId)!!.let { it.sequence to it.untold })
        assertEquals(200, again().first)
        assertEquals(3, sent.size)
    }

    @Test
    fun `a change while the event's cancellation is going is refused, not sent beside it (#241)`() {
        val sendId = "atonce-0000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val going = CountDownLatch(1)
        val go = CountDownLatch(1)
        lose = { true }
        assertEquals(502, change("atonce-0000000-4", eventId, 0, "bo@example.net").first)
        lose = { false }
        refuse = { if (it.calendarMethod == "CANCEL") { going.countDown(); go.await(20, TimeUnit.SECONDS) }; false }
        val cancelled = aside { cancel("atonce-0000000-2", eventId, 0) }
        try {
            assertTrue(going.await(20, TimeUnit.SECONDS))
            assertEquals(400 to "Another change of this invitation is being sent. Try again in a moment.",
                change("atonce-0000000-3", eventId, 0, "bo@example.net").let { it.first to it.second["error"] })
            // One that may have gone before still may have.
            assertEquals(true, change("atonce-0000000-4", eventId, 0, "bo@example.net", extra = ""","retry":true""").second["uncertain"])
            // Never tried, so surely not sent, however often it is asked (#516).
            assertNull(change("atonce-0000000-3", eventId, 0, "bo@example.net", extra = ""","retry":true""").second["uncertain"])
        } finally {
            go.countDown()
        }
        assertEquals(200, cancelled.get(20, TimeUnit.SECONDS).first)
        assertEquals(listOf("REQUEST", "CANCEL"), sent.map { it.second.calendarMethod })
        // Once it has gone, the event is held no longer: refused for what it is now.
        assertEquals("This event was cancelled, so nothing was sent.", change("atonce-0000000-3", eventId, 0, "bo@example.net").second["error"])
    }

    @Test
    fun `a cancellation is answered only once its event is let go (#393)`() {
        val sendId = "letgo-00000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        // Letting it go fails: answered before that, it would be told as sent all the same.
        val stuck = object : ConcurrentHashMap<String, ApiServer.Changing>() {
            override fun computeIfPresent(key: String, f: java.util.function.BiFunction<in String, in ApiServer.Changing, out ApiServer.Changing?>): ApiServer.Changing? =
                throw IllegalArgumentException("not let go")
        }
        val port = ServerSocket(0).use { it.localPort }
        val other = ApiServer(store, null, port, files = files, outbox = OnceOutbox(inner, find = { _, _, _ -> Look() }), secret = secret, changing = stuck)
        try {
            other.start()
            assertEquals(500, post("""{"to":"","subject":"","text":"","html":"","sendId":"letgo-00000000-2","cancel":{"event":"$eventId","sequence":0}}""", port).first)
            assertEquals(listOf("REQUEST", "CANCEL"), sent.map { it.second.calendarMethod })
        } finally {
            other.stop()
        }
    }

    @Test
    fun `an event is held until the last try of its change has ended (#398)`() {
        val sendId = "twotries-000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        val turns = List(3) { CountDownLatch(1) to CountDownLatch(1) }
        val tries = java.util.concurrent.atomic.AtomicInteger()
        // Each try goes in here by itself, and ends when told to.
        val slow = object : Outbox {
            override fun send(account: String, request: SendRequest): String {
                val (going, go) = turns[tries.getAndIncrement()]
                going.countDown()
                go.await(20, TimeUnit.SECONDS)
                throw NotSentException("Turned down.")
            }
        }
        val port = ServerSocket(0).use { it.localPort }
        val other = ApiServer(store, null, port, files = files, outbox = slow, secret = secret)
        fun cancelling(id: String) = post("""{"to":"","subject":"","text":"","html":"","sendId":"$id","cancel":{"event":"$eventId","sequence":0}}""", port)
        val held = "Another change of this invitation is being sent. Try again in a moment."
        try {
            other.start()
            val both = turns.take(2).map { (going, _) -> aside { cancelling("twotries-000000-2") }.also { assertTrue(going.await(20, TimeUnit.SECONDS)) } }
            turns[0].second.countDown()
            assertEquals(502, both[0].get(20, TimeUnit.SECONDS).first)
            assertEquals(held, cancelling("twotries-000000-3").second["error"])
            assertEquals(2, tries.get())
            turns[1].second.countDown()
            assertEquals(502, both[1].get(20, TimeUnit.SECONDS).first)
            // Let go: another goes to be sent.
            turns[2].second.countDown()
            assertEquals("Turned down.", cancelling("twotries-000000-4").second["error"])
            assertEquals(3, tries.get())
        } finally {
            turns.forEach { it.second.countDown() }
            other.stop()
        }
    }

    @Test
    fun `a change that fails in a way Mail has no words for is answered once, and its event let go (#393)`() {
        val sendId = "fault-00000000-1"
        assertEquals(200, invite(sendId).first)
        val eventId = OrganisedEventNode.idOf(acct, "$sendId@example.org")
        refuse = { throw IllegalArgumentException("a fault") }
        assertEquals(500 to mapOf("error" to "Something went wrong in Mail. Try again in a moment."), change("fault-00000000-2", eventId, 0, "bo@example.net"))
        refuse = { false }
        assertEquals(200, change("fault-00000000-3", eventId, 0, "bo@example.net").first)
    }
}
