package org.liberationdata.mail.invites

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Invitations read as Google, Outlook and Apple send them, and what can't be read is none. */
class InvitationTest {
    private val sydney = ZoneId.of("Australia/Sydney")
    private fun read(s: String, here: ZoneId = sydney) = Invitation.read(s.toByteArray(), here)

    @Test
    fun `Google's - a zone by name, the Meet link, the guests and their answers`() {
        val i = assertNotNull(read(MadeUpInvites.google))
        assertEquals("REQUEST", i.method)
        assertEquals("7kq2bc1vd3s0example@google.com", i.uid)
        assertEquals(0, i.sequence)
        assertEquals("Planning", i.summary)
        // 8:00 in Sydney in December (daylight time, +11) is 21:00 UTC the day before.
        assertEquals(Instant.parse("2026-12-21T21:00:00Z"), i.start.instant)
        assertEquals(Instant.parse("2026-12-21T22:00:00Z"), i.end.instant)
        assertEquals(sydney, i.start.zone)
        assertEquals("https://meet.google.com/abc-defg-hij", i.link)
        assertNull(i.location)
        assertEquals(Party("grace.hopper@example.com", "Grace Hopper"), i.organizerParty)
        assertEquals(listOf("ACCEPTED", "NEEDS-ACTION", "NEEDS-ACTION"), i.attendees.map { it.partstat })
        assertEquals(Party("ada.lovelace@example.org", "Ada Lovelace"), i.attendees[1].party)
        // Google gives a guest with no name their address as CN: that is no name.
        assertEquals(Party("bo@example.net", null), i.attendees[2].party)
        assertFalse(i.cancelled)
        assertFalse(i.allDay)
    }

    @Test
    fun `Outlook's - a Windows zone read by its VTIMEZONE's rules, the Teams link from the description`() {
        val i = assertNotNull(read(MadeUpInvites.outlook))
        assertEquals("Quarterly review", i.summary)
        // 14:00 in Central Europe's summer time (+2).
        assertEquals(Instant.parse("2026-07-15T12:00:00Z"), i.start.instant)
        assertEquals("W. Europe Standard Time", i.start.tzid)
        assertNull(i.start.zone)
        assertEquals(2, i.sequence)
        assertEquals("Microsoft Teams Meeting", i.location)
        assertEquals("https://teams.microsoft.com/l/meetup-join/19%3ameeting_madeup%40thread.v2/0?context=%7b%7d", i.link)
        assertEquals("Ada@Example.org", i.attendees.single().party.email)
        // In winter the same rules give standard time (+1).
        val winter = read(MadeUpInvites.outlook.replace("20260715T140000", "20260115T140000").replace("20260715T150000", "20260115T150000"))
        assertEquals(Instant.parse("2026-01-15T13:00:00Z"), winter?.start?.instant)
    }

    @Test
    fun `a VTIMEZONE's rules on the days the clocks change, and a southern summer that began the year before`() {
        fun at(start: String, end: String = start.replaceRange(9, 11, "23")) =
            read(MadeUpInvites.outlook.replace("20260715T140000", start).replace("20260715T150000", end))?.start?.instant
        // Central Europe: summer time from 2:00 on the last Sunday of March, back at 3:00 on the last Sunday of October.
        assertEquals(Instant.parse("2027-03-28T00:30:00Z"), at("20270328T013000"))
        assertEquals(Instant.parse("2027-03-28T01:30:00Z"), at("20270328T033000"))
        assertEquals(Instant.parse("2026-10-24T23:30:00Z"), at("20261025T013000"))
        assertEquals(Instant.parse("2026-10-25T02:30:00Z"), at("20261025T033000"))
        // Sydney in Outlook's words: daylight time from October, so January is +11, from the onset of the year before.
        val aus = MadeUpInvites.outlook.replace("W. Europe Standard Time", "AUS Eastern Standard Time")
            .replace("TZOFFSETFROM:+0200\r\nTZOFFSETTO:+0100\r\nRRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=-1SU;BYMONTH=10", "TZOFFSETFROM:+1100\r\nTZOFFSETTO:+1000\r\nRRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=1SU;BYMONTH=4")
            .replace("TZOFFSETFROM:+0100\r\nTZOFFSETTO:+0200\r\nRRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=-1SU;BYMONTH=3", "TZOFFSETFROM:+1000\r\nTZOFFSETTO:+1100\r\nRRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=1SU;BYMONTH=10")
        assertTrue("BYMONTH=4" in aus && "BYDAY=1SU;BYMONTH=10" in aus)
        assertEquals(Instant.parse("2027-01-13T23:00:00Z"), read(aus.replace("20260715T140000", "20270114T100000").replace("20260715T150000", "20270114T110000"))?.start?.instant)
        assertEquals(Instant.parse("2026-07-15T04:00:00Z"), read(aus)?.start?.instant)
    }

