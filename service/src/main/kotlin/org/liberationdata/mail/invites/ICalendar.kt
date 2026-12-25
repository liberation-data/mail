package org.liberationdata.mail.invites

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/*
 * iCalendar (RFC 5545) read as far as an invitation needs: content lines unfolded, each split into its name, its
 * parameters and its value, and the BEGIN/END blocks into components. Nothing is checked beyond that here; what an
 * invitation must hold is [Invitation]'s to decide. Mail's own reader, not a library: this is all it needs, and every
 * line is kept as it came ([Prop.line]), so a reply can repeat the ones it must.
 */

/** One content line: `NAME;PARAM=value:value`, the name and parameter names upper case, quotes taken off parameter values. */
data class Prop(val name: String, val params: Map<String, String>, val value: String, val line: String) {
    fun param(name: String): String? = params[name.uppercase(Locale.ROOT)]
}

/** A `BEGIN:X` … `END:X` block: its own lines, and the blocks inside it. */
class Component(val name: String, val props: List<Prop>, val children: List<Component>) {
    fun first(name: String): Prop? = props.firstOrNull { it.name == name }
    fun all(name: String): List<Prop> = props.filter { it.name == name }
    fun children(name: String): List<Component> = children.filter { it.name == name }

    /** A VTIMEZONE's rules, read once however many times are read by them ([Invitation.offsetAt]); null for none Mail reads. */
    internal val observances: List<Invitation.Companion.Observance>? by lazy { Invitation.observancesOf(this) }

    /** The lines of this block as they came, BEGIN and END included, the blocks inside it in their places. */
    fun lines(): List<String> = buildList {
        add("BEGIN:$name")
        props.forEach { add(it.line) }
        children.forEach { addAll(it.lines()) }
        add("END:$name")
    }
}

object ICalendar {
    /** Every control character but the tab, which RFC 5545 allows in a value. */
    private val CONTROL = Regex("[\\u0000-\\u0008\\u000a-\\u001f\\u007f]")

    /** The most of a calendar part read: an invitation is a few KB; more is not one. */
    const val MOST_BYTES = 1_000_000

    /** The VCALENDAR in [bytes] (UTF-8, as RFC 5545 has it), or null when it isn't one. */
    fun parse(bytes: ByteArray): Component? {
        if (bytes.size > MOST_BYTES) return null
        val lines = unfold(bytes)
        // A stack of blocks being read: name, lines, children.
        class Open(val name: String) {
            val props = mutableListOf<Prop>()
            val children = mutableListOf<Component>()
        }
        val stack = ArrayDeque<Open>()
        var root: Component? = null
        for (line in lines) {
            if (line.isBlank()) continue
            val p = prop(line) ?: return null
            when (p.name) {
                "BEGIN" -> {
                    if (root != null || (stack.isEmpty() && !p.value.equals("VCALENDAR", ignoreCase = true)) || stack.size > 8) return null
                    stack.addLast(Open(p.value.uppercase(Locale.ROOT)))
                }
                "END" -> {
                    val open = stack.removeLastOrNull() ?: return null
                    if (!open.name.equals(p.value, ignoreCase = true)) return null
                    val done = Component(open.name, open.props, open.children)
                    if (stack.isEmpty()) root = done else stack.last().children += done
                }
                else -> (stack.lastOrNull() ?: return null).props += p
            }
        }
        return root?.takeIf { stack.isEmpty() }
    }

    /**
     * The content lines: a line break followed by a space or a tab goes on with the line before. Done on the bytes,
     * before they are read as UTF-8, as a fold may fall inside a character.
     */
    internal fun unfold(bytes: ByteArray): List<String> {
        val out = ByteArrayOutputStream(bytes.size)
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i]
            val crlf = b == '\r'.code.toByte() && i + 1 < bytes.size && bytes[i + 1] == '\n'.code.toByte()
            val breakLen = if (crlf) 2 else if (b == '\n'.code.toByte()) 1 else 0
            if (breakLen > 0) {
                val next = bytes.getOrNull(i + breakLen)
                if (next == ' '.code.toByte() || next == '\t'.code.toByte()) {
                    i += breakLen + 1
                    continue
                }
                out.write('\n'.code)
                i += breakLen
                continue
            }
            out.write(b.toInt())
            i++
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8).split('\n').map { it.removeSuffix("\r") }
    }

    /** One unfolded line read; null when it has no name or no colon. */
    internal fun prop(line: String): Prop? {
        var i = 0
        while (i < line.length && line[i] != ';' && line[i] != ':') i++
        val name = line.substring(0, i).trim().uppercase(Locale.ROOT)
        if (name.isEmpty() || i >= line.length) return null
        val params = LinkedHashMap<String, String>()
        while (i < line.length && line[i] == ';') {
            i++
            val eq = line.indexOf('=', i)
            if (eq < 0) return null
            val key = line.substring(i, eq).trim().uppercase(Locale.ROOT)
            i = eq + 1
            val sb = StringBuilder()
            // A value is quoted or not, and may be a list (a,b or "a","b"): kept as written, its quotes taken off.
            while (i < line.length && line[i] != ';' && line[i] != ':') {
                if (line[i] == '"') {
                    val close = line.indexOf('"', i + 1)
                    if (close < 0) return null
                    sb.append(line, i + 1, close)
                    i = close + 1
                } else {
                    sb.append(line[i]); i++
                }
            }
            params.putIfAbsent(key, sb.toString())
        }
        if (i >= line.length || line[i] != ':') return null
        return Prop(name, params, line.substring(i + 1), line)
    }

    /** A TEXT value as it reads: `\n`, `\,`, `\;` and `\\` undone. */
    fun text(value: String): String {
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (val n = value[i + 1]) {
                    'n', 'N' -> sb.append('\n')
                    else -> sb.append(n)
                }
                i += 2
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    /** [s] as a TEXT value: backslashes, semicolons, commas and line breaks escaped. */
    fun escape(s: String): String =
        s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\r\n", "\\n").replace("\n", "\\n").replace("\r", "\\n")

    /** A parameter value, quoted where it holds what can't stand bare (`:`, `;`, `,`); a quote itself can't be in one, and goes. */
    fun paramValue(s: String): String {
        val clean = s.replace("\"", "").replace(Regex("[\\p{Cntrl}]"), " ")
        return if (clean.any { it == ':' || it == ';' || it == ',' }) "\"$clean\"" else clean
    }

    /**
     * [lines] as iCalendar: each folded at 75 bytes (never inside a character), CRLF after each. A control character
     * in a line (a lone CR or LF a copied line brought with it, which the reader doesn't break at) becomes a space, so
     * nothing an invitation holds can start a line of its own in what Mail writes.
     */
    fun write(lines: List<String>): String = buildString {
        for (line in lines.map { it.replace(CONTROL, " ") }) {
            var used = 0
            var first = true
            for (cp in line.codePoints()) {
                val ch = String(Character.toChars(cp))
                val n = ch.toByteArray(StandardCharsets.UTF_8).size
                if (used + n > (if (first) 75 else 74)) {
                    append("\r\n ")
                    used = 0
                    first = false
                }
                append(ch)
                used += n
            }
            append("\r\n")
        }
    }
}
