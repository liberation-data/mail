package org.liberationdata.mail.invites

import com.fasterxml.jackson.annotation.JsonInclude
import org.liberationdata.mail.gmail.SendRefusedException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * How a meeting sent from Mail repeats (#242), as New invitation's Repeat gives it: [every] one of [DAILY], [WEEKLY] (the first
 * day's weekday), [MONTHLY] (its date), [MONTHLY_WEEKDAY] (its weekday of the month: the fourth Tuesday), [MONTHLY_LAST]
 * (the last such weekday) or [YEARLY] (its date); to its end [until] (`2027-03-23`, that day too), or [times] in all,
 * the first counted; with neither, it goes on. The first day itself is the meeting's own, so each rule below falls on it.
 * Its words are kept to New invitation's own (src/repeat.ts) by the table both tests read, repeat-cases.json.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class Repeat(val every: String, val until: String? = null, val times: Int? = null) {
    /** As it is sent, from a meeting whose first day is [first]; refused in words when it can't be. */
    fun checked(first: LocalDate): Repeat {
        if (every !in KINDS) throw SendRefusedException("Choose how the meeting repeats, so nothing was sent.")
        val last = until?.let { runCatching { LocalDate.parse(it.trim()) }.getOrNull()?.takeIf { d -> d.year <= 2999 } ?: throw SendRefusedException("Choose the day the meeting stops repeating, so nothing was sent.") }
        if (last != null && last < first) throw SendRefusedException("The meeting stops repeating before it starts, so nothing was sent.")
        if (last == null && times != null && times !in 2..MAX_TIMES) throw SendRefusedException("A meeting repeats from 2 to $MAX_TIMES times, so nothing was sent.")
        // The month's fifth Tuesday is its last; and only one in its last seven days is.
        val kind = when {
            every == MONTHLY_WEEKDAY && nth(first) > 4 -> MONTHLY_LAST
            every == MONTHLY_LAST && !lastOfMonth(first) -> MONTHLY_WEEKDAY
            else -> every
        }
        return Repeat(kind, last?.toString(), times.takeIf { last == null })
    }

    /** RRULE's value (RFC 5545 §3.3.10), every part of it said (Outlook goes by them, not by DTSTART): [zone] null for an all-day meeting. */
    fun rrule(first: LocalDate, zone: ZoneId?): String {
        val day = DAYS.getValue(first.dayOfWeek)
        val rule = when (every) {
            DAILY -> "FREQ=DAILY"
            WEEKLY -> "FREQ=WEEKLY;BYDAY=$day"
            MONTHLY -> "FREQ=MONTHLY;BYMONTHDAY=${first.dayOfMonth}"
            MONTHLY_WEEKDAY -> "FREQ=MONTHLY;BYDAY=${nth(first)}$day"
            MONTHLY_LAST -> "FREQ=MONTHLY;BYDAY=-1$day"
            else -> "FREQ=YEARLY;BYMONTH=${first.monthValue};BYMONTHDAY=${first.dayOfMonth}"
        }
        // In UTC for a meeting with times, whatever zone they are in: the end of that day there, the second before the next
        // (23:59:59 is skipped in Greenland the night its clocks go forward, and would be read back as the next day).
        val end = until?.let(LocalDate::parse)?.let { if (zone == null) DATE.format(it) else UTC.format(it.plusDays(1).atStartOfDay(zone).minusSeconds(1)) }
        return rule + (end?.let { ";UNTIL=$it" } ?: times?.let { ";COUNT=$it" }).orEmpty()
    }

    /** The days it falls on from [first], in order, as [rrule] says (#567); without an end when it has none, but for the years a meeting can be in. */
    fun days(first: LocalDate): Sequence<LocalDate> {
        val all = when (every) {
            DAILY -> generateSequence(first) { it.plusDays(1) }
            WEEKLY -> generateSequence(first) { it.plusWeeks(1) }
            // A month or a year without the day has no meeting.
            YEARLY -> generateSequence(first.year) { it + 1 }.map { YearMonth.of(it, first.monthValue) }.takeWhile { it.year <= LAST_YEAR }.mapNotNull { m -> first.dayOfMonth.takeIf(m::isValidDay)?.let(m::atDay) }
            else -> generateSequence(YearMonth.from(first)) { it.plusMonths(1) }.takeWhile { it.year <= LAST_YEAR }.mapNotNull { m ->
                when (every) {
                    MONTHLY -> first.dayOfMonth.takeIf(m::isValidDay)?.let(m::atDay)
                    MONTHLY_WEEKDAY -> m.atDay(1).with(TemporalAdjusters.dayOfWeekInMonth(nth(first), first.dayOfWeek))
                    else -> m.atDay(1).with(TemporalAdjusters.lastInMonth(first.dayOfWeek))
                }
            }
        }
        val last = until?.let(LocalDate::parse)
        return (times?.let(all::take) ?: all).takeWhile { it.year <= LAST_YEAR && (last == null || it <= last) }
    }

    /** Whether none of its days from [first] is after [day] (#625): its end may be a later day than its last. */
    fun endsOn(first: LocalDate, day: LocalDate): Boolean = days(first).none { it > day }

    /** The year of the last meeting from [first], or later than it; [MOST_YEARS] on at most, and for one that never ends. */
    fun lastYear(first: LocalDate): Int {
        val most = first.year + MOST_YEARS
        until?.let { return minOf(LocalDate.parse(it).year, most) }
        val n = (times ?: return most).toLong()
        val last = when (every) {
            DAILY -> first.plusDays(n)
            WEEKLY -> first.plusWeeks(n)
            // The 31st is in seven months of twelve, 29 February in one year of four (of eight, over 2100).
            YEARLY -> first.plusYears(n * 8)
            else -> first.plusMonths(n * 2)
        }
        return minOf(last.year, most)
    }

    /** "Every week on Tuesday, until Tue 23 Mar 2027". */
    fun words(first: LocalDate): String = rule(first) + (until?.let { ", until ${DAY.format(LocalDate.parse(it))}" } ?: times?.let { ", $it times" }).orEmpty()

    /** [words] without the end. */
    fun rule(first: LocalDate): String {
        val weekday = first.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
        val d = first.dayOfMonth
        return when (every) {
            DAILY -> "Every day"
            WEEKLY -> "Every week on $weekday"
            MONTHLY -> "Every month on the ${ordinal(d)}" + if (d > 28) ", in months that have one" else ""
            MONTHLY_WEEKDAY -> "Every month on the ${NTH[nth(first) - 1]} $weekday"
            MONTHLY_LAST -> "Every month on the last $weekday"
            else -> "Every year on $d ${first.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}" + if (d == 29 && first.monthValue == 2) ", in leap years" else ""
        }
    }

    companion object {
        const val DAILY = "daily"
        const val WEEKLY = "weekly"
        const val MONTHLY = "monthly"
        const val MONTHLY_WEEKDAY = "monthlyWeekday"
        const val MONTHLY_LAST = "monthlyLast"
        const val YEARLY = "yearly"
        val KINDS = setOf(DAILY, WEEKLY, MONTHLY, MONTHLY_WEEKDAY, MONTHLY_LAST, YEARLY)
        /** The most Outlook takes. */
        const val MAX_TIMES = 999
        /** How far on a series' time zone is written out for, when its changes have to be listed one by one ([Zones.vtimezone]). */
        const val MOST_YEARS = 30
        /** The last year a meeting can be in ([Organised]). */
        private const val LAST_YEAR = 2999

        private val DAYS = DayOfWeek.entries.associateWith { it.name.take(2) }
        private val NTH = listOf("first", "second", "third", "fourth")
        private val DATE = DateTimeFormatter.ofPattern("uuuuMMdd")
        private val LOCAL = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")
        private val UTC = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        private val DAY = DateTimeFormatter.ofPattern("EEE d MMM uuuu", Locale.ENGLISH)

        /** Which of its weekday in its month [d] is: 1 to 5. */
        private fun nth(d: LocalDate) = (d.dayOfMonth - 1) / 7 + 1
        private fun lastOfMonth(d: LocalDate) = d.dayOfMonth > d.lengthOfMonth() - 7
        private fun ordinal(n: Int) = "$n" + when { n in 11..13 -> "th"; n % 10 == 1 -> "st"; n % 10 == 2 -> "nd"; n % 10 == 3 -> "rd"; else -> "th" }

        /**
         * An RRULE [rrule] wrote, read back; null for any other. Its UNTIL was the end of a day by the zone's rules then: those
         * may have changed since (a newer tzdata), so the day is the one half a day before it, and the time isn't compared.
         */
        fun read(rrule: String, first: LocalDate, zone: ZoneId?): Repeat? {
            val parts = rrule.trim().split(';').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val until = parts["UNTIL"]?.let { u ->
                runCatching { if (zone == null) LocalDate.parse(u, DATE) else LocalDateTime.parse(u.removeSuffix("Z"), LOCAL).minusHours(12).toInstant(ZoneOffset.UTC).atZone(zone).toLocalDate() }.getOrNull() ?: return null
            }
            val rule = rrule.trim().replace(Regex(";UNTIL=[^;]*$"), "")
            return KINDS.map { Repeat(it, null, parts["COUNT"]?.toIntOrNull()) }.firstOrNull { it.rrule(first, zone) == rule }?.copy(until = until?.toString())
        }
    }
}

/**
 * One date of a repeating meeting, as its RECURRENCE-ID says it: a day (`2027-01-05`), or a time (an ISO instant), [here]
 * where it names no zone. An [allDay] one's is the day written, though it be written as a time there, as Outlook may.
 */
internal fun dateOfSeries(id: Prop, zones: Map<String, Component>, here: ZoneId, allDay: Boolean): String? {
    // This date and all after it: not one date.
    if (id.param("RANGE") != null) return null
    val t = Invitation.time(id, zones, here) ?: return null
    val day = t.date ?: t.local?.toLocalDate()
    // The years a meeting can be in ([Organised]): the page can't show just any.
    if ((day ?: t.instant!!.atZone(ZoneOffset.UTC).toLocalDate()).year !in 1900..2999) return null
    return if (day != null && (allDay || t.date != null)) day.toString() else t.instant.toString()
}
