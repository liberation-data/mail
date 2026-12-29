package org.liberationdata.mail.pictures

import java.net.IDN
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Organisational domains (DMARC's, RFC 7489 3.2): the public suffix a domain is under and one label more, so
 * `mail.example.co.uk` is `example.co.uk`, and `ada.example-hosting.com` stays itself where `example-hosting.com`
 * lets anyone have a name under it. From the Public Suffix List the Java runtime carries (it is part of java.base,
 * so the jlinked runtime has it too): `lib/security/public_suffix_list.dat`, a zip with one entry per top-level
 * domain, each a rule a line (a leading NUL: ICANN's section; none: the private section, which is used too, so a
 * hosting company's customers are each their own organisation). Rules follow publicsuffix.org's algorithm:
 * `*.` wildcards and `!` exceptions.
 */
class OrgDomains(private val list: Path? = runtimeList()) {
    private val rules = ConcurrentHashMap<String, Set<String>>()

    /** What [of] found, "" for null: a big list's rules are gone through for each (.com has thousands). */
    private val found = ConcurrentHashMap<String, String>()

    /** [domain]'s organisational domain, or null when [domain] is a public suffix itself (or there is no list). */
    fun of(domain: String): String? {
        found[domain]?.let { return it.ifEmpty { null } }
        if (found.size >= MOST_FOUND) found.clear()
        return find(domain).also { found[domain] = it.orEmpty() }
    }

    private fun find(domain: String): String? {
        val list = list?.takeIf { Files.isRegularFile(it) } ?: return null
        val labels = runCatching { IDN.toUnicode(domain) }.getOrDefault(domain).lowercase().split('.')
        if (labels.size < 2) return null
        val tldRules = rules.getOrPut(labels.last()) { load(list, labels.last()) }
        val suffix = suffixLength(labels, tldRules)
        if (labels.size <= suffix) return null
        return domain.lowercase().split('.').takeLast(suffix + 1).joinToString(".")
    }

    /** How many labels of [labels] are the public suffix, by publicsuffix.org's algorithm (the default rule is `*`). */
    private fun suffixLength(labels: List<String>, rules: Set<String>): Int {
        var longest = 1
        for (rule in rules) {
            val exception = rule.startsWith('!')
            val parts = rule.removePrefix("!").split('.')
            if (parts.size > labels.size) continue
            val tail = labels.takeLast(parts.size)
            if (!parts.indices.all { parts[it] == "*" || parts[it] == tail[it] }) continue
            // An exception wins over every other rule: the suffix is the rule without its first label.
            if (exception) return parts.size - 1
            longest = maxOf(longest, parts.size)
        }
        return longest
    }

    private fun load(list: Path, tld: String): Set<String> = runCatching {
        ZipFile(list.toFile()).use { zip ->
            val entry = zip.getEntry(tld) ?: return@use emptySet()
            zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).readLines()
                .map { line -> line.trim { it <= ' ' }.lowercase() }
                .filter { it.isNotEmpty() && !it.startsWith("//") }
                .toSet()
        }
    }.getOrDefault(emptySet())

    companion object {
        private const val MOST_FOUND = 20_000

        /** The runtime's own list. */
        fun runtimeList(): Path? = System.getProperty("java.home")?.let { Path.of(it, "lib", "security", "public_suffix_list.dat") }
    }
}
