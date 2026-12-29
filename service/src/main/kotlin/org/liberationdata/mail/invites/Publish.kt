package org.liberationdata.mail.invites

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * A copy of an event for the person's own calendar app (Add to calendar, #238 and #289): the calendar as it came,
 * METHOD:PUBLISH and a new DTSTAMP, the same UID and SEQUENCE (so a later update or cancellation of it matches), and
 * no ATTENDEE (PUBLISH has none, RFC 5546 §3.2.1), so a calendar adds it as the person's own event, not an invitation
 * to answer. What the guest lines said goes in words instead: [note], after the event's own DESCRIPTION.
 */
object Publish {
    private val STAMP = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    /** [cal] as PUBLISH, CRLF line ends, folded. [noteOf]: the note of one of its events, where they don't all have [note] (one date's own guests, #619). */
    fun of(cal: Component, note: String?, now: Instant = Instant.now(), noteOf: (Component) -> String? = { note }): String {
        val lines = buildList {
            add("BEGIN:VCALENDAR")
            for (p in cal.props) add(if (p.name == "METHOD") "METHOD:PUBLISH" else p.line)
            for (c in cal.children) {
                if (c.name != "VEVENT") { addAll(c.lines()); continue }
                add("BEGIN:VEVENT")
                val words = listOfNotNull(c.first("DESCRIPTION")?.value?.let(ICalendar::text), noteOf(c))
                    .joinToString("\n\n").takeIf { it.isNotEmpty() }?.let { "DESCRIPTION:${ICalendar.escape(it)}" }
                var said = false
                for (p in c.props) when (p.name) {
                    "ATTENDEE", "DESCRIPTION" -> {}
                    "DTSTAMP" -> add("DTSTAMP:${STAMP.format(now)}")
                    "ORGANIZER" -> {
                        add(p.line)
                        if (!said) words?.let(::add)
                        said = true
                    }
                    else -> add(p.line)
                }
                if (!said) words?.let(::add)
                c.children.forEach { addAll(it.lines()) }
                add("END:VEVENT")
            }
            add("END:VCALENDAR")
        }
        return ICalendar.write(lines)
    }
}
