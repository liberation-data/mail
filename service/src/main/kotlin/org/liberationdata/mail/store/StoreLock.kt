package org.liberationdata.mail.store

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.time.Duration

/**
 * One service at a time on a store (#642): a lock on a file of its own beside the database (`mail.db.lock`), held until the
 * process ends, however it ends: the system lets go of it then. The file stays, and says nothing by being there.
 *
 * Never on the database's own files: SQLite's locks are on those, and closing any descriptor of theirs drops them (#297).
 * This lock goes the same way on Linux and macOS: nothing else in the service may open its file ([FileSweep] leaves it shut),
 * and a process that has it doesn't [take] it again.
 */
class StoreLock private constructor(private val channel: FileChannel) : AutoCloseable {
    override fun close() = channel.close()

    companion object {
        /** As long as a service told to stop is given to save its drafts and go (stopChild in electron/service.cjs), and over: Mail opened again at once waits for it. */
        val PATIENCE: Duration = Duration.ofSeconds(10)

        /**
         * The lock on [db]'s store, waited for [patience] at most. Throws [StoreInUseException] when another service has it still.
         * Null, said in the [log], where the file system has no locks (some network folders): Mail works there as it did without.
         */
        fun take(db: Path, log: (String) -> Unit, patience: Duration = PATIENCE): StoreLock? {
            val until = System.nanoTime() + patience.toNanos()
            val channel = try {
                FileChannel.open(fileFor(db), CREATE, WRITE)
            } catch (e: IOException) {
                log("No lock on the store (${e.javaClass.simpleName}): nothing keeps a second Mail service off it")
                return null
            }
            try {
                while (true) {
                    if (tryLock(channel)) return StoreLock(channel)
                    if (System.nanoTime() >= until) break
                    Thread.sleep(100)
                }
            } catch (e: IOException) {
                channel.close()
                log("No lock on the store (${e.javaClass.simpleName}): nothing keeps a second Mail service off it")
                return null
            }
            channel.close()
            throw StoreInUseException()
        }

        private fun tryLock(channel: FileChannel): Boolean = try {
            channel.tryLock() != null
        } catch (_: OverlappingFileLockException) {
            // This very process has it.
            false
        }

        /** Beside the database itself, by whatever link it was named. */
        internal fun fileFor(db: Path): Path {
            val real = runCatching { db.toRealPath() }.getOrElse { db.toAbsolutePath().parent.toRealPath().resolve(db.fileName) }
            return real.resolveSibling("${real.fileName}.lock")
        }
    }
}

/** Another service has the store. */
class StoreInUseException : IllegalStateException("Another Mail service is already running on this mail. Quit the other Mail, then try again.")
