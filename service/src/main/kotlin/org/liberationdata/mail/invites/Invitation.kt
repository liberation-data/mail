package org.liberationdata.mail.invites

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Period
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/*
 * A meeting invitation as Mail shows it (#227): one event of a calendar part whose METHOD is REQUEST (an invitation,
 * or an update of one) or CANCEL. Read from Google's, Outlook's and Apple's shapes:
 *  - times in UTC (`…Z`), at a TZID (an IANA name, Mozilla's `/mozilla.org/…/Europe/London`, or a name only its VTIMEZONE
 *    explains, as Outlook's "W. Europe Standard Time"), floating (this computer's zone), or all-day dates;
 *  - DTEND, else DURATION, else the start (a day, for a date);
 *  - the meeting link: Google's X-GOOGLE-CONFERENCE, Teams' X-MICROSOFT-SKYPETEAMSMEETINGURL, URL, else the first link of
 *    a known meeting service in LOCATION or DESCRIPTION.
 * Of several events (a series and its changed instances), the series. Anything it can't read is no invitation (null):
 * the message is shown as it is, never with an error.
 */

/** Someone on an invitation: the address as written (no `mailto:`), and the name (CN) if it gives one. */
data class Party(val email: String, val name: String?)

/** A guest: who, and their answer as the invitation has it (PARTSTAT, upper case; NEEDS-ACTION when none). */
data class Attendee(val party: Party, val partstat: String, val prop: Prop)

/**
 * When, as written: an all-day [date], or a time [instant] with the wall time it was written in ([local]; null for
 * UTC) and the zone's name as written ([tzid]), and its IANA zone when that is known ([zone]).
 */
data class EventTime(
    val instant: Instant?,
    val date: LocalDate?,
    val local: LocalDateTime? = null,
    val tzid: String? = null,
    val zone: ZoneId? = null,
)

