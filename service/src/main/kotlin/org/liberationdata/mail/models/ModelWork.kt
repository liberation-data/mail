package org.liberationdata.mail.models

import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * Model work nobody is waiting for (summaries, picture descriptions, the index's embeddings): one worker, on a
 * low-priority thread, each call sent to Fornax4j at [Priority.BACKGROUND]. [submit] never blocks, so reading mail
 * never waits for it. With no server, or a busy one, the job waits at the head of the queue and is tried again after
 * [retryMillis] (or at [wake], when the server is found); any other failure drops the job, said in the log. [close]
 * stops the worker, cancelling the call under way.
 */
class ModelWork(
    models: Models,
    private val log: (String) -> Unit = {},
    /** Jobs waiting at most; more are dropped (said in the log), as the work is made again by what asked for it. */
    private val capacity: Int = 10_000,
    private val retryMillis: Long = 30_000,
) : AutoCloseable {
    /** A named piece of work. */
    class Job(val name: String, val run: (Models) -> Unit)

    private val background: Models = AtPriority(models, Priority.BACKGROUND)
    private val queue = LinkedBlockingDeque<Job>()
    private val lock = Object()
    @Volatile private var stopping = false
    @Volatile private var woken = false
    private val worker: Thread = Thread.ofPlatform().daemon().name("model-work").priority(Thread.MIN_PRIORITY).unstarted(::loop)

    fun start(): ModelWork = apply { worker.start() }

    /** Queues [job]; false when stopped or full. Never blocks. */
    fun submit(name: String, job: (Models) -> Unit): Boolean {
        if (stopping) return false
        if (queue.size >= capacity) {
            log("Model work: queue full, $name dropped")
            return false
        }
        return queue.offerLast(Job(name, job))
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
                queue.offerFirst(job)
                if (!pause()) break
            } catch (e: ModelsException.NeedsUpdate) {
                queue.offerFirst(job)
                if (!pause()) break
            } catch (e: ModelsException.Busy) {
                queue.offerFirst(job)
                if (!pause()) break
            } catch (e: Exception) {
                log("Model work: ${job.name} failed: ${e.message ?: e.javaClass.simpleName}")
            }
            if (Thread.interrupted() && stopping) break
        }
    }

    /** Waits [retryMillis], or until [wake] or [close]; false when stopping. */
    private fun pause(): Boolean = synchronized(lock) {
        if (stopping) return false
        if (!woken) {
            try {
                lock.wait(retryMillis)
            } catch (_: InterruptedException) {
                return false
            }
        }
        woken = false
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
}
