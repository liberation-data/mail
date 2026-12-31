package org.liberationdata.mail.store

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.Did
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * What a rule over Quiet had Mail change in Gmail for one conversation (#428): [did] to each message, by its id, for the
 * message [by], the one that would have put it in Quiet. Whose rule it was isn't kept: rules change, so who [by] is from
 * and what it is about say whether one keeps it still. [done] once Gmail has taken it. A message is noted in one of them at
 * most, the last that changed it: found in a category of Quiet again, what was noted before is no longer how to put it back.
 */
data class QuietMove(val account: String, val thread: String, val by: String, val did: Map<String, Did> = emptyMap(), val done: Boolean = false)

/**
 * Every [QuietMove] not taken back, through a restart, so that a rule removed can have its mail put back. In a [file] of its
 * own beside the store (null: in memory only, as in tests), which is only added to, a line a change: a rule may move
 * thousands, and the whole isn't written for each. A line cut short or damaged is passed over. It is written small again as it is first read.
 */
class QuietMoved(private val file: Path?) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private data class Line(val account: String, val thread: String, val by: String, val did: Did? = null, val done: Boolean? = null, val gone: Boolean? = null)

    // What a later Mail adds is passed over, not the line with it.
    private val json = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    /** By the message each is for, whose thread may be split or joined here since. */
    private var held: LinkedHashMap<String, QuietMove>? = null
    /** Which of them each message noted is in. */
    private val heldBy = HashMap<String, String>()

    /** All of them, the oldest first. @throws UncheckedIOException the file can't be read: that isn't none. */
    @Synchronized
    fun all(): List<QuietMove> = moves().values.toList()

    /** What was done for the message [by], as noted now; null for nothing. */
    @Synchronized
    fun of(by: String): QuietMove? = moves()[by]

    /** Whether Gmail has moved a conversation for [by]. */
    fun isDone(by: String): Boolean = of(by)?.done == true

    /** Whether [message] is noted as changed, so that no category in Gmail now doesn't mean that it had none. */
    @Synchronized
    fun has(message: String): Boolean = moves().let { message in heldBy }

    /** Notes what is about to be done to a message of [thread] for [by]. Before Gmail is asked, so nothing it does goes unknown. */
    fun note(account: String, thread: String, by: String, did: Did) = add(Line(account, thread, by, did = did))

    fun done(account: String, thread: String, by: String) = add(Line(account, thread, by, done = true))

    /** [move] is about to be taken back, which may fail halfway: it is no longer done, so that a rule made meanwhile has it moved again. */
    fun undoing(move: QuietMove) {
        if (move.done) add(Line(move.account, move.thread, move.by, done = false))
    }

    /** Taken back, or there is nothing left to take back. */
    fun gone(move: QuietMove) = add(Line(move.account, move.thread, move.by, gone = true))

    /** Only the notes of [accounts] stay: those of one signed out of go, in the file too, and with them what a rule removed later could put back. */
    @Synchronized
    fun keepOnly(accounts: Set<String>) {
        val moves = moves()
        val kept = moves.filterValues { it.account in accounts }
        if (kept.size == moves.size) return
        // Written first: gone from memory alone, they would be back at the next start.
        if (file != null) onDisk { write(kept) }
        moves.keys.retainAll(kept.keys)
        heldBy.values.retainAll(kept.keys)
    }

    @Synchronized
    private fun add(line: Line) {
        val moves = moves()
        if (file != null) onDisk {
            // From a new line, as one before may have been cut short: by a full disk, say.
            val bytes = ("\n" + json.writeValueAsString(line) + "\n").toByteArray()
            if (Files.exists(file)) Files.write(file, bytes, StandardOpenOption.APPEND) else OwnerOnly.write(file, bytes)
        }
        moves.take(line)
    }

    private fun LinkedHashMap<String, QuietMove>.take(line: Line) {
        val key = line.by
        if (line.gone == true) {
            remove(key)?.did?.keys?.forEach { heldBy -= it }
            return
        }
        line.did?.let { d ->
            val before = heldBy.put(d.message, key)
            if (before != null && before != key) this[before] = getValue(before).let { it.copy(did = it.did - d.message) }
        }
        val was = this[key] ?: QuietMove(line.account, line.thread, line.by)
        // Asked again after a failure, the last says how a message was: had the one before been made, it would have nothing
        // to change, unless the message was filed otherwise since.
        this[key] = was.copy(did = line.did?.let { was.did + (it.message to it) } ?: was.did, done = line.done ?: was.done)
    }

    private fun moves(): LinkedHashMap<String, QuietMove> = held ?: onDisk {
        val moves = LinkedHashMap<String, QuietMove>()
        heldBy.clear()
        if (file != null && Files.exists(file)) {
            for (l in String(Files.readAllBytes(file), Charsets.UTF_8).lineSequence()) if (l.isNotBlank()) runCatching { json.readValue<Line>(l) }.onSuccess { moves.take(it) }
            try {
                write(moves)
            } catch (_: IOException) {
                // The disk is full, say: it stays as long as it was, and says the same.
            }
        }
        moves
    }.also { held = it }

    private fun write(moves: Map<String, QuietMove>) {
        val lines = moves.values.flatMap { m -> m.did.values.map { Line(m.account, m.thread, m.by, did = it) } + if (m.done) listOf(Line(m.account, m.thread, m.by, done = true)) else emptyList() }
        OwnerOnly.write(file!!, lines.joinToString("") { json.writeValueAsString(it) + "\n" }.toByteArray())
    }

    private fun <R> onDisk(work: () -> R): R = try {
        work()
    } catch (e: IOException) {
        throw UncheckedIOException(e)
    }

    companion object {
        /** The file's name, beside the store. */
        const val FILE = "quiet-moved.jsonl"
    }
}
