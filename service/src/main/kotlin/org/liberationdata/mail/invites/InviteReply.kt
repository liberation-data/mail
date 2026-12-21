package org.liberationdata.mail.invites

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * An answer to an invitation: its PARTSTAT, the word the API and the store use, how the reply says it, and how the
 * person's own calendar copy says it to them ([Invites.publishAnswered]).
 */
enum class Answer(val partstat: String, val json: String, val subject: String, val says: String, val yours: String) {
    ACCEPTED("ACCEPTED", "accepted", "Accepted", "has accepted", "You accepted."),
    TENTATIVE("TENTATIVE", "tentative", "Maybe", "may attend", "You said maybe."),
    DECLINED("DECLINED", "declined", "Declined", "has declined", "You declined.");

    companion object {
        fun of(json: String?): Answer? = entries.firstOrNull { it.json == json }
        fun ofPartstat(partstat: String?): Answer? = entries.firstOrNull { it.partstat == partstat }
    }
}

/**
 * The reply to an invitation (iTIP, RFC 5546 §3.2.3, by mail as RFC 6047): METHOD:REPLY with the invitation's UID,
 * SEQUENCE and RECURRENCE-ID, its ORGANIZER line as it came, a DTSTAMP of now, and one ATTENDEE, this person's, with
 * their answer. Only one: Google ignores a reply that repeats the other guests (or the organiser) as attendees. Its
 * DTSTART and DTEND go too, with the VTIMEZONEs they name, as Apple's and Outlook's replies carry them; and the summary,
 * for a person reading it. Nothing else of the event: a reply proposes no change.
 */
object InviteReply {
    const val PRODID = "-//Liberation Data//Mail//EN"
    private val STAMP = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    /** The calendar part's text, CRLF line ends, folded. */
    fun calendar(invite: Invitation, me: Attendee, answer: Answer, now: Instant = Instant.now()): String {
        val ev = invite.event
        val times = listOfNotNull(ev.first("DTSTART"), ev.first("DTEND"), ev.first("DURATION"))
        val named = (times + listOfNotNull(invite.recurrenceId)).mapNotNull { it.param("TZID")?.trim() }.distinct()
        val lines = buildList {
            add("BEGIN:VCALENDAR")
            add("PRODID:$PRODID")
            add("VERSION:2.0")
            add("CALSCALE:GREGORIAN")
            add("METHOD:REPLY")
            for (tzid in named) invite.timezones[tzid]?.let { addAll(it.lines()) }
            add("BEGIN:VEVENT")
            add("UID:${invite.uid}")
            invite.recurrenceId?.let { add(it.line) }
            add("SEQUENCE:${invite.sequence}")
            add("DTSTAMP:${STAMP.format(now)}")
            times.forEach { add(it.line) }
            add(invite.organizer!!.line)
            add(attendee(me, answer))
            invite.summary?.let { add("SUMMARY:${ICalendar.escape(it)}") }
            add("END:VEVENT")
            add("END:VCALENDAR")
        }
        return ICalendar.write(lines)
    }

    /** This person's line: their address exactly as the invitation wrote it, its CUTYPE, ROLE and name, and the answer. */
    internal fun attendee(me: Attendee, answer: Answer): String = buildString {
        append("ATTENDEE")
        me.prop.param("CUTYPE")?.takeIf { it.isNotBlank() }?.let { append(";CUTYPE=").append(ICalendar.paramValue(it)) }
        me.prop.param("ROLE")?.takeIf { it.isNotBlank() }?.let { append(";ROLE=").append(ICalendar.paramValue(it)) }
        append(";PARTSTAT=").append(answer.partstat)
        me.party.name?.let { append(";CN=").append(ICalendar.paramValue(it)) }
        append(":mailto:").append(me.party.email)
    }

    /** The subject: "Accepted: Planning". */
    fun subject(invite: Invitation, answer: Answer): String = "${answer.subject}: ${invite.summary ?: "(no title)"}"

    /** The words of the reply, for a person: "Ada Lovelace has accepted: Planning, Tue 22 Dec 8:00". */
    fun words(invite: Invitation, me: Attendee, answer: Answer, here: ZoneId = ZoneId.systemDefault()): String =
        "${me.party.name ?: me.party.email} ${answer.says}: ${invite.summary ?: "(no title)"}, ${whenWords(invite, here)}"

    private val DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)
    private val TIME = DateTimeFormatter.ofPattern("H:mm", Locale.ENGLISH)

    /** When, as the event has it: its own wall time (the organiser's), or the date of an all-day one. */
    internal fun whenWords(invite: Invitation, here: ZoneId): String {
        invite.start.date?.let { return DAY.format(it) }
        val wall = invite.start.wall(here) ?: return ""
        return "${DAY.format(wall)} ${TIME.format(wall)}"
    }

    /** The words as HTML: one paragraph, escaped. */
    fun html(words: String): String =
        "<p>" + words.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;") + "</p>"
}
