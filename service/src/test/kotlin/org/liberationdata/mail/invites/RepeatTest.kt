package org.liberationdata.mail.invites

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.SendRefusedException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A repeating meeting sent from Mail (#242): its RRULE and words, by the table the page reads too, and its time zone over the whole of it. */
class RepeatTest {
    private data class Case(val first: String, val repeat: Repeat, val sent: Repeat? = null, val words: String, val rrule: String)
    private data class Table(val about: String, val maxTimes: Int, val cases: List<Case>)

    private val table: Table = jacksonObjectMapper().readValue(javaClass.getResource("/repeat-cases.json")!!)
    private val now = Instant.parse("2026-12-21T09:30:00Z")
    private val sydney = ZoneId.of("Australia/Sydney")

    private fun planned(repeat: Repeat?, zone: ZoneId = sydney, date: LocalDate = LocalDate.of(2026, 12, 22)) = Planned(
        "series@example.org", 0, "Planning", false, null, null, date.atTime(8, 0), date.atTime(9, 0), zone, null, null,
        Party("ada.lovelace@example.org", "Ada Lovelace"), listOf(Party("bo@example.net", null)), repeat = repeat,
    )

    private fun allDay(repeat: Repeat, date: LocalDate) = planned(repeat).copy(allDay = true, startDate = date, endDate = date.plusDays(1), start = null, end = null)
    private fun rrule(text: String) = text.substringAfter("BEGIN:VEVENT").lines().single { it.startsWith("RRULE:") }.trim().removePrefix("RRULE:")

    @Test
    fun `each choice in the table is said and sent as it says, all day and at a time, and read back the same`() {
        assertEquals(Repeat.KINDS, table.cases.map { it.repeat.every }.toSet())
        for (c in table.cases) {
            val first = LocalDate.parse(c.first)
            val r = c.repeat.checked(first)
            assertEquals(c.sent ?: c.repeat, r, c.words)
            assertEquals(c.words, r.words(first))
            assertEquals(c.rrule, r.rrule(first, null), c.words)
            val days = InviteRequest.request(allDay(r, first), now)
            assertEquals(c.rrule, rrule(days), c.words)
            for (zone in listOf("Australia/Sydney", "America/New_York", "UTC", "CET")) {
                val p = planned(r, ZoneId.of(zone), first)
                for (text in listOf(InviteRequest.request(p, now), InviteRequest.cancel(p, now))) assertEquals(r, assertNotNull(Planned.of(text), "$zone $text").event().repeat, "$zone ${c.words}")
            }
            for (text in listOf(days, InviteRequest.cancel(allDay(r, first), now))) assertEquals(r, Planned.of(text)!!.event().repeat, c.words)
        }
    }

    @Test
    fun `the days it falls on - a month or year without the day has none, and the first is counted (#567)`() {
        fun days(first: String, r: Repeat, n: Int = 4) = r.days(LocalDate.parse(first)).take(n).map { it.toString() }.toList()
        assertEquals(listOf("2027-02-27", "2027-02-28", "2027-03-01"), days("2027-02-27", Repeat(Repeat.DAILY, times = 3), 9))
        assertEquals(listOf("2026-12-22", "2026-12-29", "2027-01-05"), days("2026-12-22", Repeat(Repeat.WEEKLY, until = "2027-01-11"), 9))
        assertEquals(listOf("2027-01-31", "2027-03-31", "2027-05-31", "2027-07-31"), days("2027-01-31", Repeat(Repeat.MONTHLY)))
        assertEquals(listOf("2026-12-22", "2027-01-26", "2027-02-23", "2027-03-23"), days("2026-12-22", Repeat(Repeat.MONTHLY_WEEKDAY)))
        assertEquals(listOf("2026-12-31", "2027-01-28", "2027-02-25", "2027-03-25"), days("2026-12-31", Repeat(Repeat.MONTHLY_LAST)))
        assertEquals(listOf("2028-02-29", "2032-02-29", "2036-02-29"), days("2028-02-29", Repeat(Repeat.YEARLY, times = 3), 9))
        assertEquals(LocalDate.of(2999, 12, 28), Repeat(Repeat.DAILY).days(LocalDate.of(2999, 12, 25)).elementAt(3))
        assertEquals(LocalDate.of(2999, 12, 31), Repeat(Repeat.MONTHLY).days(LocalDate.of(2026, 12, 31)).last())
    }

    @Test
    fun `the day it ends is in UTC for a meeting with times - the end of that day where the meeting is`() {
        val r = Repeat(Repeat.WEEKLY, until = "2027-03-23")
        assertEquals("FREQ=WEEKLY;BYDAY=TU;UNTIL=20270323T125959Z", rrule(InviteRequest.request(planned(r), now)))
        assertEquals("FREQ=WEEKLY;BYDAY=TU;UNTIL=20270324T035959Z", rrule(InviteRequest.request(planned(r, ZoneId.of("America/New_York")), now)))
        assertEquals("FREQ=WEEKLY;BYDAY=TU;UNTIL=20270323T235959Z", rrule(InviteRequest.request(planned(r, ZoneId.of("UTC")), now)))
        // Greenland's clocks go from 23:00 to midnight that Saturday: still that day's end, and read back as that day.
        val nuuk = planned(Repeat(Repeat.WEEKLY, until = "2027-03-27"), ZoneId.of("America/Nuuk"), LocalDate.of(2027, 1, 2))
        val text = InviteRequest.request(nuuk, now)
        assertEquals("FREQ=WEEKLY;BYDAY=SA;UNTIL=20270328T005959Z", rrule(text))
        assertEquals(nuuk.repeat, assertNotNull(Planned.of(text)).repeat)
    }

    @Test
    fun `one sent before its zone's rules changed is still read, to the same day, so it can be changed and cancelled`() {
        val r = Repeat(Repeat.WEEKLY, until = "2027-03-23")
        val text = InviteRequest.cancel(planned(r), now)
        for (then in listOf("T115959Z", "T135959Z")) {
            val p = assertNotNull(Planned.of(text.replace("T125959Z", then)), then)
            assertEquals(r, p.repeat, then)
            assertEquals(planned(r).time, p.time, then)
        }
    }

    @Test
    fun `refused in words - a choice Mail doesn't know, an end before it starts or that is no day, too few or too many times`() {
        val first = LocalDate.of(2026, 12, 22)
        fun why(r: Repeat) = assertFailsWith<SendRefusedException> { r.checked(first) }.message
        assertEquals("Choose how the meeting repeats, so nothing was sent.", why(Repeat("hourly")))
        assertEquals("The meeting stops repeating before it starts, so nothing was sent.", why(Repeat(Repeat.DAILY, until = "2026-12-21")))
        for (day in listOf("soon", "", "2026-02-30", "+12026-12-22")) assertEquals("Choose the day the meeting stops repeating, so nothing was sent.", why(Repeat(Repeat.DAILY, until = day)))
        for (n in listOf(-1, 0, 1, table.maxTimes + 1)) assertEquals("A meeting repeats from 2 to ${table.maxTimes} times, so nothing was sent.", why(Repeat(Repeat.DAILY, times = n)))
        assertEquals(Repeat(Repeat.DAILY, until = "2026-12-22"), Repeat(Repeat.DAILY, until = "2026-12-22").checked(first))
        assertEquals(Repeat(Repeat.DAILY, times = table.maxTimes), Repeat(Repeat.DAILY, times = table.maxTimes).checked(first))
    }

    @Test
    fun `the subject and words say the first and how it repeats, the time by its place, as later ones may be in the other half of the year`() {
        val p = planned(Repeat(Repeat.WEEKLY, until = "2027-06-29"))
        assertEquals("Invitation: Planning @ Tue 22 Dec 2026 8:00 - 9:00 (Sydney time), every week on Tuesday", InviteRequest.subject(p))
        assertEquals("When: Tue 22 Dec 2026 8:00 - 9:00 (Sydney time)", InviteRequest.words(p)[1])
        assertEquals("Repeats: every week on Tuesday, until Tue 29 Jun 2027", InviteRequest.words(p)[2])
        assertEquals("Repeats: every week on Tuesday, until Tue 29 Jun 2027", InviteRequest.words(p, InviteRequest.Kind.CANCELLED).last())
        assertTrue("(Buenos Aires time)" in InviteRequest.subject(p.copy(zone = ZoneId.of("America/Argentina/Buenos_Aires"))))
        assertTrue("(UTC)" in InviteRequest.subject(p.copy(zone = ZoneId.of("UTC"))))
    }

    @Test
    fun `an RRULE Mail didn't write isn't read as another, nor its meeting as a single one`() {
        val first = LocalDate.of(2026, 12, 22)
        for (rule in listOf("FREQ=WEEKLY;BYDAY=TU,TH", "FREQ=WEEKLY;INTERVAL=2;BYDAY=TU", "FREQ=HOURLY", "FREQ=WEEKLY;BYDAY=WE", "FREQ=DAILY;UNTIL=soon", "")) assertNull(Repeat.read(rule, first, sydney), rule)
        val text = InviteRequest.request(planned(Repeat(Repeat.WEEKLY)), now)
        assertNotNull(Planned.of(text))
        assertNull(Planned.of(text.replace("FREQ=WEEKLY;BYDAY=TU", "FREQ=WEEKLY;INTERVAL=2;BYDAY=TU")))
    }

    /** The offset [text]'s VTIMEZONE alone gives at each of [times] is Java's own. */
    private fun covers(text: String, zone: ZoneId, times: Sequence<LocalDateTime>) {
        val tz = assertNotNull(ICalendar.parse(text.toByteArray())).children("VTIMEZONE").single()
        for (t in times) {
            val want = t.atZone(zone).offset
            assertEquals(want, Invitation.offsetAt(tz, t), "${zone.id} at $t")
        }
    }

    @Test
    fun `its VTIMEZONE gives every one its time - over a change inside it, and to its end where the changes are listed one by one`() {
        val first = LocalDateTime.of(2026, 12, 22, 8, 0)
        // Sydney's clocks go back on 4 April 2027: 8:00 is 21:00 UTC before it, 22:00 after.
        val sydney = InviteRequest.request(planned(Repeat(Repeat.WEEKLY, times = 26)), now)
        val tz = ICalendar.parse(sydney.toByteArray())!!.children("VTIMEZONE").single()
        assertEquals(ZoneOffset.ofHours(11), Invitation.offsetAt(tz, LocalDateTime.of(2027, 3, 30, 8, 0)))
        assertEquals(ZoneOffset.ofHours(10), Invitation.offsetAt(tz, LocalDateTime.of(2027, 4, 6, 8, 0)))
        for (id in listOf("Australia/Sydney", "Europe/London", "America/New_York", "America/Havana", "Africa/Casablanca", "Africa/Cairo", "Asia/Gaza", "Asia/Kolkata")) {
            val zone = ZoneId.of(id)
            val ends = Repeat(Repeat.WEEKLY, until = "2041-12-31")
            covers(InviteRequest.request(planned(ends, zone), now), zone, generateSequence(first) { it.plusWeeks(1) }.takeWhile { it.year < 2042 })
            val forever = InviteRequest.request(planned(Repeat(Repeat.WEEKLY), zone), now)
            assertTrue(forever.length < 40_000, "$id: ${forever.length}")
            covers(forever, zone, generateSequence(first) { it.plusWeeks(1) }.takeWhile { it.year < 2026 + Repeat.MOST_YEARS })
        }
    }

    @Test
    fun `its last year is never before its last meeting's, whatever it repeats by`() {
        val first = LocalDate.of(2026, 12, 22)
        assertEquals(2027, Repeat(Repeat.DAILY, times = 20).lastYear(first))
        assertEquals(2028, Repeat(Repeat.WEEKLY, until = "2028-01-04").lastYear(first))
        assertEquals(2056, Repeat(Repeat.WEEKLY).lastYear(first))
        assertEquals(2056, Repeat(Repeat.YEARLY, times = 999).lastYear(first))
        assertEquals(2056, Repeat(Repeat.WEEKLY, until = "2900-01-01").lastYear(first))
        // Three 31sts from December: January and March.
        assertTrue(Repeat(Repeat.MONTHLY, times = 12).lastYear(LocalDate.of(2026, 12, 31)) >= 2028)
        assertTrue(Repeat(Repeat.YEARLY, times = 3).lastYear(LocalDate.of(2028, 2, 29)) >= 2036)
    }

    @Test
    fun `asked again about when it, its end or its zone changes, not for a zone alone when it doesn't repeat`() {
        val weekly = planned(Repeat(Repeat.WEEKLY))
        assertEquals(weekly.time, planned(Repeat(Repeat.WEEKLY)).time)
        assertTrue(weekly.time != planned(null).time)
        assertTrue(weekly.time != planned(Repeat(Repeat.WEEKLY, times = 4)).time)
        val brisbane = weekly.copy(zone = ZoneId.of("Australia/Brisbane"), start = weekly.start!!.minusHours(1), end = weekly.end!!.minusHours(1))
        assertTrue(weekly.time != brisbane.time)
        assertEquals(planned(null).time, brisbane.copy(repeat = null).time)
        // Written in UTC, and read back so: the same zone still.
        for (id in listOf("Etc/UTC", "GMT", "UTC")) planned(Repeat(Repeat.WEEKLY), ZoneId.of(id)).let { assertEquals(Planned.of(InviteRequest.request(it, now))!!.time, it.time, id) }
    }

    @Test
    fun `a meeting that doesn't repeat is kept in the words an older Mail kept it in, so a try of it is still the same one`() {
        val single = NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "Australia/Sydney")
        assertEquals("""{"summary":"Planning","date":"2026-12-22","start":"08:00","end":"09:00","endDate":null,"allDay":false,"zone":"Australia/Sydney","location":null,"note":null}""", jacksonObjectMapper().writeValueAsString(single))
    }
}
