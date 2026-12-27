package org.liberationdata.mail.models

import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * Model work nobody is waiting for (summaries, picture descriptions, the index's embeddings): one worker, on a
 * low-priority thread, each call sent to Fornax4j at [Priority.BACKGROUND] (but a summary someone asked for: Summaries). [submit] never blocks, so reading mail
 * never waits for it. With no server the job waits at the head of the queue, tried again every [retryMillis] or at
 * [wake] (the server was found), for as long as it takes. A busy server (429, 503, short of memory) has it tried again
 * after [retryMillis], then twice as long each time up to [maxRetryMillis] (30 s, 1 min, 2 min … 10 min), [BUSY_TRIES]
 * tries in all; a call that times out [TIMEOUTS] times, or one still busy after its last try, drops the job, said in
 * the log by its name and role only. Any other failure drops the job, said in the log. [close] stops the worker,
 * cancelling the call under way.
 */
class ModelWork(
    models: Models,
    private val log: (String) -> Unit = {},
    /** Jobs waiting at most; more are dropped (said in the log), as the work is made again by what asked for it. */
    private val capacity: Int = 10_000,
    /** The wait after the first busy answer, and between looks while there is no server. */
    private val retryMillis: Long = 30_000,
    /** The longest wait after a busy answer. */
    private val maxRetryMillis: Long = 600_000,
) : AutoCloseable {
    /** A named piece of work for [role]'s model (null: none named), and how often it has found the server busy. */
    class Job(val name: String, val role: Role?, val dropped: () -> Unit, val run: (Models) -> Unit) {
        internal var busy = 0
        internal var timeouts = 0
    }

    private val background: Models = AtPriority(models, Priority.BACKGROUND)
    private val queue = LinkedBlockingDeque<Job>()
    private val lock = Object()
    @Volatile private var stopping = false
    @Volatile private var woken = false
    private val worker: Thread = Thread.ofPlatform().daemon().name("model-work").priority(Thread.MIN_PRIORITY).unstarted(::loop)

    fun start(): ModelWork = apply { worker.start() }

    /**
     * Queues [job], named [name] (what kind of work: never its content), for [role]'s model; false when stopped or full. Never blocks.
     * [dropped] is called, on the worker, when a job queued is given up: it failed, or its last try found the server busy.
     */
    fun submit(name: String, role: Role? = null, dropped: () -> Unit = {}, job: (Models) -> Unit): Boolean {
        if (stopping) return false
        if (queue.size >= capacity) {
            log("Model work: queue full, $name dropped")
            return false
        }
        return queue.offerLast(Job(name, role, dropped, job))
    }

    /** Jobs waiting, the one under way not counted. */
    val waiting: Int get() = queue.size

    /** Tries a job held back for want of a server now (the server was found). */
    fun wake() = synchronized(lock) {
        woken = true
        lock.notifyAll()
    }

    private fun loop() {
        while (!stopping) {
            val job = try {
                queue.pollFirst(1, TimeUnit.SECONDS) ?: continue
            } catch (_: InterruptedException) {
                break
            }
            try {
                job.run(background)
            } catch (_: InterruptedException) {
                // Stopped mid-call.
                if (!stopping) queue.offerFirst(job)
                break
            } catch (e: ModelsException.NoServer) {
                // Not a try: it waits for a server however long that takes.
                queue.offerFirst(job)
                if (!pause(retryMillis, untilWoken = true)) break
            } catch (e: ModelsException.NeedsUpdate) {
                queue.offerFirst(job)
                if (!pause(retryMillis, untilWoken = true)) break
            } catch (e: ModelsException.Busy) {
                if (e.timedOut) job.timeouts++ else job.busy++
                val dropped = when {
                    job.timeouts >= TIMEOUTS -> "timed out $TIMEOUTS times"
                    job.busy + job.timeouts >= BUSY_TRIES -> "Fornax4j was busy $BUSY_TRIES times"
                    else -> null
                }
                if (dropped != null) {
                    log("Model work: ${job.name}${job.role?.let { " (${it.json})" }.orEmpty()} dropped: $dropped")
                    runCatching(job.dropped)
                } else {
                    queue.offerFirst(job)
                    if (!pause(backoff(retryMillis, maxRetryMillis, job.busy + job.timeouts), untilWoken = false)) break
                }
            } catch (e: Exception) {
                log("Model work: ${job.name} failed: ${(e as? ModelsException)?.message ?: e.javaClass.simpleName}")
                runCatching(job.dropped)
            }
            if (Thread.interrupted() && stopping) break
        }
    }

    /** Waits [millis], or until [close], or [wake] when [untilWoken] (a busy server isn't asked sooner); false when stopping. */
    private fun pause(millis: Long, untilWoken: Boolean): Boolean = synchronized(lock) {
        val until = System.nanoTime() + millis * 1_000_000
        while (!stopping && !(untilWoken && woken)) {
            val left = (until - System.nanoTime()) / 1_000_000
            if (left <= 0) break
            try {
                lock.wait(left)
            } catch (_: InterruptedException) {
                return false
            }
        }
        if (untilWoken) woken = false
        !stopping
    }

    /** Stops the worker: the call under way is cancelled, waiting jobs are dropped. Waits up to [withinMillis] for it. */
    fun close(withinMillis: Long) {
        stopping = true
        worker.interrupt()
        synchronized(lock) { lock.notifyAll() }
        if (worker.isAlive) worker.join(withinMillis)
        queue.clear()
    }

    override fun close() = close(5_000)

    val stopped: Boolean get() = !worker.isAlive

    companion object {
        /** Tries a job gets while the server is busy. */
        const val BUSY_TRIES = 10
        /** Timed-out calls that drop a job. */
        const val TIMEOUTS = 2

        /** The wait after the [tries]th busy answer: [first], doubled each time, at most [max]. */
        fun backoff(first: Long, max: Long, tries: Int): Long =
            if (tries <= 1) minOf(first, max) else minOf(max, first shl minOf(tries - 1, 30)).let { if (it < 0) max else it }
    }
}
