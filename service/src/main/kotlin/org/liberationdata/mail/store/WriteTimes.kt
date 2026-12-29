package org.liberationdata.mail.store

import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.manager.NullPolicy
import org.drivine.manager.PersistenceManager
import org.drivine.query.QuerySpecification
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Who has the store to itself, and for how long (#665): one write goes at a time, so one that takes seconds keeps every
 * other waiting. For the log to name each that held the store, or waited for it, over [SLOW]: the functions it came from,
 * how its time went (reads, writes, transactions begun and committed) and its slowest steps, with their rows. As with
 * [ReadTimes], counts, milliseconds and names from the code: never an address, an id or anything else of the mail.
 */
class WriteTimes(
    private val log: (String) -> Unit,
    private val slowNanos: Long = SLOW * 1_000_000,
    private val clock: () -> Long = System::nanoTime,
    /** How many of a hold's steps are named. */
    private val named: Int = 3,
) {
    private class Step(val name: String, val nanos: Long, val rows: Int) {
        override fun toString() = "$name ${ms(nanos)} ms (${count(rows, "row")})"
    }

    /** Steps of one kind: how many, and their time and rows together. */
    private class Sum(val one: String) {
        var n = 0
        var nanos = 0L
        var rows = 0L
        fun add(took: Long, rows: Int) {
            n++
            nanos += took
            this.rows += rows
        }
        override fun toString() = "${count(n, one)} ${ms(nanos)} ms ($rows rows)"
    }

    /** One thread's hold of the store, from the lock taken to the lock given back. */
    private class Hold {
        val reads = Sum("read")
        val writes = Sum("write")
        var transactions = 0
        var beginning = 0L
        var committing = 0L
        val slowest = ArrayList<Step>()
    }

    /** What was last said of a name: when, the longest it took and held the store in lines close together, and how many slow ones of it since went unsaid. */
    private class Said(val at: Long, val longest: Long, val held: Long, val unsaid: Int)

    private val holding = ThreadLocal<Hold?>()
    private val said = ConcurrentHashMap<String, Said>()

    /** Runs [block] with [lock] held; timed when this thread takes it, and part of the same hold when it has it already. */
    internal fun <T> hold(lock: ReentrantLock, block: () -> T): T {
        if (lock.isHeldByCurrentThread) return block()
        val asked = clock()
        var got = asked
        var done = asked
        var hold: Hold? = null
        lock.lock()
        try {
            try {
                got = clock()
                hold = Hold().also(holding::set)
                return block()
            } finally {
                holding.remove()
                done = clock()
            }
        } finally {
            lock.unlock()
            // Said with the lock given back: the log is a file, on a disk that may be what is slow.
            hold?.takeIf { done - asked >= slowNanos }?.let { runCatching { say(it, got - asked, done - got) } }
        }
    }

    /** Runs [transaction], which runs what it is given in one of the database's own, its beginning and its commit timed. */
    internal fun <T> committing(transaction: (within: (() -> T) -> T) -> T): T {
        val hold = holding.get() ?: return transaction { it() }
        val asked = clock()
        // One that can't begin spends its time on beginning.
        var begun = false
        var ended = asked
        hold.transactions++
        try {
            return transaction { block ->
                begun = true
                hold.beginning += clock() - asked
                try {
                    block()
                } finally {
                    ended = clock()
                }
            }
        } finally {
            val took = clock() - ended
            if (begun) hold.committing += took else hold.beginning += took
        }
    }

    /** [pm], its reads and writes timed when a hold's. */
    internal fun timing(pm: PersistenceManager): PersistenceManager = object : PersistenceManager by pm {
        override fun <T : Any> query(spec: QuerySpecification<T>): List<T> = read { pm.query(spec) }
    }

    private fun <T> read(query: () -> List<T>): List<T> {
        val hold = holding.get() ?: return query()
        val start = clock()
        var rows = 0
        try {
            return query().also { rows = it.size }
        } finally {
            step(hold, hold.reads, clock() - start, rows)
        }
    }

    /** Runs [write], of [rows] rows, timed when a hold's. */
    internal fun <T> write(rows: Int, write: () -> T): T {
        val hold = holding.get() ?: return write()
        val start = clock()
        try {
            return write()
        } finally {
            step(hold, hold.writes, clock() - start, rows)
        }
    }

    private fun step(hold: Hold, sum: Sum, took: Long, rows: Int) {
        sum.add(took, rows)
        if (hold.slowest.size == named && hold.slowest.last().nanos >= took) return
        hold.slowest += Step(CodeNames.ofStep(), took, rows)
        hold.slowest.sortByDescending { it.nanos }
        if (hold.slowest.size > named) hold.slowest.removeLast()
    }

    /**
     * A line for [hold], unless its name had one within [AGAIN]: a pass over a large mailbox on a slow disk would fill the
     * log. Twice as long as any of its lines close together is said at once, or twice as long a hold: one that waited says nothing of who kept others waiting.
     */
    private fun say(hold: Hold, waited: Long, held: Long) {
        val name = CodeNames.ofMail()
        val now = clock()
        val took = waited + held
        var unsaid = 0
        var say = false
        said.compute(name) { _, last ->
            val recent = last?.takeIf { now - it.at < AGAIN }
            say = recent == null || took >= recent.longest * 2 || (held >= slowNanos && held >= recent.held * 2)
            if (say) {
                unsaid = last?.unsaid ?: 0
                Said(now, maxOf(took, recent?.longest ?: 0), maxOf(held, recent?.held ?: 0), 0)
            } else Said(last!!.at, last.longest, last.held, last.unsaid + 1)
        }
        if (say) log(
            "Slow write: $name held the store ${ms(held)} ms, after waiting ${ms(waited)} ms for it; ${hold.reads}, ${hold.writes}, " +
                "${count(hold.transactions, "transaction")} (${ms(hold.beginning)} ms to begin, ${ms(hold.committing)} ms to commit)" +
                (if (hold.slowest.isEmpty()) "" else "; slowest: ${hold.slowest.joinToString("; ")}") +
                if (unsaid == 0) "" else "; $unsaid more slow ones of it since its last line",
        )
    }

    companion object {
        /** From how many milliseconds a write, its wait for the store counted, is logged. */
        const val SLOW = 500L
        private const val AGAIN = 60_000_000_000L

        private fun ms(nanos: Long) = nanos / 1_000_000
        private fun count(n: Int, one: String) = if (n == 1) "1 $one" else "$n ${one}s"
    }
}

/** [gom]'s saves, each timed by [times]. */
internal class TimedSaves(private val gom: StatelessGraphObjectManager, private val times: WriteTimes) {
    fun <T : Any> save(node: T): T = times.write(1) { gom.save(node) }
    fun <T : Any> save(node: T, nullPolicy: NullPolicy): T = times.write(1) { gom.save(node, nullPolicy = nullPolicy) }
    fun <T : Any> saveAll(nodes: Collection<T>): List<T> = times.write(nodes.size) { gom.saveAll(nodes) }
    fun <T : Any> saveAll(nodes: Collection<T>, nullPolicy: NullPolicy): List<T> = times.write(nodes.size) { gom.saveAll(nodes, nullPolicy = nullPolicy) }
}
