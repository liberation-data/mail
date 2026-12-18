package org.liberationdata.mail.gmail

/*
 * Plain text sent as `format=flowed` (RFC 3676), as Thunderbird, Apple Mail and many phones send it: the writer's
 * paragraphs cut into lines of under 80 characters, each cut marked by a space at the end of the line. Read back,
 * the cut lines are joined again, so a paragraph wraps to the reader's window instead of breaking where the sender's
 * program broke it. A line that doesn't end in a space ends where the writer ended it.
 *
 *  - Quotes: a flowed line starts with its quote marks, ">" for each level and no spaces between them. Lines join only
 *    within the same level, and come out as ">> text", the way the reader parses quotes.
 *  - A space after the quote marks (or at the start of an unquoted line) is "stuffing", put there so a line starting
 *    with ">" or "From " stays text: it is taken off.
 *  - `delsp=yes`: the space marking a cut is not the writer's (a language without spaces between words); it goes too.
 *  - The signature separator "-- " is never a cut and, like an empty or all-space line, never joins a cut line above it.
 */
object Flowed {

    fun decode(text: String, delSp: Boolean): String {
        val out = mutableListOf<String>()
        var depth = -1
        val para = StringBuilder()
        var open = false
        fun flush() {
            if (depth < 0) return
            val body = para.toString()
            out += if (depth == 0) body else ">".repeat(depth) + (if (body.isEmpty()) "" else " $body")
            para.clear()
            open = false
            depth = -1
        }
        for (raw in text.split("\r\n", "\n")) {
            val level = raw.takeWhile { it == '>' }.length
            var line = raw.substring(level)
            if (line.startsWith(' ')) line = line.substring(1)
            // An empty or all-space line is a paragraph break, even after a cut (text labelled flowed that has a
            // space at the end of every line, as some programs send, keeps its paragraphs).
            val blank = line.isBlank()
            if (blank) line = ""
            val signature = line == "-- "
            // A different level ends a paragraph even if its last line was cut: RFC 3676 4.5. So does a signature.
            if (open && (level != depth || blank || signature)) flush()
            val cut = !signature && !blank && line.endsWith(' ')
            if (cut && delSp) line = line.dropLast(1)
            if (!open) {
                flush()
                depth = level
            }
            para.append(line)
            open = cut
            if (!cut) flush()
        }
        flush()
        return out.joinToString("\n")
    }

    /** Whether a text/plain part's Content-Type says it is flowed, and with delsp: (flowed, delSp). */
    fun of(contentType: String?): Pair<Boolean, Boolean> {
        val flowed = Mime.param(contentType, "format")?.trim()?.equals("flowed", ignoreCase = true) == true
        return flowed to (flowed && Mime.param(contentType, "delsp")?.trim()?.equals("yes", ignoreCase = true) == true)
    }
}
