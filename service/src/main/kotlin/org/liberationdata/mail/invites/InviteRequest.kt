package org.liberationdata.mail.invites

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.zone.ZoneOffsetTransition
import java.time.zone.ZoneOffsetTransitionRule
import java.time.zone.ZoneRules
import java.util.Locale
import java.util.TimeZone

/**
 * A meeting Mail sends invitations to (#238), as the person set it: an all-day one by its first day and the day after
 * its last, else by its wall times in [zone] (the person's own). [guests] never holds the organiser.
 */
data class Planned(
    val uid: String,
    val sequence: Long,
    val summary: String,
    val allDay: Boolean,
    val startDate: LocalDate?,
    /** The day after the last: DTEND is exclusive (RFC 5545 §3.6.1). */
    val endDate: LocalDate?,
    val start: LocalDateTime?,
    val end: LocalDateTime?,
    val zone: ZoneId,
    /** A place, or a meeting link, as typed. */
    val location: String?,
    val note: String?,
    val organizer: Party,
    val guests: List<Party>,
    /** The guests' answers so far, by address: what an update says of each (#241). None: not answered. */
    val answers: Map<String, Answer> = emptyMap(),
    /** How it repeats (#242); null for a single meeting. */
    val repeat: Repeat? = null,
    /** One date of a repeating meeting, changed on its own (#567): that date as the series has it, which it is known by (RECURRENCE-ID). */
    val replaces: Planned? = null,
    /** A repeating one's dates changed on their own (each with [replaces]), and the days of those cancelled. */
    val changed: List<Planned> = emptyList(),
    val without: List<LocalDate> = emptyList(),
    /** Dates cancelled with all after a day (#617) that had been moved to before it (each with [replaces]): for the words alone. */
    val gone: List<Planned> = emptyList(),
    /** The day it now ends before, a new invitation going on from there (#618): for the words alone. */
    val splitAt: LocalDate? = null,
) {
    /** The date of a repeating one that falls on [day], as the series has it. */
    fun on(day: LocalDate): Planned {
        val by = java.time.temporal.ChronoUnit.DAYS.between(first, day)
        return copy(startDate = startDate?.plusDays(by), endDate = endDate?.plusDays(by), start = start?.plusDays(by), end = end?.plusDays(by), repeat = null, changed = emptyList(), without = emptyList())
    }

    /** The date on [day] as [e] sets it instead, its guests the series' own until others are set (#619). */
    fun on(day: LocalDate, e: NewEvent): Planned {
        val from = LocalDate.parse(e.date)
        val to = e.endDate?.let(LocalDate::parse) ?: from
        return on(day).copy(
            summary = e.summary, location = e.location, note = e.note, replaces = on(day),
            startDate = from.takeIf { allDay }, endDate = to.plusDays(1).takeIf { allDay },
            start = from.takeIf { !allDay }?.atTime(LocalTime.parse(e.start)), end = to.takeIf { !allDay }?.atTime(LocalTime.parse(e.end)),
        )
    }

    /** What a reply's RECURRENCE-ID says of a date with this start ([dateOfSeries]): a day, or an ISO instant. */
    val dateKey: String get() = startDate?.toString() ?: start!!.atZone(zone).toInstant().toString()

    /** Its first day. */
    val first: LocalDate get() = startDate ?: start!!.toLocalDate()

    /**
     * When it is, whatever zone it was set in: what everyone is asked again for when it changes (#241). A repeating one's
     * (#242) is also how it repeats, and the zone its later dates are at the same time in (one always at GMT is read back as UTC).
     */
    val time: List<Any?> get() =
        (if (allDay) listOf(startDate, endDate) else listOf(start!!.atZone(zone).toInstant(), end!!.atZone(zone).toInstant())) +
            listOf(repeat, zone.normalized().takeIf { repeat != null && !allDay })

    /** As New invitation sets it, so it can be changed there. All day it has no zone: given times, it is in the person's own. */
    fun event(): NewEvent = NewEvent(
        summary = summary,
        date = (startDate ?: start!!.toLocalDate()).toString(),
        start = start?.toLocalTime()?.toString(),
        end = end?.toLocalTime()?.toString(),
        endDate = (endDate?.minusDays(1) ?: end!!.toLocalDate()).takeIf { it != (startDate ?: start!!.toLocalDate()) }?.toString(),
        allDay = allDay,
        zone = zone.id.takeIf { !allDay },
        location = location,
        note = note,
        repeat = repeat,
    )

    companion object {
        /** The meeting an [InviteRequest] of Mail's own says, read back; its guests, everyone on it but the organiser. */
        fun of(calendar: String): Planned? {
            return of(Invitation.read(calendar.toByteArray(), ZoneOffset.UTC) ?: return null)
        }

        /** As above, of one read already. */
        fun of(i: Invitation): Planned? {
            val organizer = i.organizerParty ?: return null
            // Mail wrote the TZID, a zone Java knows; [Invitation] goes by the rules beside one with no slash in it (EST5EDT, CET), and names none.
            val zone = i.start.zone ?: i.start.tzid?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC
            val first = i.start.date ?: i.start.local?.toLocalDate() ?: i.start.instant!!.atZone(zone).toLocalDate()
            // One Mail can't say as it is: never read as a single meeting.
            val repeat = i.event.first("RRULE")?.let { Repeat.read(it.value, first, zone.takeIf { !i.allDay }) ?: return null }
            fun wall(t: EventTime) = t.local ?: t.instant?.atZone(zone)?.toLocalDateTime()
            return Planned(
                uid = i.uid,
                sequence = i.sequence,
                summary = i.summary ?: "(no title)",
                allDay = i.allDay,
                startDate = i.start.date,
                endDate = i.end.date,
                start = wall(i.start),
                end = wall(i.end),
                // ZoneOffset.UTC's own id is "Z", which no page names a zone by.
                zone = if (zone == ZoneOffset.UTC) ZoneId.of("UTC") else zone,
                location = i.location,
                note = i.event.first("DESCRIPTION")?.value?.let(ICalendar::text)?.trim()?.ifEmpty { null },
                organizer = organizer,
                guests = i.attendees.map { it.party }.filter { !it.email.equals(organizer.email, ignoreCase = true) },
                repeat = repeat,
            )
        }
    }
}

