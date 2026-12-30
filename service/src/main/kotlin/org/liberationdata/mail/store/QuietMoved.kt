package org.liberationdata.mail.store

import com.fasterxml.jackson.annotation.JsonInclude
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
 * and what it is about say whether one keeps it still. [done] once Gmail has taken it.
 */
data class QuietMove(val account: String, val thread: String, val by: String, val did: Map<String, Did> = emptyMap(), val done: Boolean = false)

/**
 * Every [QuietMove] not taken back, through a restart, so that a rule removed can have its mail put back. In a [file] of its
 * own beside the store (null: in memory only, as in tests), which is only added to, a line a change: a rule may move
 * thousands, and the whole isn't written for each. A line cut short is passed over. It is written small again as it is first read.
 */
class QuietMoved(private val file: Path?) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private data class Line(val account: String, val thread: String, val by: String, val did: Did? = null, val done: Boolean? = null, val gone: Boolean? = null)

    private val json = jacksonObjectMapper()
    private var held: LinkedHashMap<Pair<String, String>, QuietMove>? = null

    /** All of them, the oldest first. @throws UncheckedIOException the file can't be read: that isn't none. */
    @Synchronized
    fun all(): List<QuietMove> = moves().values.toList()

    /** Whether Gmail has moved [thread] for [by]. */
    @Synchronized
    fun isDone(thread: String, by: String): Boolean = moves()[thread to by]?.done == true

    /** Notes what is about to be done to a message of [thread] for [by]. Before Gmail is asked, so nothing it does goes unknown. */
    fun note(account: String, thread: String, by: String, did: Did) = add(Line(account, thread, by, did = did))

    fun done(account: String, thread: String, by: String) = add(Line(account, thread, by, done = true))

    /** Taken back, or there is nothing left to take back. */
    fun gone(move: QuietMove) = add(Line(move.account, move.thread, move.by, gone = true))

    @Synchronized
    private fun add(line: Line) {
        val moves = moves()
        if (file != null) onDisk {
            val bytes = (json.writeValueAsString(line) + "\n").toByteArray()
            if (Files.exists(file)) Files.write(file, bytes, StandardOpenOption.APPEND) else OwnerOnly.write(file, bytes)
        }
        moves.take(line)
    }

    private fun LinkedHashMap<Pair<String, String>, QuietMove>.take(line: Line) {
        val key = line.thread to line.by
        if (line.gone == true) {
            remove(key)
            return
        }
        val was = this[key] ?: QuietMove(line.account, line.thread, line.by)
        // Asked again after a failure, what it does to a message joins what it may have done before.
        val did = line.did?.let { d -> was.did[d.message]?.let { b -> d.copy(added = b.added + d.added, removed = b.removed + d.removed) } ?: d }
        this[key] = was.copy(did = if (did == null) was.did else was.did + (did.message to did), done = was.done || line.done == true)
    }

    private fun moves(): LinkedHashMap<Pair<String, String>, QuietMove> = held ?: onDisk {
        val moves = LinkedHashMap<Pair<String, String>, QuietMove>()
        if (file != null && Files.exists(file)) {
            for (l in Files.readString(file).lineSequence()) if (l.isNotBlank()) runCatching { json.readValue<Line>(l) }.onSuccess { moves.take(it) }
            val lines = moves.values.flatMap { m -> m.did.values.map { Line(m.account, m.thread, m.by, did = it) } + if (m.done) listOf(Line(m.account, m.thread, m.by, done = true)) else emptyList() }
            OwnerOnly.write(file, lines.joinToString("") { json.writeValueAsString(it) + "\n" }.toByteArray())
        }
        moves
    }.also { held = it }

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
