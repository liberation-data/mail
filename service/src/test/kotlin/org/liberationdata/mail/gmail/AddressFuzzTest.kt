package org.liberationdata.mail.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The standing differential check (#776): the service reads each field address-fuzz.json makes as address-fuzz-expected.json
 * says, and Compose's addressFuzz.test.ts holds its own reading to the same file, so a change to either rule that the
 * other doesn't follow fails one of them. Writes nothing: `./gradlew regenerateAddressFuzz` does (AddressFuzz.kt).
 */
class AddressFuzzTest {
    private val expected: AddressFuzz.Expected = jacksonObjectMapper().readValue(javaClass.getResource("/address-fuzz-expected.json")!!)

    @Test
    fun `the service makes the same fields Compose makes, and reads each as the expectations say (#776)`() {
        val inputs = AddressFuzz.inputs()
        assertEquals(AddressFuzz.spec.count, inputs.size)
        assertEquals(expected.inputs, AddressFuzz.inputsHash(inputs), "the fields made differ from those the expectations were written for: regenerate them")
        assertEquals(inputs.size, expected.cases.size)
        val wrong = inputs.indices.filter { AddressFuzz.hash(AddressFuzz.outcome(inputs[it])) != expected.cases[it] }
        if (wrong.isNotEmpty()) {
            val i = wrong.first()
            fail("${wrong.size} of ${inputs.size} fields read otherwise than expected; the first, #$i: ${AddressFuzz.shown(inputs[i])} reads ${AddressFuzz.shown(AddressFuzz.outcome(inputs[i]))}, not the one hashed ${expected.cases[i]}")
        }
    }

    /*
     * The code point check leaves out what the expectations list as unassigned: so the list must be this JVM's. Written on
     * an older one, every letter Unicode has since assigned would be left out unnoticed; on a newer one, the check would
     * fail with no word of why. Either way: regenerate on the JDK CI runs (docs/ARCHITECTURE.md, #776).
     */
    @Test
    fun `the expectations were written on this JVM's Unicode, so the code points left out are the ones it hasn't assigned (#776)`() {
        val here = AddressFuzz.unassigned()
        if (here == expected.unassigned) return
        val i = (0..maxOf(here.size, expected.unassigned.size)).first { here.getOrNull(it) != expected.unassigned.getOrNull(it) }
        fail(
            "address-fuzz-expected.json was written on a JVM whose Unicode isn't this one's (Java ${System.getProperty("java.version")}): " +
                "the first unassigned range to differ is ${here.getOrNull(i) ?: "none"} here, ${expected.unassigned.getOrNull(i) ?: "none"} there. " +
                "Regenerate it on the JDK CI runs: ./gradlew regenerateAddressFuzz",
        )
    }

    @Test
    fun `each code point, at an address's start and inside it, is read as the expectations say - Unicode's classes alike on both sides (#776)`() {
        val hashes = AddressFuzz.codePointHashes(expected.assigned)
        assertEquals(expected.codePoints.size, hashes.size)
        val i = hashes.indices.firstOrNull { hashes[it] != expected.codePoints[it] } ?: return
        val from = i * AddressFuzz.BLOCK
        fail("U+%04X to U+%04X read otherwise than expected; read as an address there: %s".format(from, from + AddressFuzz.BLOCK - 1, AddressFuzz.readAsAddress(from)))
    }

    @Test
    fun `the fields made hold every kind - addresses, entries that are not, and one address as written`() {
        val outcomes = AddressFuzz.inputs().map(AddressFuzz::outcome)
        assertTrue(outcomes.count { it.startsWith("ok") && !it.startsWith("ok|") } > 500, "addresses")
        assertTrue(outcomes.count { it.startsWith("bad") } > 500, "not addresses")
        assertTrue(outcomes.count { it.endsWith("|w") } > 50, "one address as written")
    }
}
