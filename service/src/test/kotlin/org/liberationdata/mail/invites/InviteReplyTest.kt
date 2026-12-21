package org.liberationdata.mail.invites

import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.OutgoingMessage
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The reply to an invitation, exactly: iTIP's REPLY (RFC 5546 §3.2.3) and the words beside it. */
class InviteReplyTest {
    private val sydney = ZoneId.of("Australia/Sydney")
    private val now = Instant.parse("2026-12-21T09:30:00Z")

    @Test
    fun `Google's invitation accepted - its UID, SEQUENCE, ORGANIZER and times, and only this person as attendee`() {
        val invite = assertNotNull(Invitation.read(MadeUpInvites.google.toByteArray(), sydney))
        val me = invite.attendees[1]
        assertEquals(
            "BEGIN:VCALENDAR\r\n" +
                "PRODID:-//Liberation Data//Mail//EN\r\n" +
                "VERSION:2.0\r\n" +
                "CALSCALE:GREGORIAN\r\n" +
                "METHOD:REPLY\r\n" +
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
                "UID:7kq2bc1vd3s0example@google.com\r\n" +
                "SEQUENCE:0\r\n" +
                "DTSTAMP:20261221T093000Z\r\n" +
                "DTSTART;TZID=Australia/Sydney:20261222T080000\r\n" +
                "DTEND;TZID=Australia/Sydney:20261222T090000\r\n" +
                "ORGANIZER;CN=Grace Hopper:mailto:grace.hopper@example.com\r\n" +
                "ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED;CN=Ada Lo\r\n" +
                " velace:mailto:ada.lovelace@example.org\r\n" +
                "SUMMARY:Planning\r\n" +
                "END:VEVENT\r\n" +
                "END:VCALENDAR\r\n",
            InviteReply.calendar(invite, me, Answer.ACCEPTED, now),
        )
        assertEquals("Accepted: Planning", InviteReply.subject(invite, Answer.ACCEPTED))
        assertEquals("Ada Lovelace has accepted: Planning, Tue 22 Dec 8:00", InviteReply.words(invite, me, Answer.ACCEPTED, sydney))
        assertEquals("Ada Lovelace may attend: Planning, Tue 22 Dec 8:00", InviteReply.words(invite, me, Answer.TENTATIVE, sydney))
        assertEquals("Declined: Planning", InviteReply.subject(invite, Answer.DECLINED))
    }

    @Test
    fun `an instance keeps its RECURRENCE-ID, an Outlook address keeps its case, Apple's name its quotes`() {
        val one = assertNotNull(Invitation.read(MadeUpInvites.instance.toByteArray()))
        val reply = InviteReply.calendar(one, one.attendees.single(), Answer.DECLINED, now)
        assertTrue("UID:weekly-madeup@google.com\r\nRECURRENCE-ID;TZID=Europe/London:20270104T093000\r\nSEQUENCE:3\r\n" in reply, reply)
        assertTrue("ATTENDEE;PARTSTAT=DECLINED;CN=Ada Lovelace:mailto:ada.lovelace@example.org\r\n" in reply, reply)

        val outlook = assertNotNull(Invitation.read(MadeUpInvites.outlook.toByteArray()))
        val o = InviteReply.calendar(outlook, outlook.attendees.single(), Answer.TENTATIVE, now)
        assertTrue("ATTENDEE;ROLE=REQ-PARTICIPANT;PARTSTAT=TENTATIVE;CN=Ada Lovelace:mailto:Ada@Example.org\r\n" in o.replace("\r\n ", ""), o)
        assertTrue("BEGIN:VTIMEZONE\r\nTZID:W. Europe Standard Time\r\n" in o)
        assertTrue("SEQUENCE:2\r\n" in o)
        assertEquals(1, Regex("^ATTENDEE", RegexOption.MULTILINE).findAll(o).count())

        val apple = assertNotNull(Invitation.read(MadeUpInvites.apple.toByteArray()))
        val a = InviteReply.calendar(apple, apple.attendees[0], Answer.ACCEPTED, now)
        assertTrue("CN=\"Lovelace, Ada\":mailto:ada@example.org" in a.replace("\r\n ", ""), a)
        assertTrue("SUMMARY:Boxing Day picnic\\, bring a plate\r\n" in a)
        assertEquals("Lovelace, Ada has accepted: Boxing Day picnic, bring a plate, Sat 26 Dec", InviteReply.words(apple, apple.attendees[0], Answer.ACCEPTED))
        // Every line folded at 75 bytes.
        assertTrue((reply + o + a).split("\r\n").all { it.toByteArray().size <= 75 })
    }

    @Test
    fun `a line break the invitation hides in a copied line - a quoted name, a zone's own line - never starts a line of the reply`() {
        // A lone CR is no line break to the reader (RFC 5545 breaks at CRLF), but may be to whoever reads the reply.
        val hostile = MadeUpInvites.google
            .replace("ORGANIZER;CN=Grace Hopper:", "ORGANIZER;CN=\"Grace\rATTENDEE;PARTSTAT=DECLINED:mailto:bo@example.net\":")
            .replace("X-LIC-LOCATION:Australia/Sydney", "X-LIC-LOCATION:Australia/Sydney\rBEGIN:VEVENT\u000bX")
        val invite = assertNotNull(Invitation.read(hostile.toByteArray(), sydney))
        val reply = InviteReply.calendar(invite, invite.attendees[1], Answer.ACCEPTED, now)
        val lines = reply.removeSuffix("\r\n").split("\r\n")
        assertTrue(lines.none { line -> line.any { it.code < 0x20 && it != '\t' || it.code == 0x7f } }, reply)
        assertEquals(1, lines.count { it.startsWith("ATTENDEE") }, reply)
        assertEquals(1, lines.count { it == "BEGIN:VEVENT" }, reply)
    }

    @Test
    fun `the message carries it as a third form, text calendar with method REPLY`() {
        val calendar = "BEGIN:VCALENDAR\r\nMETHOD:REPLY\r\nEND:VCALENDAR\r\n"
        val m = OutgoingMessage(Address("ada@example.org", "Ada"), listOf(Address("grace@example.com", null)), subject = "Accepted: Planning", text = "Ada has accepted", html = "<p>Ada has accepted</p>", calendar = calendar)
        val raw = Outgoing.rfc5322(m, ZonedDateTime.parse("2026-12-21T09:30:00Z"), boundary = "b")
        val parts = raw.split("--b")
        assertEquals(5, parts.size, raw)
        assertTrue(parts[3].startsWith("\r\nContent-Type: text/calendar; charset=UTF-8; method=REPLY\r\nContent-Transfer-Encoding: base64\r\n\r\n"), parts[3])
        assertEquals(calendar, String(Base64.getMimeDecoder().decode(parts[3].substringAfter("\r\n\r\n").trim())))
        assertTrue(parts[1].contains("text/plain") && parts[2].contains("text/html"))
    }
}