/**
 * The invitation (iTIP REQUEST, RFC 5546 §3.2.2, by mail as RFC 6047). Google Calendar's own shape: times at a TZID that is an IANA name with its VTIMEZONE (Outlook
 * reads the zone from that block; Google and Apple by the name), the organiser among the attendees as ACCEPTED, each
 * guest REQ-PARTICIPANT, NEEDS-ACTION, RSVP=TRUE. Written by [ICalendar.write]: folded at 75 bytes, and no control
 * character typed can start a line of its own.
 */
object InviteRequest {
    private val STAMP = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val LOCAL = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")
    private val DATE = DateTimeFormatter.ofPattern("uuuuMMdd")

    /** The REQUEST's calendar part: CRLF line ends, folded. The organiser's own copy is made from it ([Organised.publish]). */
    fun request(p: Planned, now: Instant = Instant.now()): String = ICalendar.write(lines(p, now, cancel = false))

    /**
     * The CANCEL's calendar part (RFC 5546 §3.2.5, #241): the same event with its higher SEQUENCE, STATUS:CANCELLED, and
     * the guests it is cancelled for: all of them, or only those taken off it.
     */
    fun cancel(p: Planned, now: Instant = Instant.now()): String = ICalendar.write(lines(p, now, cancel = true))

    private fun lines(p: Planned, now: Instant, cancel: Boolean): List<String> = buildList {
        add("BEGIN:VCALENDAR")
        add("PRODID:${InviteReply.PRODID}")
        add("VERSION:2.0")
        add("CALSCALE:GREGORIAN")
        add(if (cancel) "METHOD:CANCEL" else "METHOD:REQUEST")
        val utc = p.zone.normalized() == ZoneOffset.UTC
        if (!p.allDay && !utc) {
            // Every time written, a changed date's own and the one it was, however far it was moved.
            val times = (listOf(p) + p.changed).flatMap { listOfNotNull(it, it.replaces) }.map { it.start!! }
            addAll(Zones.vtimezone(p.zone, times.min().atZone(p.zone).toInstant(), maxOf(times.max().year, p.repeat?.lastYear(p.first) ?: 0)))
        }
        addAll(event(p, now, cancel, utc))
        for (d in p.changed) addAll(event(d.copy(sequence = maxOf(d.sequence, p.sequence)), now, cancel, utc))
        add("END:VCALENDAR")
    }

