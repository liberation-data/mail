package org.liberationdata.mail.invites

import org.liberationdata.mail.gmail.Ids
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The PUBLISH copy for the person's calendar app (#238, #289), and the providers that keep a calendar of their own. */
class PublishTest {
    private fun lines(s: String) = s.replace("\r\n ", "").split("\r\n")

    @Test
    fun `PUBLISH - the same UID and SEQUENCE, a new DTSTAMP, no ATTENDEE, the note after the event's own description`() {
        val cal = ICalendar.parse(MadeUpInvites.outlook.toByteArray())!!
        val out = lines(Publish.of(cal, "You said maybe.", Instant.parse("2026-12-22T01:02:03Z")))
        assertTrue("METHOD:PUBLISH" in out && out.none { it.startsWith("METHOD:REQUEST") })
        val invite = Invitation.of(cal)!!
        assertTrue("UID:${invite.uid}" in out && "SEQUENCE:${invite.sequence}" in out, out.toString())
        assertTrue("DTSTAMP:20261222T010203Z" in out)
        assertTrue(out.none { it.startsWith("ATTENDEE") })
        val description = out.single { it.startsWith("DESCRIPTION") && it != "DESCRIPTION:REMINDER" }
        assertTrue(description.endsWith("\\n\\nYou said maybe."), description)
        // Its zones, and its alarm with its own description, as they came.
        assertTrue("DESCRIPTION:REMINDER" in out)
        assertTrue(out.any { it == "TZID:W. Europe Standard Time" })
    }

    @Test
    fun `an event with no organiser line or description still gets the note, once`() {
        val cal = ICalendar.parse(
            ICalendar.write(listOf("BEGIN:VCALENDAR", "VERSION:2.0", "METHOD:REQUEST", "BEGIN:VEVENT", "UID:x@example.org", "DTSTART:20261222T080000Z", "SUMMARY:Planning", "END:VEVENT", "END:VCALENDAR"))
                .toByteArray(),
        )!!
        val out = lines(Publish.of(cal, "You accepted."))
        assertEquals(listOf("DESCRIPTION:You accepted."), out.filter { it.startsWith("DESCRIPTION") })
        assertEquals(lines(Publish.of(cal, null)).size + 1, out.size)
    }

    @Test
    fun `Google and Microsoft accounts keep invitations in their own calendar, by API or on their IMAP servers, and others don't`() {
        assertTrue(ProviderCalendar.adds(Ids.account("ada@example.org")))
        assertTrue(ProviderCalendar.adds(Ids.account("ada@example.org", "microsoft")))
        assertTrue(ProviderCalendar.adds(Ids.account("ada@example.org", "imap"), "imap.gmail.com"))
        assertTrue(ProviderCalendar.adds(Ids.account("ada@example.org", "imap"), "Outlook.Office365.com."))
        assertFalse(ProviderCalendar.adds(Ids.account("ada@example.org", "imap"), "imap.mail.me.com"))
        assertFalse(ProviderCalendar.adds(Ids.account("ada@example.org", "imap"), "imap.zoho.com"))
        assertFalse(ProviderCalendar.adds(Ids.account("ada@example.org", "imap")))
    }
}
