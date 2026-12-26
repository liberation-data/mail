package org.liberationdata.mail.store

import org.drivine.manager.PersistenceManager
import org.drivine.query.QuerySpecification
import java.util.concurrent.ConcurrentHashMap

/**
 * What the store's reads take, for the log to name a slow one on a mailbox nobody else can look at (#658): an answer of the
 * API that took over [SLOW] with its slowest reads, and a read of the background's own. Counts, milliseconds, and names from
 * the code (the functions of [MailStore] that asked, the indexes SQLite took): never an address, an id, a word asked for or
 * anything else of the mail.
 */
class ReadTimes(private val log: (String) -> Unit, private val slowNanos: Long = SLOW * 1_000_000) {
    /** A read: the functions that asked for it, outermost first; how many rows it gave; the indexes it took, where it was slow. */
    private class Read(val name: String, val nanos: Long, val rows: Int, val by: String?) {
        override fun toString() = "$name ${ms(nanos)} ms (${count(rows, "row")}${by?.let { ", by $it" }.orEmpty()})"
    }

    /** The reads of an answer under way, on its thread: only those that may be named are kept. */
    private class Answer {
        var reads = 0
        var nanos = 0L
        val slowest = ArrayList<Read>()
    }

    private val answering = ThreadLocal<Answer?>()
    /** The background's slow reads named already: each is once a run, or a pass over a large mailbox would fill the log. */
    private val named = ConcurrentHashMap.newKeySet<String>()

    /** Runs [block], which answers [what] (words of the API's own, made only if it is logged), on this thread, and logs it if it was slow. */
    fun <T> answer(what: () -> String, block: () -> T): T {
        val answer = Answer()
        answering.set(answer)
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            answering.remove()
            val took = System.nanoTime() - start
            if (took >= slowNanos) log(
                "Slow answer: ${what()}, ${ms(took)} ms; ${count(answer.reads, "read")} of the store, ${ms(answer.nanos)} ms" +
                    if (answer.slowest.isEmpty()) "" else "; slowest: ${answer.slowest.joinToString("; ")}",
            )
        }
    }

    /** [pm], each of its reads timed. */
    internal fun timing(pm: PersistenceManager): PersistenceManager = object : PersistenceManager by pm {
        override fun <T : Any> query(spec: QuerySpecification<T>): List<T> {
            val start = System.nanoTime()
            val rows = pm.query(spec)
            val took = System.nanoTime() - start
            read(took, rows.size) { indexes(pm, spec) }
            return rows
        }
    }

    private fun read(took: Long, rows: Int, indexes: () -> String?) {
        val slow = took >= slowNanos
        val answer = answering.get()
        if (answer == null) {
            if (!slow) return
            val name = asked()
            if (named.add(name)) log("Slow read in the background: ${Read(name, took, rows, indexes())}")
            return
        }
        answer.reads++
        answer.nanos += took
        if (answer.slowest.size == NAMED && answer.slowest.last().nanos >= took) return
        answer.slowest += Read(asked(), took, rows, if (slow) indexes() else null)
        answer.slowest.sortByDescending { it.nanos }
        if (answer.slowest.size > NAMED) answer.slowest.removeLast()
    }

    /** The functions of this package that are asking, as `filesBySpan > filesInSpans > rows`. */
    private fun asked(): String = StackWalker.getInstance().walk { frames ->
        frames.filter { it.className.startsWith("$PACKAGE.") && !it.className.startsWith("$PACKAGE.ReadTimes") }
            // A lambda's or a sequence's own function goes by the one it is written in.
            .map { it.methodName.substringBefore('$').substringBefore('-') }
            .filter { it.isNotEmpty() && it !in UNNAMED }
            .limit(4).toList()
    }.asReversed().distinct().joinToString(" > ").ifEmpty { "unnamed" }

    /** The indexes SQLite takes for [spec], by Drivine's names for them; `every row of` one it goes through whole, and `every row` for a table read whole. */
    private fun indexes(pm: PersistenceManager, spec: QuerySpecification<*>): String? = runCatching {
        val lines = pm.plan(spec).lines
        // A subquery's rows are scanned too (a count's own `SCAN p2`): what they were found by is on its lines.
        val subqueries = lines.mapNotNull { SUBQUERY.find(it)?.groupValues?.get(1) }.toSet()
        lines.mapNotNull { line ->
            val index = INDEX.find(line)?.groupValues?.get(1)
            if (index != null) if (line.trimStart().startsWith("SCAN ")) "every row of $index" else index
            else "every row".takeIf { WHOLE.find(line)?.let { it.groupValues[1] !in subqueries } == true }
        }.distinct().joinToString(", ").ifEmpty { null }
    }.getOrNull()

    companion object {
        /** From how many milliseconds an answer, or a read of the background's, is logged. */
        const val SLOW = 500L
        /** How many of a slow answer's reads are named. */
        private const val NAMED = 3
        private const val PACKAGE = "org.liberationdata.mail.store"
        private val UNNAMED = setOf("access", "invoke", "invokeSuspend", "hasNext", "next", "accept", "apply")
        private val INDEX = Regex("""USING (?:COVERING )?INDEX drivine_(?:ix|uq)\d*_(\w+?)_[0-9a-f]+\b""")
        private val WHOLE = Regex("""^\s*SCAN (\w+)(?: LEFT-JOIN)?$""")
        private val SUBQUERY = Regex("""^\s*(?:CO-ROUTINE|MATERIALIZE) (\w+)$""")

        private fun ms(nanos: Long) = nanos / 1_000_000
        private fun count(n: Int, one: String) = if (n == 1) "1 $one" else "$n ${one}s"
    }
}