    private fun event(p: Planned, now: Instant, cancel: Boolean, utc: Boolean): List<String> = buildList {
        /** The start of [d], as [name] says it. */
        fun start(name: String, d: Planned) = when {
            d.allDay -> "$name;VALUE=DATE:${DATE.format(d.startDate)}"
            utc -> "$name:${STAMP.format(d.start!!.toInstant(ZoneOffset.UTC))}"
            else -> "$name;TZID=${Zones.tzid(d.zone)}:${LOCAL.format(d.start)}"
        }
        add("BEGIN:VEVENT")
        add("UID:${p.uid}")
        p.replaces?.let { add(start("RECURRENCE-ID", it)) }
        add("SEQUENCE:${p.sequence}")
        add("DTSTAMP:${STAMP.format(now)}")
        add(start("DTSTART", p))
        add(start("DTEND", p.copy(startDate = p.endDate, start = p.end)))
        p.repeat?.let { add("RRULE:${it.rrule(p.first, p.zone.takeIf { !p.allDay })}") }
        for (day in p.without) add(start("EXDATE", p.on(day)))
        add("SUMMARY:${ICalendar.escape(p.summary)}")
        p.location?.let { add("LOCATION:${ICalendar.escape(it)}") }
        link(p.location)?.let { add("URL:$it") }
        p.note?.let { add("DESCRIPTION:${ICalendar.escape(it)}") }
        add("ORGANIZER${cn(p.organizer)}:mailto:${p.organizer.email}")
        add("ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED${cn(p.organizer)}:mailto:${p.organizer.email}")
        for (g in p.guests) {
            val partstat = p.answers[g.email]?.partstat ?: "NEEDS-ACTION"
            // Nothing is asked of anyone by a cancellation.
            add("ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=$partstat${if (cancel) "" else ";RSVP=TRUE"}${cn(g)}:mailto:${g.email}")
        }
        add(if (cancel) "STATUS:CANCELLED" else "STATUS:CONFIRMED")
        add("TRANSP:OPAQUE")
        add("END:VEVENT")
    }

    private fun cn(p: Party) = p.name?.takeIf { it.isNotBlank() }?.let { ";CN=" + ICalendar.paramValue(it) }.orEmpty()

