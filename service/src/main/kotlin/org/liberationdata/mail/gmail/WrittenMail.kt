package org.liberationdata.mail.gmail

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

/**
 * A message as it goes ([Outgoing.written]): its [headers] (with the empty line after them) and its body, in pieces of
 * text and files. Read as many times as it takes (a try again, the copy in Sent), the same bytes each time; a file is
 * read from the disk a little at a time, never held whole, and checked as it is read against the size and hash recorded
 * when it was attached.
 *
 * One whose file isn't as recorded stops short ([failure]), and so does one past its time: what has been handed over by
 * then isn't a whole message, so no server sends it. Until [whole], a message handed over surely didn't go.
 */
class WrittenMail internal constructor(val headers: ByteArray, private val body: List<Any>) {
    val hasFiles: Boolean = body.any { it is OutgoingFile }

    /** Its size in bytes, known before any file is read. */
    val size: Long = headers.size + body.sumOf { if (it is OutgoingFile) encodedSize(it.size) else (it as ByteArray).size.toLong() }

    /** Whether the last reading came to its end: before that, no server has had the whole of it. */
    @Volatile var whole = false
        private set

    /** Why the last reading stopped short, in words: a file gone or changed, or no time left ([open]'s). */
    @Volatile var failure: IOException? = null
        private set

    private var givenUp = false

    /**
     * Whether it surely didn't go: it wasn't read to its end, and now never is. A client can still be reading, on a
     * thread of its own, as its call fails: once this has said so, that reading gets no last bytes to hand over.
     */
    @Synchronized fun giveUp(): Boolean {
        givenUp = !whole
        return givenUp
    }

    /** The last bytes are about to be handed over. Throws when it has been given up. */
    @Synchronized private fun ending() {
        if (givenUp) throw IOException("given up")
        whole = true
    }

    @Synchronized private fun begin() {
        whole = false
        givenUp = false
        failure = null
    }

    /** All of it at once, for a small one. */
    fun bytes(): ByteArray = open().use { it.readAllBytes() }

    /** Its bytes from the start. Throws [failure] where it stops short; none are read past [until] (System.nanoTime). */
    fun open(until: Long? = null): InputStream = Reader(until)

    private inner class Reader(private val until: Long?) : InputStream() {
        private val left = ArrayDeque<Any>().also { it.add(headers); it.addAll(body) }
        private var file: FileLines? = null
        private var chunk = ByteArray(0)
        private var at = 0

        init {
            begin()
        }

        private fun stop(why: IOException): Nothing {
            failure = why
            throw why
        }

        private fun <T> reading(f: OutgoingFile, block: () -> T): T = try {
            block()
        } catch (_: IOException) {
            stop(NotSentException(f.gone))
        }

        /** Whether there is more: [chunk] then has it, from [at]. */
        private fun more(): Boolean {
            while (at >= chunk.size) {
                if (until != null && System.nanoTime() > until) stop(SendTooSlowException())
                val lines = file
                if (lines != null) {
                    val next = reading(lines.of) { lines.next() }
                    if (next == null) {
                        lines.close()
                        file = null
                    } else take(next)
                    continue
                }
                when (val part = left.removeFirstOrNull() ?: return false) {
                    is OutgoingFile -> file = reading(part) { FileLines(part) }
                    else -> take(part as ByteArray)
                }
            }
            return true
        }

        private fun take(next: ByteArray) {
            chunk = next
            at = 0
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!more()) return -1
            val n = minOf(len, chunk.size - at)
            // Said with its last bytes, not once the end is asked for: they may be all a server waits for.
            if (at + n >= chunk.size && file == null && left.isEmpty()) ending()
            chunk.copyInto(b, off, at, at + n)
            at += n
            return n
        }

        override fun close() {
            file?.close()
            file = null
        }
    }

    /** A file as base64 lines, some at a time. */
    private class FileLines(val of: OutgoingFile) : Closeable {
        private val input = Files.newInputStream(of.path)
        private val hash = MessageDigest.getInstance("SHA-256")
        private var seen = 0L

        /** The next lines; null at the end, when all of it was as recorded. Throws when it isn't. */
        fun next(): ByteArray? {
            val raw = input.readNBytes(LINE_BYTES * 1024)
            seen += raw.size
            hash.update(raw)
            if (seen > of.size) throw IOException("longer than it was")
            if (raw.isNotEmpty()) return LINES.encode(raw) + CRLF
            if (seen != of.size || hash.digest().joinToString("") { "%02x".format(it) } != of.sha256) throw IOException("not as it was")
            return null
        }

        override fun close() = input.close()
    }

    companion object {
        /** A line of base64 is 76 characters, for 57 bytes. */
        private const val LINE_BYTES = 57
        private val CRLF = "\r\n".toByteArray()
        private val LINES = Base64.getMimeEncoder(76, CRLF)

        /** What [bytes] of a file come to in a message: base64's third more, and its line ends. */
        fun encodedSize(bytes: Long): Long {
            val characters = (bytes + 2) / 3 * 4
            return characters + (characters + 75) / 76 * 2
        }

        /** About how much of files fits a message of [bytes], its text and headers aside. */
        fun filesWithin(bytes: Long): Long = maxOf(0, bytes - 64 * 1024) * LINE_BYTES / 78
    }
}