    @Test
    fun `Apple's - all day over two days, a quoted name with a comma, a place over two lines`() {
        val i = assertNotNull(read(MadeUpInvites.apple))
        assertTrue(i.allDay)
        assertEquals(LocalDate.of(2026, 12, 26), i.start.date)
        assertEquals(LocalDate.of(2026, 12, 28), i.end.date)
        assertEquals("Boxing Day picnic, bring a plate", i.summary)
        assertEquals("Bradfield Park\nKirribilli", i.location)
        assertEquals(Party("ada@example.org", "Lovelace, Ada"), i.attendees[0].party)
        assertEquals(Party("grace@icloud.example", "Grace Hopper"), i.organizerParty)
        assertEquals(1, i.sequence)
        assertNull(i.link)
    }

    @Test
    fun `a cancellation, an instance of a series, and an update`() {
        assertTrue(assertNotNull(read(MadeUpInvites.googleCancel)).cancelled)
        val one = assertNotNull(read(MadeUpInvites.instance))
        assertEquals("RECURRENCE-ID;TZID=Europe/London:20270104T093000", one.recurrenceId?.line)
        assertEquals(Instant.parse("2027-01-05T09:30:00Z"), one.start.instant)
        assertEquals(1, assertNotNull(read(MadeUpInvites.googleUpdate)).sequence)
    }

    @Test
    fun `UTC, floating, DURATION, and a date with no end`() {
        fun event(lines: String) = "BEGIN:VCALENDAR\r\nMETHOD:REQUEST\r\nBEGIN:VEVENT\r\nUID:u1\r\n$lines\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val utc = assertNotNull(read(event("DTSTART:20261222T080000Z\r\nDURATION:PT1H30M")))
        assertEquals(Instant.parse("2026-12-22T09:30:00Z"), utc.end.instant)
        assertNull(utc.start.local)
        val floating = assertNotNull(read(event("DTSTART:20261222T080000\r\nDTEND:20261222T090000"), here = ZoneId.of("Europe/London")))
        assertEquals(Instant.parse("2026-12-22T08:00:00Z"), floating.start.instant)
        val day = assertNotNull(read(event("DTSTART;VALUE=DATE:20261222")))
        assertEquals(LocalDate.of(2026, 12, 23), day.end.date)
        // Mozilla's zone names end in the IANA one.
        val mozilla = assertNotNull(read(event("DTSTART;TZID=/mozilla.org/20050126_1/Europe/London:20260701T100000")))
        assertEquals(Instant.parse("2026-07-01T09:00:00Z"), mozilla.start.instant)
    }

    @Test
    fun `what isn't an invitation Mail can read is none`() {
        fun event(method: String, lines: String) = "BEGIN:VCALENDAR\r\n${method}BEGIN:VEVENT\r\nUID:u1\r\n$lines\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val start = "DTSTART:20261222T080000Z"
        assertNotNull(read(event("METHOD:REQUEST\r\n", start)))
        // No METHOD (a calendar file to import), or another (PUBLISH, REPLY, COUNTER): no banner.
        assertNull(read(event("", start)))
        assertNull(read(event("METHOD:PUBLISH\r\n", start)))
        assertNull(read(event("METHOD:REPLY\r\n", start)))
        // No start, no UID, an end before the start, a zone nothing explains, a broken block.
        assertNull(read(event("METHOD:REQUEST\r\n", "SUMMARY:x")))
        assertNull(read(event("METHOD:REQUEST\r\n", start).replace("UID:u1\r\n", "")))
        assertNull(read(event("METHOD:REQUEST\r\n", "$start\r\nDTEND:20261221T080000Z")))
        assertNull(read(event("METHOD:REQUEST\r\n", "DTSTART;TZID=Nowhere Standard Time:20261222T080000")))
        assertNull(read(event("METHOD:REQUEST\r\n", start).replace("END:VEVENT\r\n", "")))
        assertNull(read("not a calendar"))
        assertNull(Invitation.read(byteArrayOf(-1, 0, 13, 10, 32)))
    }

    @Test
    fun `a fold inside a character, and only https links`() {
        val folded = "BEGIN:VCALENDAR\r\nMETHOD:REQUEST\r\nBEGIN:VEVENT\r\nUID:u1\r\nDTSTART:20261222T080000Z\r\n".toByteArray() +
            "SUMMARY:Caf".toByteArray() + byteArrayOf(0xC3.toByte(), 13, 10, 32, 0xA9.toByte()) +
            "\r\nURL:javascript:alert(1)\r\nLOCATION:https://zoom.us/j/123 or room 4\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n".toByteArray()
        val i = assertNotNull(Invitation.read(folded))
        assertEquals("Café", i.summary)
        assertEquals("https://zoom.us/j/123", i.link)
    }
}

/** Which guest is this account. */
class InvitesMatchTest {
    @Test
    fun `Gmail ignores dots and a +tag, so Mail does at Gmail, and only there`() {
        assertEquals(Invites.normal("adalovelace@gmail.com"), Invites.normal("Ada.Lovelace+work@googlemail.com"))
        assertTrue(Invites.normal("ada.lovelace@example.org") != Invites.normal("adalovelace@example.org"))
        assertEquals("ada+x@example.org", Invites.normal("Ada+X@Example.org"))
    }
}
