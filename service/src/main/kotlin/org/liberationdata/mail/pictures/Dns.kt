package org.liberationdata.mail.pictures

import java.util.Hashtable
import javax.naming.NameNotFoundException
import javax.naming.NamingException
import javax.naming.directory.InitialDirContext

/** What a TXT lookup found. */
sealed interface TxtAnswer {
    /** The name's TXT records, each one's strings joined (as RFC 7208 3.3 joins them). */
    data class Found(val records: List<String>) : TxtAnswer
    /** No such name, or no TXT records at it: a real answer, kept as long as a negative one is. */
    data object None : TxtAnswer
    /** No answer (timed out, the server failed): tried again sooner. */
    data object Failed : TxtAnswer
}

/** Looks up TXT records. Tests give their own; nothing in them reaches real DNS. */
fun interface TxtResolver {
    fun txt(name: String): TxtAnswer
}

/**
 * TXT lookups through the system's own resolvers (resolv.conf on Linux and macOS, the network settings on Windows),
 * with the JDK's DNS client (JNDI's `dns:` provider, jdk.naming.dns, which the desktop app's runtime links for this:
 * package.json's mailService.jre.runtimeModules). Never a DNS-over-HTTPS service: that would tell a third party which
 * domains mail you. 2 s for the first try, three tries.
 */
class SystemTxtResolver : TxtResolver {
    override fun txt(name: String): TxtAnswer {
        // Asked of a name server by its number, so the tests' guard, which refuses other computers' names, can't stop it (#323).
        if (System.getProperty("mail.test") == "true") return TxtAnswer.Failed
        val env = Hashtable<String, String>()
        env["java.naming.factory.initial"] = "com.sun.jndi.dns.DnsContextFactory"
        env["java.naming.provider.url"] = "dns:"
        env["com.sun.jndi.dns.timeout.initial"] = "2000"
        env["com.sun.jndi.dns.timeout.retries"] = "3"
        return try {
            val ctx = InitialDirContext(env)
            try {
                val attr = ctx.getAttributes(name, arrayOf("TXT")).get("TXT") ?: return TxtAnswer.None
                val records = (0 until attr.size()).mapNotNull { (attr.get(it) as? String)?.let(::joinJndiTxt) }
                if (records.isEmpty()) TxtAnswer.None else TxtAnswer.Found(records)
            } finally {
                ctx.close()
            }
        } catch (_: NameNotFoundException) {
            TxtAnswer.None
        } catch (_: NamingException) {
            TxtAnswer.Failed
        }
    }
}

/**
 * One TXT record as JNDI gives it, its character-strings joined into one as RFC 7208 joins them. JNDI writes the
 * strings with a space between, quoting a string that holds a space, `"` or `\` (escaping those two), so
 * `"v=BIMI1; l=https://example.com/lo" go.svg` is the strings `v=BIMI1; l=https://example.com/lo` and `go.svg`.
 */
fun joinJndiTxt(s: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < s.length) {
        if (s[i] == '"') {
            i++
            while (i < s.length && s[i] != '"') {
                if (s[i] == '\\' && i + 1 < s.length) i++
                out.append(s[i])
                i++
            }
            i++ // the closing quote
        } else {
            while (i < s.length && s[i] != ' ') out.append(s[i++])
        }
        if (i < s.length && s[i] == ' ') i++
    }
    return out.toString()
}
