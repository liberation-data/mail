package org.liberationdata.mail.pictures

import java.net.URI
import java.util.Locale

/**
 * The DNS records BIMI reads (draft-brand-indicators-for-message-identification): a domain's BIMI record at
 * `default._bimi.<domain>`, and its DMARC record at `_dmarc.<domain>`, whose policy must be enforced (quarantine or
 * reject, for all its mail) for its logo to be shown. Both are tag lists: `v=BIMI1; l=https://…; a=…`.
 */
object Bimi {
    /** The record's tags, lowercased names; null when it isn't a tag list or names a tag twice. */
    internal fun tags(record: String): Map<String, String>? {
        val out = LinkedHashMap<String, String>()
        for (part in record.split(';')) {
            if (part.isBlank()) continue
            val eq = part.indexOf('=')
            if (eq <= 0) return null
            val name = part.substring(0, eq).trim().lowercase(Locale.ROOT)
            if (name.isEmpty() || name in out) return null
            out[name] = part.substring(eq + 1).trim()
        }
        return out
    }

    /** The one record among [records] whose first tag is `v=<version>`; null for none or more than one. */
    private fun single(records: List<String>, version: String): Map<String, String>? =
        records.mapNotNull(::tags).filter { it.entries.firstOrNull()?.let { (k, v) -> k == "v" && v == version } == true }.singleOrNull()

    /** What a domain's BIMI record says. */
    sealed interface Record {
        /** Its logo is at [location], an https URL. */
        data class Logo(val location: URI) : Record
        /** It has a record that declines a logo (`l=` empty), or one that's damaged: no picture. */
        data object Declined : Record
    }

    /** The BIMI record among a name's TXT [records], or null when there is none (or not exactly one). */
    fun record(records: List<String>): Record? {
        val tags = single(records, "BIMI1") ?: return null
        val l = tags["l"]?.takeIf { it.isNotEmpty() } ?: return Record.Declined
        // An early draft let `l=` list several: the first is taken.
        return logoUrl(l.substringBefore(',').trim())?.let(Record::Logo) ?: Record.Declined
    }

    /** [s] as a logo's URL: https, a host name (never an address), port 443, no user info; else null. */
    fun logoUrl(s: String): URI? {
        val u = runCatching { URI(s) }.getOrNull() ?: return null
        if (!u.isAbsolute || u.scheme?.lowercase(Locale.ROOT) != "https" || u.rawUserInfo != null) return null
        if (u.port != -1 && u.port != 443) return null
        val host = u.host?.let(Domains::check) ?: return null
        val path = u.rawPath?.ifEmpty { "/" } ?: "/"
        return runCatching { URI("https://$host$path${u.rawQuery?.let { "?$it" } ?: ""}") }.getOrNull()
    }

    /** A DMARC policy as BIMI reads it: whether a domain's mail is enforced (quarantined or rejected when it fails). */
    enum class Policy { ENFORCED, NOT_ENFORCED }

    /**
     * The policy a DMARC record among [records] gives: its `p=`, or for a subdomain found at its organisational
     * domain ([subdomain]), its `sp=` where it has one. Enforced: `quarantine` or `reject`, for all mail (`pct`
     * absent or 100). Null when there is no DMARC record.
     */
    fun policy(records: List<String>, subdomain: Boolean): Policy? {
        val tags = single(records, "DMARC1") ?: return null
        val p = (if (subdomain) tags["sp"] ?: tags["p"] else tags["p"])?.lowercase(Locale.ROOT)
        val pct = tags["pct"]?.toIntOrNull() ?: if (tags["pct"] == null) 100 else 0
        return if (p in setOf("quarantine", "reject") && pct == 100) Policy.ENFORCED else Policy.NOT_ENFORCED
    }
}