    /** Where it is, when that is a meeting link: an https address alone. */
    fun link(location: String?): String? =
        location?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) && it.length <= 2048 && it.none { c -> c.isWhitespace() || c == '"' || c == '<' || c == '>' } }

    // ---- words -------------------------------------------------------------------------------------------------------

    private val DAY = DateTimeFormatter.ofPattern("EEE d MMM uuuu", Locale.ENGLISH)
    private val DAY_ONLY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)
    internal val TIME = DateTimeFormatter.ofPattern("H:mm", Locale.ENGLISH)

    /**
     * When, in the organiser's zone: "Tue 22 Dec 2026 8:00 - 9:00 (AEDT)", "Sat 26 Dec 2026", "Sat 26 Dec - Sun 27 Dec 2026".
     * A repeating meeting's first (#242), "(Sydney time)": its later dates may be in the other half of the year's time.
     */
    fun whenWords(p: Planned): String {
        if (p.allDay) {
            val first = p.startDate!!
            val last = p.endDate!!.minusDays(1)
            if (last <= first) return DAY.format(first)
            return "${if (first.year == last.year) DAY_ONLY.format(first) else DAY.format(first)} - ${DAY.format(last)}"
        }
        val start = p.start!!
        val end = p.end!!
        val name = if (p.repeat != null && !p.zone.rules.isFixedOffset) "${p.zone.id.substringAfterLast('/').replace('_', ' ')} time" else Zones.shortName(p.zone, start.atZone(p.zone).toInstant())
        val ends = if (end.toLocalDate() == start.toLocalDate()) TIME.format(end) else "${DAY.format(end)} ${TIME.format(end)}"
        return "${DAY.format(start)} ${TIME.format(start)} - $ends ($name)"
    }

    /** What a message about the event is: a new invitation, a change of one, or its cancellation (#241). */
    enum class Kind(val subject: String, val says: String) {
        NEW("Invitation", "has invited you to"),
        CHANGED("Updated invitation", "has changed"),
        CANCELLED("Cancelled", "has cancelled"),
        /** To those taken off it: the event goes on without them. */
        REMOVED("Cancelled", "has taken you off the guest list for"),
        /** One date of a repeating event (#567). */
        DATE_CHANGED("Updated invitation", "has changed one date of"),
        DATE_CANCELLED("Cancelled", "has cancelled one date of"),
        /** To those of its guests taken off one date (#619): it goes on without them. */
        DATE_REMOVED("Cancelled", "has taken you off the guest list for one date of"),
        /** A repeating one cancelled from a date on (#617): sent as a change, the dates before it staying. */
        ENDED("Cancelled from", "has cancelled, from"),
        /** A repeating one ended before a date, a new invitation going on from there (#618). */
        SPLIT("Changed from", "has changed, from"),
        ;

        val cancels: Boolean get() = this == CANCELLED || this == REMOVED || this == DATE_CANCELLED || this == DATE_REMOVED
    }

    /** What a new invitation that goes on from a repeating one, [was], ended before [day], says of that (#618): first in its description. */
    fun continues(was: Planned, day: LocalDate): String = "This continues the earlier series “${was.summary}”, which ends before ${DAY.format(day)}."

    /** [note] without what [continues] put first in it: said again of a later date, one changed so twice has only the last. */
    fun withoutContinues(note: String): String? = note.replace(CONTINUES, "").ifEmpty { null }

    private val CONTINUES = Regex("^This continues the earlier series “.*”, which ends before \\w{3} \\d{1,2} \\w{3} \\d{4}\\.(\\n\\n|$)")

    fun dayWords(day: LocalDate): String = DAY.format(day)

    /** "Invitation: Planning @ Tue 22 Dec 2026 8:00 - 9:00 (AEDT)", as Google's own begin. */
    fun subject(p: Planned, kind: Kind = Kind.NEW, from: LocalDate? = null): String =
        "${kind.subject}${from?.let { " ${DAY.format(it)}" }.orEmpty()}: ${p.summary} @ ${whenWords(p)}" + p.repeat?.let { ", ${it.rule(p.first).replaceFirstChar(Char::lowercase)}" }.orEmpty()

    /** The invitation in words, for a person and for a mail app that shows no calendar part. [from]: the date [Kind.ENDED] cancels it from, or [Kind.SPLIT] changes it from. */
    fun words(p: Planned, kind: Kind = Kind.NEW, from: LocalDate? = null): List<String> = buildList {
        add("${p.organizer.name ?: p.organizer.email} ${kind.says}${from?.let { " ${DAY.format(it)} on" }.orEmpty()}: ${p.summary}")
        // As the series has it, not "Was": moved before, the guests had it at another time than that.
        p.replaces?.takeIf { it.time != p.time }?.let { add("Instead of: ${whenWords(it)}") }
        add("When: ${whenWords(p)}")
        p.repeat?.let { add("Repeats: ${it.words(p.first).replaceFirstChar(Char::lowercase)}") }
        if (kind == Kind.NEW || kind == Kind.CHANGED || kind == Kind.ENDED || kind == Kind.SPLIT) {
            // Its dates changed on their own, in order: said for a mail app that shows no calendar part.
            val own = p.changed.map { it.replaces!!.first to if (it.time == it.replaces.time) "changed" else "now ${whenWords(it)}" } + p.without.map { it to "cancelled" }
            if (own.isNotEmpty()) add("Except:\n" + own.sortedBy { it.first }.joinToString("\n") { (day, what) -> "${DAY.format(day)}: $what" })
        }
        if (kind == Kind.DATE_CHANGED || kind == Kind.DATE_CANCELLED || kind == Kind.DATE_REMOVED) add("The other dates stay as they are.")
        if (p.gone.isNotEmpty()) add("${if (p.splitAt != null) "No longer in this series" else if (kind == Kind.ENDED) "Cancelled too" else "Cancelled"}:\n" + p.gone.joinToString("\n") { "${DAY.format(it.replaces!!.first)}: was moved to ${whenWords(it)}" })
        if (kind == Kind.ENDED || kind == Kind.SPLIT) add("The dates before that stay as they are.")
        p.splitAt?.let { add("Those invited to the dates from ${DAY.format(it)} on get a new invitation.") }
        p.location?.let { add("Where: ${it.lines().joinToString(", ")}") }
        if (kind.cancels) return@buildList
        add("Guests: " + (listOf(p.organizer) + p.guests).joinToString(", ") { it.name ?: it.email })
        p.note?.let { add(it) }
    }

    fun text(p: Planned, kind: Kind = Kind.NEW, from: LocalDate? = null): String = words(p, kind, from).joinToString("\n\n")

    fun html(p: Planned, kind: Kind = Kind.NEW, from: LocalDate? = null): String = words(p, kind, from).joinToString("") { para ->
        "<p>" + para.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("\n", "<br>") + "</p>"
    }
}