data class Invitation(
    /** REQUEST or CANCEL. */
    val method: String,
    val uid: String,
    val sequence: Long,
    /** The instance of a series this is about, as written; null for a whole event or series. */
    val recurrenceId: Prop?,
    val summary: String?,
    val start: EventTime,
    val end: EventTime,
    val location: String?,
    val link: String?,
    val organizer: Prop?,
    val attendees: List<Attendee>,
    /** METHOD:CANCEL, or STATUS:CANCELLED. */
    val cancelled: Boolean,
    /** A series (RRULE or RDATE). */
    val recurring: Boolean,
    /** The event's own lines, and the calendar's VTIMEZONEs by TZID: what a reply repeats. */
    val event: Component,
    val timezones: Map<String, Component>,
    /** The whole calendar it came in: what its PUBLISH copy repeats ([Publish]). */
    val calendar: Component,
) {
    val allDay: Boolean get() = start.date != null
    val organizerParty: Party? get() = organizer?.let(::party)

    companion object {
        /** The invitation in [bytes], or null when there is none Mail can read. */
        fun read(bytes: ByteArray, here: ZoneId = ZoneId.systemDefault()): Invitation? = runCatching {
            ICalendar.parse(bytes)?.let { of(it, here) }
        }.getOrNull()

        fun of(cal: Component, here: ZoneId = ZoneId.systemDefault()): Invitation? {
            val method = cal.first("METHOD")?.value?.trim()?.uppercase(Locale.ROOT) ?: return null
            if (method != "REQUEST" && method != "CANCEL") return null
            val events = cal.children("VEVENT")
            val event = events.firstOrNull { it.first("RECURRENCE-ID") == null } ?: events.firstOrNull() ?: return null
            val uid = event.first("UID")?.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val zones = zonesOf(cal)
            val (start, end) = times(event, zones, here) ?: return null
            // An end that isn't of the start's kind, or before it, isn't read.
            if ((start.date == null) != (end.date == null)) return null
            if (start.date != null && end.date!! < start.date) return null
            if (start.instant != null && end.instant!! < start.instant) return null
            // Four figures in any zone: the page can't show other years.
            if (listOf(start, end).any { (it.date ?: it.instant!!.atZone(ZoneOffset.UTC).toLocalDate()).year !in 1..9998 }) return null
            val text = { name: String -> event.first(name)?.value?.let(ICalendar::text)?.trim()?.takeIf { it.isNotEmpty() } }
            val location = text("LOCATION")
            return Invitation(
                method = method,
                uid = uid,
                sequence = event.first("SEQUENCE")?.value?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
                recurrenceId = event.first("RECURRENCE-ID"),
                summary = text("SUMMARY"),
                start = start,
                end = end,
                location = location,
                link = link(event, location),
                organizer = event.first("ORGANIZER")?.takeIf { address(it.value) != null },
                attendees = event.all("ATTENDEE").mapNotNull { a ->
                    address(a.value)?.let { Attendee(party(a), a.param("PARTSTAT")?.uppercase(Locale.ROOT)?.ifBlank { null } ?: "NEEDS-ACTION", a) }
                },
                cancelled = method == "CANCEL" || event.first("STATUS")?.value?.trim()?.equals("CANCELLED", ignoreCase = true) == true,
                recurring = event.first("RRULE") != null || event.first("RDATE") != null,
                event = event,
                timezones = zones,
                calendar = cal,
            )
        }

        /** [event]'s start and end: DTEND, else DURATION, else the start (a day, for a date). Null when they can't be read. */
        internal fun times(event: Component, zones: Map<String, Component>, here: ZoneId): Pair<EventTime, EventTime>? {
            val start = time(event.first("DTSTART") ?: return null, zones, here) ?: return null
            val end = event.first("DTEND")?.let { time(it, zones, here) ?: return null }
                ?: event.first("DURATION")?.let { after(start, it.value) ?: return null }
                ?: if (start.date != null) EventTime(null, start.date.plusDays(1)) else start
            return start to end
        }

        /** [cal]'s VTIMEZONEs by TZID. */
        internal fun zonesOf(cal: Component): Map<String, Component> = cal.children("VTIMEZONE").mapNotNull { z -> z.first("TZID")?.value?.trim()?.let { it to z } }.toMap()

        /** Google names a guest with no name by their address: that is no name. */
        private fun party(p: Prop): Party {
            val email = address(p.value)!!
            return Party(email, p.param("CN")?.trim()?.takeIf { it.isNotEmpty() && !it.equals(email, ignoreCase = true) && !it.equals("mailto:$email", ignoreCase = true) })
        }

        /** The address of a `mailto:` value, as written; null for anything else. */
        internal fun address(value: String): String? {
            val v = value.trim()
            if (!v.startsWith("mailto:", ignoreCase = true)) return null
            val email = v.substring(7).trim()
            return email.takeIf { '@' in it && it.none { c -> c.isWhitespace() || c == '<' || c == '>' } }
        }

        // ---- times -------------------------------------------------------------------------------------------------

        private val DATE = DateTimeFormatter.ofPattern("uuuuMMdd")
        private val LOCAL = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")

        /** The longest zone name read. The longest IANA name is 32 characters, Outlook's own under 100. */
        internal const val MOST_ZONE_NAME = 255
        /** The most of a VTIMEZONE read, in characters: one with a zone's whole history is some 20,000. */
        internal const val MOST_ZONE = 64_000
        /** The most RDATEs read in a VTIMEZONE: a whole history has some 250. */
        internal const val MOST_ZONE_DATES = 1_000

        internal fun time(p: Prop, zones: Map<String, Component>, here: ZoneId): EventTime? {
            val v = p.value.trim()
            val dateOnly = p.param("VALUE")?.equals("DATE", ignoreCase = true) == true || (v.length == 8 && v.all(Char::isDigit))
            if (dateOnly) return runCatching { EventTime(null, LocalDate.parse(v.take(8), DATE)) }.getOrNull()
            if (v.endsWith("Z", ignoreCase = true)) {
                val local = runCatching { LocalDateTime.parse(v.dropLast(1), LOCAL) }.getOrNull() ?: return null
                return EventTime(local.toInstant(ZoneOffset.UTC), null)
            }
            val local = runCatching { LocalDateTime.parse(v, LOCAL) }.getOrNull() ?: return null
            val tzid = p.param("TZID")?.trim()?.takeIf { it.isNotEmpty() }
                // Floating: the same wall time wherever it is read.
                ?: return EventTime(local.atZone(here).toInstant(), null, local, null, here)
            if (tzid.length > MOST_ZONE_NAME) return null
            val zone = zoneOf(tzid, zones[tzid])
            if (zone != null) return EventTime(local.atZone(zone).toInstant(), null, local, tzid, zone)
            val offset = zones[tzid]?.let { offsetAt(it, local) } ?: return null
            return EventTime(local.toInstant(offset), null, local, tzid, null)
        }

        /** [start] plus a DURATION value (`PT1H30M`, `P1D`, `P1W`). */
        private fun after(start: EventTime, value: String): EventTime? {
            val v = value.trim().removePrefix("+")
            if (v.startsWith("-")) return null
            val weeks = Regex("^P(\\d+)W$").find(v)?.groupValues?.get(1)?.toLongOrNull()
            val (days, rest) = if (weeks != null) Period.ofWeeks(weeks.toInt()) to Duration.ZERO else {
                val m = Regex("^P(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?$").find(v) ?: return null
                val g = m.groupValues
                Period.ofDays(g[1].toIntOrNull() ?: 0) to Duration.ofHours(g[2].toLongOrNull() ?: 0).plusMinutes(g[3].toLongOrNull() ?: 0).plusSeconds(g[4].toLongOrNull() ?: 0)
            }
            start.date?.let { return EventTime(null, it.plus(days).plusDays(rest.toDays())) }
            val local = start.local
            val zone = start.zone
            // Days are days of the wall clock where the zone is known; hours are hours.
            if (local != null && zone != null) {
                val instant = local.plus(days).atZone(zone).toInstant().plus(rest)
                return start.copy(instant = instant, local = instant.atZone(zone).toLocalDateTime())
            }
            val instant = start.instant!!.plus(Duration.ofDays(days.days.toLong())).plus(rest)
            return start.copy(instant = instant, local = local?.plus(days)?.plus(rest))
        }

        /**
         * The IANA zone a TZID names: itself (Google's, Apple's), the end of a Mozilla-style path, or its VTIMEZONE's
         * X-LIC-LOCATION. But for UTC and GMT, one with no slash in it (CET, EST5EDT) only where there is no VTIMEZONE to say its
         * rules (#586).
         * Null when it names none (Outlook's Windows names: their VTIMEZONE's rules are used instead).
         */
        internal fun zoneOf(tzid: String, vtimezone: Component?): ZoneId? {
            fun iana(s: String): ZoneId? = s.trim().takeIf { it.length <= MOST_ZONE_NAME && ('/' in it || it == "UTC" || it == "GMT") }?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            iana(tzid)?.let { return it }
            Regex("([A-Za-z_]+/[A-Za-z0-9_+\\-]+(?:/[A-Za-z0-9_+\\-]+)?)$").find(tzid)?.groupValues?.get(1)?.let(::iana)?.let { return it }
            if (vtimezone == null) return tzid.takeIf { it in ZoneId.getAvailableZoneIds() }?.let(ZoneId::of)
            return vtimezone.first("X-LIC-LOCATION")?.value?.let(::iana)
        }

        /**
         * The offset a VTIMEZONE gives at [local]: that of the observance (STANDARD, DAYLIGHT) whose latest onset is at or
         * before it. Onsets from DTSTART, RDATE and yearly RRULEs by month and weekday (`BYMONTH=10;BYDAY=-1SU`, as
         * Outlook and Apple write them, or BYMONTHDAY with BYDAY). Null for rules of another shape, or more of them than any zone has ([observancesOf]).
         */
        internal fun offsetAt(tz: Component, local: LocalDateTime): ZoneOffset? {
            var best: Pair<LocalDateTime, ZoneOffset>? = null
            var earliest: Pair<LocalDateTime, ZoneOffset>? = null
            for (o in tz.observances ?: return null) {
                val onsets = o.onsets.toMutableList()
                if (o.yearly != null) for (year in listOf(local.year - 1, local.year)) {
                    if (year < o.dtstart.year) continue
                    val at = (yearly(year, o.yearly, o.dtstart) ?: return null).atTime(o.dtstart.toLocalTime())
                    if (o.until == null || at <= o.until) onsets += at
                }
                for (at in onsets) {
                    if (earliest == null || at < earliest.first) earliest = at to o.from
                    if (at <= local && (best == null || at > best.first)) best = at to o.to
                }
            }
            return best?.second ?: earliest?.second
        }

        /** One STANDARD or DAYLIGHT of a VTIMEZONE: [onsets], its DTSTART and RDATEs; [yearly], its RRULE's parts, up to [until]. */
        internal class Observance(val to: ZoneOffset, val from: ZoneOffset, val dtstart: LocalDateTime, val onsets: List<LocalDateTime>, val yearly: Map<String, String>?, val until: LocalDateTime?)

        /** [tz]'s observances, for [offsetAt]; null where one can't be read, or there are more than any zone has. Read once ([Component.observances]). */
        internal fun observancesOf(tz: Component): List<Observance>? {
            if (!bounded(tz)) return null
            return tz.children.filter { it.name == "STANDARD" || it.name == "DAYLIGHT" }.map { o ->
                val to = o.first("TZOFFSETTO")?.value?.let(::offset) ?: return null
                val from = o.first("TZOFFSETFROM")?.value?.let(::offset) ?: to
                val dtstart = o.first("DTSTART")?.value?.trim()?.let { runCatching { LocalDateTime.parse(it.removeSuffix("Z"), LOCAL) }.getOrNull() } ?: return null
                val rdates = o.all("RDATE").flatMap { it.value.split(',') }.mapNotNull { runCatching { LocalDateTime.parse(it.trim().removeSuffix("Z"), LOCAL) }.getOrNull() }
                val parts = o.first("RRULE")?.let { rule -> rule.value.split(';').mapNotNull { kv -> kv.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].uppercase(Locale.ROOT) to it[1].uppercase(Locale.ROOT) } }.toMap() }
                if (parts != null && parts["FREQ"] != "YEARLY") return null
                val until = parts?.get("UNTIL")?.let { u -> runCatching { LocalDateTime.parse(u.removeSuffix("Z"), LOCAL) }.recoverCatching { LocalDate.parse(u.take(8), DATE).atTime(23, 59, 59) }.getOrNull() }
                Observance(to, from, dtstart, listOf(dtstart) + rdates, parts, until)
            }
        }

        /** Whether [tz] is no longer than a time zone is, so what reading one costs is bounded. */
        private fun bounded(tz: Component): Boolean {
            var length = 0
            var dates = 0
            for (o in tz.children) for (p in o.props) {
                length += p.line.length
                if (p.name == "RDATE") dates += 1 + p.value.count { it == ',' }
                if (length > MOST_ZONE || dates > MOST_ZONE_DATES) return false
            }
            return true
        }

        /** The day a yearly rule falls on in [year]. */
        private fun yearly(year: Int, rule: Map<String, String>, dtstart: LocalDateTime): LocalDate? {
            val month = rule["BYMONTH"]?.toIntOrNull() ?: dtstart.monthValue
            if (month !in 1..12) return null
            val byDay = rule["BYDAY"] ?: return if (rule.keys.all { it in setOf("FREQ", "UNTIL", "BYMONTH", "INTERVAL") } && (rule["INTERVAL"] ?: "1") == "1") runCatching { LocalDate.of(year, month, dtstart.dayOfMonth) }.getOrNull() else null
            val m = BY_DAY.find(byDay) ?: return null
            val weekday = DAYS.getValue(m.groupValues[2])
            val first = LocalDate.of(year, month, 1)
            rule["BYMONTHDAY"]?.let { days ->
                // No month has more.
                val wanted = days.split(',', limit = 32).take(31).mapNotNull { it.trim().toIntOrNull() }
                return wanted.sorted().map { first.withDayOfMonth(it.coerceIn(1, first.lengthOfMonth())) }.firstOrNull { it.dayOfWeek == weekday }
            }
            val n = m.groupValues[1].toIntOrNull() ?: return null
            return when {
                n > 0 -> first.with(TemporalAdjusters.dayOfWeekInMonth(n, weekday)).takeIf { it.monthValue == month }
                n == -1 -> first.with(TemporalAdjusters.lastInMonth(weekday))
                else -> null
            }
        }

        private val BY_DAY = Regex("^([+-]?\\d)?(MO|TU|WE|TH|FR|SA|SU)$")
        private val DAYS = mapOf(
            "MO" to DayOfWeek.MONDAY, "TU" to DayOfWeek.TUESDAY, "WE" to DayOfWeek.WEDNESDAY, "TH" to DayOfWeek.THURSDAY,
            "FR" to DayOfWeek.FRIDAY, "SA" to DayOfWeek.SATURDAY, "SU" to DayOfWeek.SUNDAY,
        )

        /** `+0100`, `-0530`, `+010000`. */
        private fun offset(v: String): ZoneOffset? {
            val m = Regex("^([+-])(\\d{2})(\\d{2})(\\d{2})?$").find(v.trim()) ?: return null
            val sign = if (m.groupValues[1] == "-") -1 else 1
            return runCatching { ZoneOffset.ofHoursMinutesSeconds(sign * m.groupValues[2].toInt(), sign * m.groupValues[3].toInt(), sign * (m.groupValues[4].toIntOrNull() ?: 0)) }.getOrNull()
        }

        // ---- the meeting link -----------------------------------------------------------------------------------------

        private val MEETINGS = Regex(
            "https://(?:meet\\.google\\.com|[\\w.-]*zoom\\.us|teams\\.microsoft\\.com|teams\\.live\\.com|[\\w.-]*webex\\.com|whereby\\.com|meet\\.jit\\.si|facetime\\.apple\\.com)/[^\\s<>\"'\\\\)]*",
            RegexOption.IGNORE_CASE,
        )

        private fun link(event: Component, location: String?): String? {
            for (name in listOf("X-GOOGLE-CONFERENCE", "X-MICROSOFT-SKYPETEAMSMEETINGURL", "URL")) {
                event.first(name)?.value?.let(ICalendar::text)?.trim()?.let(::web)?.let { return it }
            }
            val description = event.first("DESCRIPTION")?.value?.let(ICalendar::text)
            return listOfNotNull(location, description).firstNotNullOfOrNull { MEETINGS.find(it)?.value?.trimEnd('.', ',', ';')?.let(::web) }
        }

        /** An https link, nothing else (no javascript:, no file:). */
        private fun web(s: String): String? = s.takeIf { it.startsWith("https://", ignoreCase = true) && it.length <= 2048 && it.none { c -> c.isWhitespace() || c == '"' || c == '<' || c == '>' } }
    }
}

/** The wall time of [t] in its own zone, for words: the time as written, else as it is in [here]. */
internal fun EventTime.wall(here: ZoneId): LocalDateTime? = local ?: instant?.atZone(here)?.toLocalDateTime()
