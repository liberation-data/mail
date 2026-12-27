package org.liberationdata.mail.store

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.file.Files
import java.nio.file.Path

/**
 * Has Linux write out what was written to a file, and waits for that, while others go on writing to it (sync_file_range).
 * To be done before the file is put on the disk itself (fsync): some file systems (btrfs) let nobody write to a file for
 * as long as that takes, seconds for a few megabytes on a slow or busy disk, and after this it has little left to do
 * (#665). By itself this makes nothing safe from a power cut. Elsewhere than on Linux, or where it fails, it does nothing.
 */
internal object WriteOut {
    private const val WRITE_ONLY = 1
    /** O_CLOEXEC, on every processor Mail runs on. */
    private const val CLOSE_ON_EXEC = 0x80000
    /** Wait for what is being written, write the rest, and wait for that. */
    private const val ALL = 1 or 2 or 4

    private val calls = if ("linux" !in System.getProperty("os.name").lowercase()) null else runCatching {
        val linker = Linker.nativeLinker()
        fun call(name: String) = linker.defaultLookup().find(name).get()
        Triple(
            linker.downcallHandle(call("open"), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.firstVariadicArg(2)),
            linker.downcallHandle(call("sync_file_range"), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT)),
            linker.downcallHandle(call("close"), FunctionDescriptor.of(JAVA_INT, JAVA_INT)),
        )
    }.getOrNull()

    /**
     * The first [bytes] of [file], or all of it: whether that was done. A page being written out keeps whoever writes to
     * it waiting, so for a file being added to, all but its end. Never SQLite's store or its `-shm`: its locks are on those,
     * and would be lost as one of them was closed here ([opened] is for the store). Its log (`-wal`) has none.
     */
    fun of(file: Path, bytes: Long = 0): Boolean = runCatching {
        val (open, range, close) = calls ?: return false
        val fd = Arena.ofConfined().use { open.invokeWithArguments(it.allocateFrom(file.toString()), WRITE_ONLY or CLOSE_ON_EXEC) as Int }
        if (fd < 0) return false
        try {
            range.invokeWithArguments(fd, 0L, bytes, ALL) as Int == 0
        } finally {
            close.invokeWithArguments(fd)
        }
    }.getOrDefault(false)

    /**
     * All of [file], which this process has open, by the descriptor it has: whether that was done. None is opened or
     * closed, so it is safe for SQLite's store, whose locks stay as they are.
     */
    fun opened(file: Path): Boolean = runCatching {
        val (_, range, _) = calls ?: return false
        val real = file.toRealPath()
        val fd = Files.list(Path.of("/proc/self/fd")).use { it.toList() }
            .firstOrNull { runCatching { Files.readSymbolicLink(it) == real }.getOrDefault(false) } ?: return false
        range.invokeWithArguments(fd.fileName.toString().toInt(), 0L, 0L, ALL) as Int == 0
    }.getOrDefault(false)
}
