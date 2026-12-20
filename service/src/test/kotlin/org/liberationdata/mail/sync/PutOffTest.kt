package org.liberationdata.mail.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PutOffTest {
    private var now = 1_000L
    private val putOff = PutOff { now }

    @Test
    fun `each failure waits twice as long, an hour at most, and one that works starts afresh`() {
        assertEquals(listOf(1L, 2, 4, 8, 16, 32, 60, 60), List(8) { putOff.failed("a") / 60_000 })
        now += 3_600_000 - 1
        assertTrue(putOff.waits("a"))
        now += 1
        assertFalse(putOff.waits("a"))
        putOff.worked("a")
        assertEquals(0, putOff.size)
        assertEquals(60_000, putOff.failed("a"))
    }

    @Test
    fun `when the server was down, those it failed once are tried at once, and those that keep failing still wait`() {
        val ids = List(PutOff.DOWN) { "m$it" }
        ids.forEach(putOff::failed)
        assertTrue(putOff.down)
        putOff.begin()
        assertFalse(putOff.down)
        assertTrue(ids.all(putOff::waits))
        putOff.worked("other")
        assertTrue(ids.none(putOff::waits))
        // They are what fails, not the server: the rest must get on.
        ids.forEach(putOff::failed)
        putOff.worked("other")
        assertTrue(ids.all(putOff::waits))
    }

    @Test
    fun `one that fails among others that work stays put off`() {
        putOff.failed("a")
        putOff.worked("b")
        assertTrue(putOff.waits("a"))
        assertFalse(putOff.down)
    }
}
