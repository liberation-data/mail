package org.liberationdata.mail.pictures

import java.util.Locale

/**
 * Reads an Authentication-Results header (RFC 8601) for one thing: whether the message passed DMARC for its From
 * domain, as the receiving provider found. Only the topmost Authentication-Results counts (the one the provider added
 * as it took the message: any lower down came with the message, and a sender can write anything there), and only when
 * its authserv-id is the provider's own. Gmail's looks like:
 *
 *     Authentication-Results: mx.google.com;
 *            dkim=pass header.i=@example.com header.s=s1 header.b=abc;
 *            spf=pass (google.com: domain of bounce@example.com designates 192.0.2.1 as permitted sender) smtp.mailfrom=bounce@example.com;
 *            dmarc=pass (p=REJECT sp=REJECT dis=NONE) header.from=example.com
 *
 * Strict: comments are dropped, there must be exactly one dmarc result, it must be `pass`, and its `header.from` must
 * be the From address's own domain. Anything else, or a header that doesn't parse, is no pass.
 */
object AuthResults {
    /** Gmail's authserv-id: what its receiving servers write first in the Authentication-Results they add. */
    const val GMAIL = "mx.google.com"

    /**
     * The From domain DMARC passed for, lowercased, when [header] (the topmost Authentication-Results) is [authservId]'s
     * and says `dmarc=pass header.from=<the domain of fromEmail>`; else null.
     */
    fun dmarcPass(header: String?, authservId: String, fromEmail: String?): String? {
        if (header.isNullOrBlank() || fromEmail == null || header.length > 8192) return null
        val fromDomain = Domains.of(fromEmail) ?: return null
        val parts = splitOutsideQuotes(stripComments(header) ?: return null, ';').map { it.trim() }
        val id = parts.firstOrNull()?.split(Regex("\\s+"))?.firstOrNull()?.lowercase(Locale.ROOT) ?: return null
        if (id != authservId.lowercase(Locale.ROOT)) return null
        val dmarc = parts.drop(1).filter { it.isNotEmpty() }.map(::resinfo).filter { it.method == "dmarc" }
        val only = dmarc.singleOrNull() ?: return null
        if (only.result != "pass") return null
        val claimed = only.props["header.from"]?.trim('"')?.removeSuffix(".")?.lowercase(Locale.ROOT) ?: return null
        return fromDomain.takeIf { it == claimed }
    }

    private data class ResInfo(val method: String, val result: String, val props: Map<String, String>)

    /** `dmarc=pass header.from=example.com`, with any space around `=` (CFWS) closed up. */
    private fun resinfo(text: String): ResInfo {
        val tokens = splitOutsideQuotes(text.replace(Regex("\\s*=\\s*"), "="), ' ').map { it.trim() }.filter { it.isNotEmpty() }
        val first = tokens.firstOrNull().orEmpty()
        val method = first.substringBefore('=').substringBefore('/').lowercase(Locale.ROOT)
        val result = first.substringAfter('=', "").lowercase(Locale.ROOT)
        // A property named twice is ambiguous: neither is believed.
        val props = HashMap<String, String?>()
        for (t in tokens.drop(1)) {
            if ('=' !in t) continue
            val key = t.substringBefore('=').lowercase(Locale.ROOT)
            props[key] = if (key in props) null else t.substringAfter('=')
        }
        return ResInfo(method, result, props.filterValues { it != null }.mapValues { it.value!! })
    }

    /** The header without its (nested) comments, each made a space; null when a comment or quote never closes. */
    internal fun stripComments(s: String): String? {
        val out = StringBuilder()
        var depth = 0
        var quoted = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && (quoted || depth > 0) && i + 1 < s.length -> { if (depth == 0) out.append(c).append(s[i + 1]); i++ }
                quoted -> { out.append(c); if (c == '"') quoted = false }
                depth == 0 && c == '"' -> { quoted = true; out.append(c) }
                c == '(' -> depth++
                c == ')' && depth > 0 -> { depth--; if (depth == 0) out.append(' ') }
                c == ')' -> return null
                depth > 0 -> {}
                else -> out.append(c)
            }
            i++
        }
        return if (depth == 0 && !quoted) out.toString() else null
    }

    private fun splitOutsideQuotes(s: String, sep: Char): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quoted = false
        for (c in s) {
            when {
                c == '"' -> { quoted = !quoted; cur.append(c) }
                c == sep && !quoted -> { out += cur.toString(); cur.clear() }
                else -> cur.append(c)
            }
        }
        out += cur.toString()
        return out
    }
}

/** Domain names as Mail looks pictures up by: ASCII (IDNs in their xn-- form), lowercased, checked. */
object Domains {
    private val label = Regex("^(?!-)[a-z0-9-]{1,63}(?<!-)$")

    /** The domain of an address, checked as [check] does; null when it isn't one. */
    fun of(email: String): String? = check(email.substringAfterLast('@', ""))

    /** [name] as a checked domain: two or more labels of letters, digits and hyphens, 253 characters at most; else null. */
    fun check(name: String): String? {
        val ascii = runCatching { java.net.IDN.toASCII(name.trim().removeSuffix("."), java.net.IDN.USE_STD3_ASCII_RULES) }.getOrNull()
            ?.lowercase(Locale.ROOT) ?: return null
        val labels = ascii.split('.')
        if (ascii.length > 253 || labels.size < 2 || !labels.all(label::matches)) return null
        // A top-level domain is never all digits: this also turns away an IPv4 address.
        if (labels.last().all(Char::isDigit)) return null
        return ascii
    }
}
