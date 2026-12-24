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
    fun `one forgotten starts afresh, and still counts for the outage it failed in`() {
        val ids = List(PutOff.DOWN) { "m$it" }
        ids.forEach(putOff::failed)
        putOff.forget(listOf("m0"))
        assertEquals(ids.drop(1).toSet(), putOff.ids)
        assertFalse(putOff.waits("m0"))
        // The server is back: those it failed are tried at once.
        putOff.worked("other")
        assertTrue(ids.none(putOff::waits))
        putOff.answered()
        assertEquals(60_000, putOff.failed("m0"))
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

    /**
     * Each state a message can be in, by the steps that lead there, and how each event finds it: f it failed, b a round
     * begins, h the server is heard from, w it came, r Get new mail, t a minute and five seconds go by. Then whether it
     * waits, and how many minutes its last failure put it off for.
     */
    @Test
    fun `each state, as each event finds it`() {
        val cases = listOf(
            "" to (false to 0L),
            "f" to (true to 1L),
            "f t" to (false to 1L),
            // Failed, nothing heard since: tried again at once.
            "f b" to (false to 1L),
            // Failed, heard since: waits.
            "f h b" to (true to 1L),
            // Freed and failed again, nothing heard: the same failure, freed again each round.
            "f b f" to (true to 1L),
            "f b f b" to (false to 1L),
            // Freed, the server heard, failed: its own, it waits its time (#277).
            "f b h f" to (true to 2L),
            "f b h f b" to (true to 2L),
            "f b h f b b b" to (true to 2L),
            "f b h f t t b" to (false to 2L),
            "f b h f r" to (false to 2L),
            // After that wait, a failure may be tried again as any other.
            "f b h f t t h f b" to (false to 4L),
            "f b h f t t f b" to (false to 2L),
            // Freed and came: cleared, so the next failure starts afresh.
            "f b w" to (false to 1L),
            "f b h f w f" to (true to 1L),
            "f b h f w f b" to (false to 1L),
            // Never freed, the server heard, failed after its wait: tried again for nothing heard, as before.
            "f h t f" to (true to 2L),
            "f h t f b" to (false to 2L),
        )
        for ((steps, expected) in cases) {
            var now = 1_000L
            val putOff = PutOff { now }
            var last = 0L
            for (step in steps.split(" ").filter { it.isNotEmpty() }) when (step) {
                "f" -> last = putOff.failed("a") / 60_000
                "b" -> putOff.begin()
                "h" -> putOff.answered()
                "w" -> putOff.worked("a")
                "r" -> putOff.retry()
                "t" -> now += 65_000
            }
            assertEquals(expected, putOff.waits("a") to last, "after \"$steps\"")
            if (steps.endsWith("w")) assertEquals(0, putOff.size, "after \"$steps\"")
        }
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
