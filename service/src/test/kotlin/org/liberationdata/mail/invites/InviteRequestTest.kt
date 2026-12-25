package org.liberationdata.mail.invites

import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.OutgoingMessage
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.zone.ZoneOffsetTransitionRule
import java.time.zone.ZoneRules
import java.time.zone.ZoneOffsetTransition
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An invitation sent from Mail (#238), exactly: iTIP's REQUEST (RFC 5546 §3.2.2) in Google Calendar's shape. */
class InviteRequestTest {
    private val sydney = ZoneId.of("Australia/Sydney")
    private val now = Instant.parse("2026-12-21T09:30:00Z")
    private val ada = Party("ada.lovelace@example.org", "Ada Lovelace")
    private val guests = listOf(Party("sushila.rao@example.com", "Sushila Rao"), Party("bo@example.net", null))

    private fun planned(zone: ZoneId = sydney, summary: String = "Planning, and lunch; maybe", location: String? = "Room 4, Level 2", note: String? = "Bring the Q1 numbers.\nAnd ideas.") = Planned(
        "0b5b1a52-6c6e-4c1f-9d2a-3e4f5a6b7c8d@example.org", 0, summary, false, null, null,
        LocalDateTime.of(2026, 12, 22, 8, 0), LocalDateTime.of(2026, 12, 22, 9, 0), zone, location, note, ada, guests,
    )

    @Test
    fun `the REQUEST, exactly - its zone and VTIMEZONE, the organiser accepted among the guests, each guest asked to answer`() {
        assertEquals(
            "BEGIN:VCALENDAR\r\n" +
                "PRODID:-//Liberation Data//Mail//EN\r\n" +
                "VERSION:2.0\r\n" +
                "CALSCALE:GREGORIAN\r\n" +
                "METHOD:REQUEST\r\n" +
                "BEGIN:VTIMEZONE\r\n" +
                "TZID:Australia/Sydney\r\n" +
                "X-LIC-LOCATION:Australia/Sydney\r\n" +
                "BEGIN:STANDARD\r\n" +
                "TZOFFSETFROM:+1100\r\n" +
                "TZOFFSETTO:+1000\r\n" +
                "TZNAME:AEST\r\n" +
                "DTSTART:19700405T030000\r\n" +
                "RRULE:FREQ=YEARLY;BYMONTH=4;BYDAY=1SU\r\n" +
                "END:STANDARD\r\n" +
                "BEGIN:DAYLIGHT\r\n" +
                "TZOFFSETFROM:+1000\r\n" +
                "TZOFFSETTO:+1100\r\n" +
                "TZNAME:AEDT\r\n" +
                "DTSTART:19701004T020000\r\n" +
                "RRULE:FREQ=YEARLY;BYMONTH=10;BYDAY=1SU\r\n" +
                "END:DAYLIGHT\r\n" +
                "END:VTIMEZONE\r\n" +
                "BEGIN:VEVENT\r\n" +
                "UID:0b5b1a52-6c6e-4c1f-9d2a-3e4f5a6b7c8d@example.org\r\n" +
                "SEQUENCE:0\r\n" +
                "DTSTAMP:20261221T093000Z\r\n" +
                "DTSTART;TZID=Australia/Sydney:20261222T080000\r\n" +
                "DTEND;TZID=Australia/Sydney:20261222T090000\r\n" +
                "SUMMARY:Planning\\, and lunch\\; maybe\r\n" +
                "LOCATION:Room 4\\, Level 2\r\n" +
                "DESCRIPTION:Bring the Q1 numbers.\\nAnd ideas.\r\n" +
                "ORGANIZER;CN=Ada Lovelace:mailto:ada.lovelace@example.org\r\n" +
                "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED;CN=Ada Lo\r\n" +
                " velace:mailto:ada.lovelace@example.org\r\n" +
                "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=\r\n" +
                " TRUE;CN=Sushila Rao:mailto:sushila.rao@example.com\r\n" +
                "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=\r\n" +
                " TRUE:mailto:bo@example.net\r\n" +
                "STATUS:CONFIRMED\r\n" +
                "TRANSP:OPAQUE\r\n" +
                "END:VEVENT\r\n" +
                "END:VCALENDAR\r\n",
            InviteRequest.request(planned(), now),
        )
        assertEquals("Invitation: Planning, and lunch; maybe @ Tue 22 Dec 2026 8:00 - 9:00 (AEDT)", InviteRequest.subject(planned()))
        assertEquals(
            "Ada Lovelace has invited you to: Planning, and lunch; maybe\n\nWhen: Tue 22 Dec 2026 8:00 - 9:00 (AEDT)\n\nWhere: Room 4, Level 2\n\n" +
                "Guests: Ada Lovelace, Sushila Rao, bo@example.net\n\nBring the Q1 numbers.\nAnd ideas.",
            InviteRequest.text(planned()),
        )
    }

    /** The VEVENT's lines, unfolded. */
    private fun event(text: String) = text.replace("\r\n ", "").substringAfter("BEGIN:VEVENT\r\n").substringBefore("END:VEVENT").trim().split("\r\n")

    @Test
    fun `an update and a cancellation, exactly, and the meeting read back from each (#241)`() {
        val p = planned().copy(sequence = 3, answers = mapOf("sushila.rao@example.com" to Answer.ACCEPTED))
        val head = listOf(
            "UID:0b5b1a52-6c6e-4c1f-9d2a-3e4f5a6b7c8d@example.org", "SEQUENCE:3", "DTSTAMP:20261221T093000Z",
            "DTSTART;TZID=Australia/Sydney:20261222T080000", "DTEND;TZID=Australia/Sydney:20261222T090000",
            "SUMMARY:Planning\\, and lunch\\; maybe", "LOCATION:Room 4\\, Level 2", "DESCRIPTION:Bring the Q1 numbers.\\nAnd ideas.",
            "ORGANIZER;CN=Ada Lovelace:mailto:ada.lovelace@example.org",
            "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED;CN=Ada Lovelace:mailto:ada.lovelace@example.org",
        )
        val update = InviteRequest.request(p, now)
        assertEquals(head + listOf(
            "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED;RSVP=TRUE;CN=Sushila Rao:mailto:sushila.rao@example.com",
            "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=TRUE:mailto:bo@example.net",
            "STATUS:CONFIRMED", "TRANSP:OPAQUE",
        ), event(update))
        val cancel = InviteRequest.cancel(p.copy(answers = emptyMap()), now)
        assertTrue("\r\nMETHOD:CANCEL\r\n" in cancel)
        assertEquals(head + listOf(
            "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;CN=Sushila Rao:mailto:sushila.rao@example.com",
            "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:bo@example.net",
            "STATUS:CANCELLED", "TRANSP:OPAQUE",
        ), event(cancel))
        assertTrue(assertNotNull(Invitation.read(cancel.toByteArray())).cancelled)
        for (text in listOf(update, cancel)) assertEquals(p.copy(answers = emptyMap()), Planned.of(text))
        // All day, and in UTC: read back as they were set.
        val days = p.copy(allDay = true, startDate = LocalDate.of(2026, 12, 26), endDate = LocalDate.of(2026, 12, 28), start = null, end = null)
        assertEquals("2026-12-26" to "2026-12-27", Planned.of(InviteRequest.request(days, now))!!.event().let { it.date to it.endDate })
        // No zone of its own: given times in New invitation, they are the person's, not UTC's.
        assertNull(Planned.of(InviteRequest.request(days, now))!!.event().zone)
        assertEquals("08:00" to "UTC", Planned.of(InviteRequest.request(planned(zone = ZoneId.of("UTC")), now))!!.event().let { it.start to it.zone })
    }

    @Test
    fun `read back at the time it was sent with, whatever zone the computer names - EST5EDT and CET have no slash (#241)`() {
        for (id in listOf("Europe/London", "EST5EDT", "CET", "GMT", "Etc/GMT+5")) {
            val p = planned(zone = ZoneId.of(id))
            for (text in listOf(InviteRequest.request(p, now), InviteRequest.cancel(p, now))) {
                val back = assertNotNull(Planned.of(text), id)
                assertEquals(p.time, back.time, id)
                assertEquals("08:00", back.event().start, id)
            }
        }
        // The same moments in another zone are the same time: a change of zone alone asks nobody again.
        assertEquals(planned().time, planned(zone = ZoneId.of("UTC")).copy(start = LocalDateTime.of(2026, 12, 21, 21, 0), end = LocalDateTime.of(2026, 12, 21, 22, 0)).time)
        assertEquals("EST5EDT", Planned.of(InviteRequest.request(planned(zone = ZoneId.of("EST5EDT")), now))!!.event().zone)
    }

    @Test
    fun `read back by Mail's own reader - by the zone's name, as Google and Apple read it, and by its VTIMEZONE alone, as Outlook does`() {
        val text = InviteRequest.request(planned(), now)
        val invite = assertNotNull(Invitation.read(text.toByteArray(), ZoneOffset.UTC))
        assertEquals("REQUEST", invite.method)
        assertEquals("0b5b1a52-6c6e-4c1f-9d2a-3e4f5a6b7c8d@example.org", invite.uid)
        assertEquals(0, invite.sequence)
        assertEquals("Planning, and lunch; maybe", invite.summary)
        assertEquals(Instant.parse("2026-12-21T21:00:00Z"), invite.start.instant)
        assertEquals(Instant.parse("2026-12-21T22:00:00Z"), invite.end.instant)
        assertEquals("Room 4, Level 2", invite.location)
        assertEquals(ada, invite.organizerParty)
        assertEquals(listOf("ACCEPTED", "NEEDS-ACTION", "NEEDS-ACTION"), invite.attendees.map { it.partstat })
        assertEquals(listOf("ada.lovelace@example.org", "sushila.rao@example.com", "bo@example.net"), invite.attendees.map { it.party.email })
        // A name only the VTIMEZONE explains, as Outlook's Windows names are: its rules give the same instants.
        val renamed = text.replace("TZID:Australia/Sydney\r\nX-LIC-LOCATION:Australia/Sydney\r\n", "TZID:Custom\r\n").replace("TZID=Australia/Sydney", "TZID=Custom")
        val byRules = assertNotNull(Invitation.read(renamed.toByteArray(), ZoneOffset.UTC))
        assertEquals(invite.start.instant, byRules.start.instant)
        assertEquals(invite.end.instant, byRules.end.instant)
    }

    @Test
    fun `in the shapes Google, Outlook and Apple send - the same lines and parameters as Google's own invitation`() {
        val ours = assertNotNull(ICalendar.parse(InviteRequest.request(planned(), now).toByteArray()))
        val google = assertNotNull(ICalendar.parse(MadeUpInvites.google.toByteArray()))
        val outlook = assertNotNull(ICalendar.parse(MadeUpInvites.outlook.toByteArray()))
        for (name in listOf("PRODID", "VERSION", "CALSCALE", "METHOD")) assertNotNull(ours.first(name), name)
        // The VTIMEZONE is Google's own for the zone, line for line; each observance has every line Outlook's have.
        val zone = ours.children("VTIMEZONE").single()
        assertEquals(google.children("VTIMEZONE").single().lines(), zone.lines())
        val outlookLines = outlook.children("VTIMEZONE").single().children.first().props.map { it.name }
        for (o in zone.children) for (name in outlookLines) assertNotNull(o.first(name), "${o.name} lacks $name")
        // The event: every line of Google's that an invitation is read by.
        val ev = ours.children("VEVENT").single()
        for (name in listOf("DTSTART", "DTEND", "DTSTAMP", "ORGANIZER", "UID", "ATTENDEE", "SEQUENCE", "STATUS", "SUMMARY", "TRANSP")) assertNotNull(ev.first(name), name)
        assertEquals(ev.first("DTSTART")!!.param("TZID"), zone.first("TZID")!!.value)
        // A guest's line has the parameters of Google's (but its own X-NUM-GUESTS); the organiser's is ACCEPTED, as Google's is.
        val googleGuest = google.children("VEVENT").single().all("ATTENDEE")[1].params.keys - "X-NUM-GUESTS"
        assertEquals(googleGuest, ev.all("ATTENDEE")[1].params.keys)
        assertEquals("ACCEPTED", ev.all("ATTENDEE")[0].param("PARTSTAT"))
        assertEquals("TRUE", ev.all("ATTENDEE")[1].param("RSVP"))
        // Folded at 75 bytes, never inside a character; CRLF only.
        val text = InviteRequest.request(planned(summary = "Planung für das Frühjahr — ".repeat(8)), now)
        assertTrue(text.split("\r\n").all { it.toByteArray().size <= 75 }, text)
        assertTrue(!text.replace("\r\n", "").contains('\n'))
        assertEquals("Planung für das Frühjahr — ".repeat(8).trim(), assertNotNull(Invitation.read(text.toByteArray())).summary)
    }

    @Test
    fun `what is typed can't add a line, a guest, or end the event`() {
        val text = InviteRequest.request(planned(summary = "Hi\r\nATTENDEE:mailto:evil@example.com\rEND:VEVENT", location = "A\u000bB", note = "x\r\nMETHOD:CANCEL"), now)
        val lines = text.removeSuffix("\r\n").split("\r\n")
        assertTrue(lines.none { line -> line.any { it.code < 0x20 && it != '\t' } }, text)
        assertEquals(3, lines.count { it.startsWith("ATTENDEE") })
        assertEquals(1, lines.count { it == "END:VEVENT" })
        assertEquals(1, lines.count { it.startsWith("METHOD") })
    }

    @Test
    fun `an all-day event by its dates, a zone with no daylight time, UTC, and a meeting link`() {
        val picnic = planned().copy(allDay = true, startDate = LocalDate.of(2026, 12, 26), endDate = LocalDate.of(2026, 12, 28), start = null, end = null, location = "https://meet.example.com/abc")
        val text = InviteRequest.request(picnic, now)
        assertTrue("DTSTART;VALUE=DATE:20261226\r\nDTEND;VALUE=DATE:20261228\r\n" in text, text)
        assertTrue("VTIMEZONE" !in text)
        assertTrue("LOCATION:https://meet.example.com/abc\r\nURL:https://meet.example.com/abc\r\n" in text, text)
        assertEquals("Sat 26 Dec - Sun 27 Dec 2026", InviteRequest.whenWords(picnic))
        assertEquals(LocalDate.of(2026, 12, 26), assertNotNull(Invitation.read(text.toByteArray())).start.date)

        val utc = InviteRequest.request(planned(zone = ZoneId.of("UTC")), now)
        assertTrue("DTSTART:20261222T080000Z\r\nDTEND:20261222T090000Z\r\n" in utc, utc)
        assertTrue("VTIMEZONE" !in utc)

        val kolkata = InviteRequest.request(planned(zone = ZoneId.of("Asia/Kolkata")), now)
        assertTrue("BEGIN:STANDARD\r\nTZOFFSETFROM:+0530\r\nTZOFFSETTO:+0530\r\nTZNAME:IST\r\nDTSTART:19700101T000000\r\nEND:STANDARD\r\n" in kolkata, kolkata)
    }

    @Test
    fun `a date moved years away has its time in the VTIMEZONE - where each change is listed, in the whole and alone (#567)`() {
        // Morocco: an hour back for Ramadan, listed by year.
        val casablanca = ZoneId.of("Africa/Casablanca")
        val series = planned(casablanca).copy(repeat = Repeat(Repeat.WEEKLY, times = 2))
        for (day in listOf("2031-12-20", "2024-03-20")) {
            val date = series.on(LocalDate.of(2026, 12, 29), NewEvent("Planning", day, "08:00", "09:00"))
            val at = LocalDate.parse(day).atTime(8, 0)
            for (text in listOf(InviteRequest.request(series.copy(changed = listOf(date)), now), InviteRequest.request(date, now), InviteRequest.cancel(date, now))) {
                val zone = ICalendar.parse(text.toByteArray())!!.children("VTIMEZONE").single()
                for (t in listOf(at, LocalDateTime.of(2026, 12, 29, 8, 0))) assertEquals(casablanca.rules.getOffset(t), Invitation.offsetAt(zone, t), "$day, $t")
            }
        }
    }

    @Test
    fun `every zone's VTIMEZONE gives Java's own offsets, read back by Mail's reader, through the year of the event and the next`() {
        for (id in ZoneId.getAvailableZoneIds().sorted()) {
            val zone = ZoneId.of(id)
            val lines = Zones.vtimezone(zone, now)
            val tz = assertNotNull(ICalendar.parse(ICalendar.write(listOf("BEGIN:VCALENDAR") + lines + "END:VCALENDAR").toByteArray()), id).children("VTIMEZONE").single()
            var at = Instant.parse("2026-01-01T12:00:00Z")
            while (at < Instant.parse("2028-01-01T00:00:00Z")) {
                val want = zone.rules.getOffset(at)
                assertEquals(want, Invitation.offsetAt(tz, LocalDateTime.ofInstant(at, want)), "$id at $at")
                at = at.plusSeconds(9 * 86_400L)
            }
        }
    }

    @Test
    fun `a zone whose newer tzdata changes its rules - Cuba in 2026f, which skips 2026's fall-back and then keeps CST`() {
        val cst = ZoneOffset.ofHours(-5)
        val cdt = ZoneOffset.ofHours(-4)
        fun change(at: String, before: ZoneOffset, after: ZoneOffset) = ZoneOffsetTransition.of(LocalDateTime.parse(at), before, after)
        val rules = ZoneRules.of(
            cst, cst,
            emptyList(),
            listOf(change("2025-03-09T00:00", cst, cdt), change("2025-11-02T01:00", cdt, cst), change("2026-03-08T00:00", cst, cdt), change("2027-11-07T01:00", cdt, cst)),
            // Yearly rules again from 2028, as a JDK may have them: they agree at every real change, and are wrong for 2026.
            listOf(
                ZoneOffsetTransitionRule.of(java.time.Month.MARCH, 8, java.time.DayOfWeek.SUNDAY, java.time.LocalTime.MIDNIGHT, false, ZoneOffsetTransitionRule.TimeDefinition.WALL, cst, cst, cdt),
                ZoneOffsetTransitionRule.of(java.time.Month.NOVEMBER, 1, java.time.DayOfWeek.SUNDAY, java.time.LocalTime.of(1, 0), false, ZoneOffsetTransitionRule.TimeDefinition.WALL, cst, cdt, cst),
            ),
        )
        val lines = Zones.vtimezone(ZoneId.of("America/Havana"), rules, now)
        val tz = assertNotNull(ICalendar.parse(ICalendar.write(listOf("BEGIN:VCALENDAR") + lines + "END:VCALENDAR").toByteArray())).children("VTIMEZONE").single()
        var at = Instant.parse("2026-01-01T12:00:00Z")
        while (at < Instant.parse("2028-01-01T00:00:00Z")) {
            val want = rules.getOffset(at)
            assertEquals(want, Invitation.offsetAt(tz, LocalDateTime.ofInstant(at, want)), "at $at\n" + lines.joinToString("\n"))
            at = at.plusSeconds(86_400L)
        }
    }

    @Test
    fun `the message - text, HTML and text calendar with method REQUEST, and invite ics attached, as Google sends it`() {
        val calendar = InviteRequest.request(planned(), now)
        val m = OutgoingMessage(Address(ada.email, ada.name), guests.map { Address(it.email, it.name) }, subject = InviteRequest.subject(planned()),
            text = InviteRequest.text(planned()), html = InviteRequest.html(planned()), calendar = calendar, calendarMethod = "REQUEST", calendarFile = true)
        val date = ZonedDateTime.parse("2026-12-21T09:30:00Z")
        val raw = Outgoing.rfc5322(m, date, boundary = "b")
        assertTrue("Content-Type: multipart/mixed; boundary=\"files-b\"\r\n" in raw, raw)
        val inner = raw.split("--b")
        assertEquals(5, inner.size, raw)
        assertTrue(inner[3].startsWith("\r\nContent-Type: text/calendar; charset=UTF-8; method=REQUEST\r\n"), inner[3])
        assertEquals(calendar, String(Base64.getMimeDecoder().decode(inner[3].substringAfter("\r\n\r\n").trim())))
        val file = raw.substringAfter("--files-b\r\nContent-Type: application/ics")
        assertTrue(file.startsWith("; name=\"invite.ics\"\r\nContent-Transfer-Encoding: base64\r\nContent-Disposition: attachment; filename=\"invite.ics\"\r\n\r\n"), file)
        assertEquals(calendar, String(Base64.getMimeDecoder().decode(file.substringAfter("\r\n\r\n").substringBefore("--files-b--").trim())))
        assertTrue(raw.endsWith("--files-b--\r\n"))
        // What Gmail and SMTP are handed is the same message.
        assertEquals(raw, String(Outgoing.written(m, date, boundary = "b").bytes()))
    }
}