/**
 * A VTIMEZONE (RFC 5545 §3.6.5) made from Java's zone rules: the IANA name as TZID and X-LIC-LOCATION (as Google writes
 * it; a bare offset is named by [tzid], with no X-LIC-LOCATION), standard and daylight time each a yearly rule from 1970, the shape Google's, Apple's and Outlook's have. A zone
 * whose rules a yearly RRULE can't say (none for the years ahead, a change at 24:00) gets instead each change from the
 * year before the event to two after it, or after a repeating one's last (#242); one with no changes, one STANDARD. What is made is read back with Mail's own
 * reader ([Invitation.offsetAt]) an hour each side of every change in those years, and the plain changes are written
 * when it disagrees.
 */
object Zones {
    private val LOCAL = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")
    private val DAYS = mapOf(
        java.time.DayOfWeek.MONDAY to "MO", java.time.DayOfWeek.TUESDAY to "TU", java.time.DayOfWeek.WEDNESDAY to "WE",
        java.time.DayOfWeek.THURSDAY to "TH", java.time.DayOfWeek.FRIDAY to "FR", java.time.DayOfWeek.SATURDAY to "SA",
        java.time.DayOfWeek.SUNDAY to "SU",
    )

    /**
     * [zone]'s name as a TZID: its own, but for a bare offset's colon (`GMT+10:00`, where a computer's zone is set so), which
     * would end the property's name there (#585). `GMT+1000` is the same zone to Java.
     */
    fun tzid(zone: ZoneId): String = zone.id.replace(":", "")

    /** "AEDT" at [at], as TZNAME has it; "UTC+0530" when Java knows no name. */
    fun shortName(zone: ZoneId, at: Instant): String = name(zone, zone.rules.isDaylightSavings(at))

    /** [zone]'s VTIMEZONE lines for an event at [around], and to [last], the year a repeating one ends, checked against Java's rules for the years about them. */
    fun vtimezone(zone: ZoneId, around: Instant, last: Int? = null): List<String> = vtimezone(zone, zone.rules, around, last)

    /** As above, from [rules] given: the tests try a zone's rules as a newer tzdata has them. */
    internal fun vtimezone(zone: ZoneId, rules: ZoneRules, around: Instant, last: Int? = null): List<String> {
        val from = around.atZone(ZoneOffset.UTC).year - 1
        val until = maxOf(from + 3, (last ?: from) + 2)
        val checks = changes(rules, from, until)
        val yearly = yearly(zone, rules)
        if (yearly != null && agrees(yearly, checks, rules, from, until)) return yearly
        return plain(zone, rules, around, checks)
    }

