package org.liberationdata.mail.accounts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class RunTimeTest {
    @Test
    fun `each time is later than those before, and what comes after now is later than it`() {
        val clock = RunClock(started = 5, run = "r")
        assertEquals(RunTime(5, "r", 0), clock.start)
        assertEquals(clock.start, clock.now())
        assertEquals(listOf(1L, 2L), listOf(clock.next().n, clock.next().n))
        assertEquals(RunTime(5, "r", 2), clock.now())
        assertEquals(RunTime(5, "r", 3), clock.next())
    }

    @Test
    fun `two runs are told apart, started at once too`() = assertNotEquals(RunClock(started = 5).start.run, RunClock(started = 5).start.run)
}
