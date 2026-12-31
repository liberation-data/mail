package org.liberationdata.mail.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.nio.file.Files
import java.nio.file.Path

/*
 * The standing differential check of a To, Cc or Bcc field (#776), the service's half: the fields address-fuzz.json
 * makes, what Addresses reads of each, and its hash. Compose has the other half (src/addressFuzz.ts): the same
 * generator, step for step, so both make the same fields, a UTF-16 code unit for a code unit; both compare what they
 * read with address-fuzz-expected.json, which [main] writes from this side (docs/ARCHITECTURE.md, #776).
 */
object AddressFuzz {
    data class Spec(
        val about: String, val seed: Int, val count: Int,
        val local: List<String>, val domain: List<String>, val tld: List<String>, val names: List<String>,
        val schemes: List<String>, val queries: List<String>, val wrappers: List<List<String>>,
        val separators: List<String>, val tricky: List<String>,
    )

    data class Expected(val about: String, val inputs: String, val cases: List<String>)

    val spec: Spec by lazy { jacksonObjectMapper().readValue(javaClass.getResource("/address-fuzz.json")!!) }

    /** mulberry32: the same 32 bits a call as Compose's, from the same seed. */
    private class Random(seed: Int) {
        private var a = seed
        fun next(): Int {
            a += 0x6D2B79F5
            var t = (a xor (a ushr 15)) * (1 or a)
            t = (t + (t xor (t ushr 7)) * (61 or t)) xor t
            return t xor (t ushr 14)
        }
        fun below(n: Int): Int = ((next().toLong() and 0xFFFFFFFFL) % n).toInt()
        fun <T> pick(list: List<T>): T = list[below(list.size)]
    }

    /** The fields to read: a quarter of them pieces strung together, the rest entries as they are written, then pieces put in anywhere. */
    fun inputs(s: Spec = spec): List<String> {
        val r = Random(s.seed)
        fun address(): String {
            val local = (0..r.below(3)).joinToString("") { r.pick(s.local) }
            val domain = (0..r.below(2)).joinToString(".") { r.pick(s.domain) }
            return "$local@$domain.${r.pick(s.tld)}"
        }
        fun entry(): String {
            val a = address()
            val e = when (r.below(6)) {
                0 -> a
                1 -> r.pick(s.names) + " <" + a + ">"
                2 -> "<$a>"
                3 -> a + " (" + r.pick(s.names) + ")"
                4 -> r.pick(s.schemes) + a + (if (r.below(2) == 0) "" else r.pick(s.queries))
                else -> "\"" + r.pick(s.names) + "\" <" + a + ">"
            }
            val w = r.pick(s.wrappers)
            return w[0] + e + w[1]
        }
        return List(s.count) {
            if (r.below(4) == 0) {
                (0..r.below(12)).joinToString("") { r.pick(s.tricky) }
            } else {
                val field = StringBuilder()
                repeat(1 + r.below(3)) { j ->
                    if (j > 0) field.append(r.pick(s.separators))
                    field.append(entry())
                }
                repeat(r.below(4)) { field.insert(r.below(field.length + 1), r.pick(s.tricky)) }
                field.toString()
            }
        }
    }

    /** [s] with its length first, so a list of them reads one way only. */
    private fun counted(s: String): String = "${s.length}:$s"

    /** What the service reads of [field]: who it goes to, or the first entry that isn't an address; and whether it is one address as written. */
    fun outcome(field: String): String {
        val read = try {
            "ok" + Addresses.parse(field).joinToString("") { counted(it.email) }
        } catch (e: IllegalArgumentException) {
            "bad" + counted(e.message!!.removePrefix("not an email address: "))
        }
        return read + "|" + (if (Addresses.written(field)) "w" else "-")
    }

    /** FNV-1a, 32 bits, over [s]'s UTF-16 code units, as eight hex digits: Compose's too. */
    fun hash(s: String): String {
        var h = 0x811C9DC5.toInt()
        for (c in s) h = (h xor c.code) * 0x01000193
        return "%08x".format(h)
    }

    /** One hash of every field made, so each side knows it made the same ones. */
    fun inputsHash(inputs: List<String>): String = hash(inputs.joinToString("") { counted(it) })

    /** [s] as a JSON string's text: what isn't printable ASCII as \u escapes, so a mismatch shows every code unit. */
    fun shown(s: String): String = buildString {
        append('"')
        for (c in s) if (c in ' '..'~' && c != '"' && c != '\\') append(c) else append("\\u%04x".format(c.code))
        append('"')
    }
}

/**
 * Writes address-fuzz-expected.json from what the service reads now: `./gradlew regenerateAddressFuzz`, run after a
 * change to the rule (in both Addresses and src/addresses.ts) or to address-fuzz.json, and committed with it.
 */
fun main(args: Array<String>) {
    val out = Path.of(args.single())
    val inputs = AddressFuzz.inputs()
    val hashes = inputs.map { AddressFuzz.hash(AddressFuzz.outcome(it)) }
    val about = "Generated by ./gradlew regenerateAddressFuzz (AddressFuzz.kt) from address-fuzz.json: the hash of what the service reads of each field it makes, in order. inputs: the hash of the fields themselves."
    val json = buildString {
        append("{\n  \"about\": ").append(AddressFuzz.shown(about)).append(",\n")
        append("  \"inputs\": \"").append(AddressFuzz.inputsHash(inputs)).append("\",\n")
        append("  \"cases\": [\n")
        append(hashes.chunked(12).joinToString(",\n") { line -> "    " + line.joinToString(", ") { "\"$it\"" } })
        append("\n  ]\n}\n")
    }
    Files.writeString(out, json)
    println("${hashes.size} cases written to $out")
}
