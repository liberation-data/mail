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
        assertEquals(listOf(1L, 2, 4, 8, 16, 32, 60, 60), List(8) { putOff.answered(); putOff.failed("a") / 60_000 })
        putOff.answered()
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

    @Test
    fun `an outage, however long, counts once, and what it failed is tried each round and at once when it is over`() {
        repeat(200) {
            putOff.begin()
            assertFalse(putOff.waits("a"), "round $it")
            assertEquals(60_000, putOff.failed("a"))
            assertTrue(putOff.waits("a"))
            now += 65_000
        }
        putOff.answered()
        assertFalse(putOff.waits("a"))
        // Its server answering all the while for everything but mail: told by the mail, once that comes.
        val ids = List(PutOff.DOWN) { "m$it" }
        repeat(9) { ids.forEach(putOff::failed); putOff.answered() }
        assertTrue(ids.all(putOff::waits))
        putOff.worked("other")
        assertTrue(ids.none(putOff::waits))
    }

    @Test
    fun `one tried again for nothing heard, that fails once more after the server answered, waits`() {
        putOff.failed("a")
        now += 65_000
        // Nothing heard since: tried again.
        putOff.begin()
        assertFalse(putOff.waits("a"))
        // The sync answers in that round, just before it is asked for: what it fails now is its own.
        putOff.answered()
        assertEquals(120_000, putOff.failed("a"))
        now += 65_000
        putOff.begin()
        assertTrue(putOff.waits("a"))
        now += 55_000
        assertFalse(putOff.waits("a"))
        // A failure after its wait may be tried again as any other.
        putOff.answered()
        assertEquals(240_000, putOff.failed("a"))
        now += 65_000
        putOff.begin()
        assertFalse(putOff.waits("a"))
    }

    @Test
    fun `while nothing works, those that failed longest ago go first after those that haven't, and Get new mail tries all at once`() {
        listOf("a", "b", "c").forEach(putOff::failed)
        putOff.begin()
        putOff.failed("a")
        assertEquals(listOf("x", "b", "c", "a"), listOf("a", "b", "c", "x").sortedBy(putOff::order))
        putOff.answered()
        assertTrue(putOff.waits("a"))
        putOff.retry()
        assertFalse(putOff.waits("a"))
    }

    @Test
    fun `a clock put right, from far ahead, keeps none waiting until that time comes again`() {
        now = 400 * 86_400_000L
        putOff.failed("a")
        putOff.answered()
        now -= 399 * 86_400_000L
        assertFalse(putOff.waits("a"))
    }
}