    /** The zone's changes from the start of [from] to the start of [until]. */
    private fun changes(rules: ZoneRules, from: Int, until: Int): List<ZoneOffsetTransition> {
        val out = mutableListOf<ZoneOffsetTransition>()
        val end = LocalDate.of(until, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant()
        var t = rules.nextTransition(LocalDate.of(from, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant().minusSeconds(1))
        while (t != null && t.instant < end) {
            out += t
            t = rules.nextTransition(t.instant)
        }
        return out
    }

    /** The zone's present rules as yearly observances; null when they can't be said so. */
    private fun yearly(zone: ZoneId, rules: ZoneRules): List<String>? {
        val list = rules.transitionRules
        if (list.isEmpty()) return null
        return buildList {
            add("BEGIN:VTIMEZONE")
            add("TZID:${zone.id}")
            add("X-LIC-LOCATION:${zone.id}")
            for (r in list.sortedBy { it.month }) {
                if (r.isMidnightEndOfDay) return null
                val byDay = byDay(r) ?: return null
                val kind = if (r.offsetAfter.totalSeconds > r.standardOffset.totalSeconds) "DAYLIGHT" else "STANDARD"
                add("BEGIN:$kind")
                add("TZOFFSETFROM:${offset(r.offsetBefore)}")
                add("TZOFFSETTO:${offset(r.offsetAfter)}")
                add("TZNAME:${name(zone, kind == "DAYLIGHT")}")
                add("DTSTART:${LOCAL.format(r.createTransition(1970).dateTimeBefore)}")
                add("RRULE:FREQ=YEARLY;BYMONTH=${r.month.value}$byDay")
                add("END:$kind")
            }
            add("END:VTIMEZONE")
        }
    }

    /** A rule's day in RRULE's words: `;BYDAY=1SU`, `;BYDAY=-1SU`, `;BYMONTHDAY=8,…,14;BYDAY=SU`, or nothing (DTSTART's date). */
    private fun byDay(r: ZoneOffsetTransitionRule): String? {
        val d = r.dayOfMonthIndicator
        val dow = r.dayOfWeek ?: return if (d > 0) "" else null
        val day = DAYS.getValue(dow)
        return when {
            d == -1 -> ";BYDAY=-1$day"
            d > 0 && (d - 1) % 7 == 0 -> ";BYDAY=${(d - 1) / 7 + 1}$day"
            // Java keeps a month's last such day as the first on or after its 25th (of 31) or 24th (of 30).
            d > 0 && r.month != java.time.Month.FEBRUARY && d + 6 == r.month.maxLength() -> ";BYDAY=-1$day"
            d in 1..22 -> ";BYMONTHDAY=${(d..d + 6).joinToString(",")};BYDAY=$day"
            else -> null
        }
    }

    /** Each of [changes] an observance of its own, after one for the offset before the first. */
    private fun plain(zone: ZoneId, rules: ZoneRules, around: Instant, changes: List<ZoneOffsetTransition>): List<String> = buildList {
        add("BEGIN:VTIMEZONE")
        add("TZID:${tzid(zone)}")
        if (zone.id in ZoneId.getAvailableZoneIds()) add("X-LIC-LOCATION:${zone.id}")
        val first = changes.firstOrNull()
        val offsetFirst = first?.offsetBefore ?: rules.getOffset(around)
        val daylightFirst = rules.isDaylightSavings(first?.instant?.minusSeconds(1) ?: around)
        val base = if (daylightFirst) "DAYLIGHT" else "STANDARD"
        add("BEGIN:$base")
        add("TZOFFSETFROM:${offset(offsetFirst)}")
        add("TZOFFSETTO:${offset(offsetFirst)}")
        add("TZNAME:${name(zone, daylightFirst)}")
        add("DTSTART:19700101T000000")
        add("END:$base")
        for (c in changes) {
            val daylight = rules.isDaylightSavings(c.instant)
            val kind = if (daylight) "DAYLIGHT" else "STANDARD"
            add("BEGIN:$kind")
            add("TZOFFSETFROM:${offset(c.offsetBefore)}")
            add("TZOFFSETTO:${offset(c.offsetAfter)}")
            add("TZNAME:${name(zone, daylight)}")
            add("DTSTART:${LOCAL.format(c.dateTimeBefore)}")
            add("END:$kind")
        }
        add("END:VTIMEZONE")
    }

    /**
     * Whether Mail's own reader gives the zone's offset from [lines] an hour each side of each of [changes], and at noon
     * (UTC) each day from the start of [from] to the start of [until]: yearly rules may say a change in a year that has none (Cuba skips
     * 2026's in tzdata 2026f, its rules starting again later), which the changes alone can't show.
     */
    private fun agrees(lines: List<String>, changes: List<ZoneOffsetTransition>, rules: ZoneRules, from: Int, until: Int): Boolean {
        val cal = ICalendar.parse(ICalendar.write(listOf("BEGIN:VCALENDAR") + lines + "END:VCALENDAR").toByteArray()) ?: return false
        val tz = cal.children("VTIMEZONE").singleOrNull() ?: return false
        val start = LocalDate.of(from, 1, 1)
        val days = (0 until java.time.temporal.ChronoUnit.DAYS.between(start, LocalDate.of(until, 1, 1))).map { start.plusDays(it).atTime(12, 0).toInstant(ZoneOffset.UTC) }
        for (at in changes.flatMap { listOf(it.instant.minusSeconds(3600), it.instant.plusSeconds(3600)) } + days) {
            val want = rules.getOffset(at)
            if (Invitation.offsetAt(tz, LocalDateTime.ofInstant(at, want)) != want) return false
        }
        return true
    }

    private fun name(zone: ZoneId, daylight: Boolean): String {
        val n = TimeZone.getTimeZone(zone).getDisplayName(daylight, TimeZone.SHORT, Locale.ENGLISH)
        return if (n.startsWith("GMT") && n.length > 3) "UTC" + n.substring(3).replace(":", "") else n
    }

    private fun offset(o: ZoneOffset): String {
        val s = o.totalSeconds
        val a = kotlin.math.abs(s)
        val base = "%s%02d%02d".format(Locale.ROOT, if (s < 0) "-" else "+", a / 3600, a / 60 % 60)
        return if (a % 60 != 0) base + "%02d".format(Locale.ROOT, a % 60) else base
    }
}
