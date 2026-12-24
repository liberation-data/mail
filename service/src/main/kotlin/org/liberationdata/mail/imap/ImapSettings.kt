package org.liberationdata.mail.imap

import com.fasterxml.jackson.annotation.JsonInclude
import java.net.IDN
import java.util.Locale

/*
 * An IMAP account's servers. Zoho Mail and iCloud Mail have theirs filled in (Presets); any other server is named by
 * hand. The password is never here: it is in the keyring (accounts/Secrets.kt), and this is kept in accounts.json.
 */

/** How a connection is secured: TLS from the start (ssl), upgraded with STARTTLS, or none (this computer only). */
object Security {
    const val SSL = "ssl"
    const val STARTTLS = "starttls"
    const val NONE = "none"
    val ALL = setOf(SSL, STARTTLS, NONE)
}

/** An IMAP account's servers (SMTP for sending), and the name it signs in with. */
data class ImapSettings(
    /** zoho, icloud or other: whose servers these are, for the words Mail uses about them. */
    val service: String,
    /** Zoho's data centre, one of [Presets.ZOHO_REGIONS]. */
    val region: String? = null,
    val imapHost: String,
    val imapPort: Int,
    val imapSecurity: String = Security.SSL,
    val smtpHost: String? = null,
    val smtpPort: Int? = null,
    val smtpSecurity: String? = null,
    /** The name to log in as: usually the whole address. */
    val username: String,
    /** The name to log in to the SMTP server as, where that is another (GNOME's accounts can have one); null: [username]. Written only when set, as `AccountEntry.gnome` is. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val smtpUsername: String? = null,
)

/** What the person asked for in Add account: an address, and for another server its names. */
data class ImapRequest(
    val email: String,
    val service: String,
    val region: String? = null,
    val imapHost: String? = null,
    val imapPort: Int? = null,
    val imapSecurity: String? = null,
    val smtpHost: String? = null,
    val smtpPort: Int? = null,
    val smtpSecurity: String? = null,
    val username: String? = null,
    val smtpUsername: String? = null,
)

/** A sign-in Mail can't try as asked (a field missing or wrong): the message says what to fix. */
class ImapSettingsException(message: String) : IllegalArgumentException(message)

object Presets {
    const val ZOHO = "zoho"
    const val ICLOUD = "icloud"
    const val OTHER = "other"
    val SERVICES = setOf(ZOHO, ICLOUD, OTHER)

    /**
     * Zoho's data centres (https://help.zoho.com/portal/en/kb/accounts/manage-your-zoho-account/articles/data-center-for-zoho-account),
     * each with the domain its servers' names end in: mail's, contacts' and accounts' alike.
     */
    val ZOHO_REGIONS = mapOf(
        "com" to "zoho.com", "eu" to "zoho.eu", "in" to "zoho.in", "com.au" to "zoho.com.au",
        "jp" to "zoho.jp", "ca" to "zohocloud.ca", "sa" to "zoho.sa", "com.cn" to "zoho.com.cn",
    )

    /** Zoho's domain at [region], an account's own; none kept with it: zoho.com. */
    fun zoho(region: String?): String = ZOHO_REGIONS[region] ?: ZOHO_REGIONS.getValue("com")

    /**
     * Zoho's own address domains: a personal account, whose servers are imap.zoho.*; any other domain is an organisation's.
     * One not here (Zoho gives no list) is only tried at an organisation's server first.
     */
    private val ZOHO_PERSONAL = setOf("zoho.com", "zohomail.com", "zoho.eu", "zohomail.eu", "zoho.in", "zohomail.in", "zoho.com.au", "zohomail.com.au")

    /** Apple's own address domains, whose IMAP username may be the address's own part (Apple's help says to try it). */
    private val APPLE = setOf("icloud.com", "me.com", "mac.com")

    /** The words for a service: "Zoho Mail", "iCloud Mail", or the server's name. */
    fun label(s: ImapSettings): String = when (s.service) {
        ZOHO -> "Zoho Mail"
        ICLOUD -> "iCloud Mail"
        else -> s.imapHost
    }

    /**
     * The settings to try, in order, for [r]: one for another server, and for Zoho and iCloud each of the ways their
     * own help gives. Zoho: an organisation's address (its own domain) is on imappro.<Zoho's domain there> (a paid plan) or
     * imap.<it> (a free one, and the older name, which still answers for paid ones); a personal address on
     * imap.<it>. iCloud: imap.mail.me.com, the username the address's own part for Apple's domains (as
     * Apple's help says) and then the whole address. The first that logs in is kept.
     */
    fun candidates(r: ImapRequest): List<ImapSettings> {
        val email = checkEmail(r.email)
        val domain = email.substringAfter('@')
        return when (r.service) {
            ZOHO -> {
                val region = r.region?.lowercase(Locale.ROOT) ?: "com"
                val zoho = ZOHO_REGIONS[region] ?: throw ImapSettingsException("Choose your Zoho data centre: ${ZOHO_REGIONS.values.joinToString()}.")
                val hosts = if (domain in ZOHO_PERSONAL) listOf("") else listOf("pro", "")
                hosts.map { pro ->
                    ImapSettings(ZOHO, region, "imap$pro.$zoho", 993, Security.SSL, "smtp$pro.$zoho", 465, Security.SSL, email)
                }
            }
            ICLOUD -> {
                val names = if (domain in APPLE) listOf(email.substringBefore('@'), email) else listOf(email)
                names.map { ImapSettings(ICLOUD, null, "imap.mail.me.com", 993, Security.SSL, "smtp.mail.me.com", 587, Security.STARTTLS, it) }
            }
            OTHER -> {
                val host = checkHost(r.imapHost, "IMAP server")
                val security = r.imapSecurity ?: Security.SSL
                if (security !in Security.ALL) throw ImapSettingsException("Choose how the IMAP server is secured: SSL/TLS or STARTTLS.")
                if (security == Security.NONE && !local(host)) {
                    throw ImapSettingsException("Mail only signs in over SSL/TLS or STARTTLS, so your password is never sent in the clear. Choose one.")
                }
                val port = r.imapPort ?: if (security == Security.SSL) 993 else 143
                checkPort(port, "IMAP")
                val smtpHost = r.smtpHost?.trim()?.ifEmpty { null }?.let { checkHost(it, "SMTP server") }
                val smtpSecurity = r.smtpSecurity ?: Security.SSL
                if (smtpSecurity !in Security.ALL) throw ImapSettingsException("Choose how the SMTP server is secured: SSL/TLS or STARTTLS.")
                // Kept for sending, which will sign in with the same password: never in the clear beyond this computer either.
                if (smtpHost != null && smtpSecurity == Security.NONE && !local(smtpHost)) {
                    throw ImapSettingsException("Mail only sends over SSL/TLS or STARTTLS, so your password is never sent in the clear. Choose one for the SMTP server.")
                }
                val smtpPort = r.smtpPort ?: if (smtpSecurity == Security.SSL) 465 else 587
                checkPort(smtpPort, "SMTP")
                val username = r.username?.trim()?.ifEmpty { null } ?: email
                listOf(
                    ImapSettings(
                        OTHER, null, host, port, security, smtpHost, smtpHost?.let { smtpPort }, smtpHost?.let { smtpSecurity },
                        username, r.smtpUsername?.takeIf { smtpHost != null && it != username },
                    ),
                )
            }
            else -> throw ImapSettingsException("Choose Zoho Mail, iCloud Mail or another IMAP server.")
        }
    }

    /** The settings of [r], given with its servers' names (GNOME's), known for Zoho's or iCloud's by them. */
    fun found(r: ImapRequest): ImapSettings {
        val s = candidates(r.copy(service = OTHER)).single()
        val zoho = ZOHO_REGIONS.entries.firstOrNull { (_, domain) -> s.imapHost == "imap.$domain" || s.imapHost == "imappro.$domain" }?.key
        return when {
            s.imapHost == "imap.mail.me.com" -> s.copy(service = ICLOUD)
            zoho != null -> s.copy(service = ZOHO, region = zoho)
            else -> s
        }
    }

    /** The address, trimmed and lowercased, if it looks like one. */
    fun checkEmail(raw: String): String {
        val email = raw.trim().lowercase(Locale.ROOT)
        if (!Regex("""^[^@\s:/]+@[^@\s:/]+\.[^@\s:/]+$""").matches(email)) throw ImapSettingsException("Enter your whole email address, such as name@example.com.")
        return email
    }

    private fun checkHost(raw: String?, what: String): String {
        val host = raw?.trim()?.lowercase(Locale.ROOT)?.removeSuffix(".").orEmpty()
        if (host.isEmpty()) throw ImapSettingsException("Enter the $what's name, such as mail.example.com.")
        val ascii = runCatching { IDN.toASCII(host) }.getOrNull()
        if (ascii == null || !Regex("""^[a-z0-9.-]+$""").matches(ascii) || ascii.startsWith('.') || ".." in ascii) {
            throw ImapSettingsException("“$raw” isn't a server name. Enter one such as mail.example.com.")
        }
        return ascii
    }

    private fun checkPort(port: Int, what: String) {
        if (port !in 1..65535) throw ImapSettingsException("The $what port is a number from 1 to 65535.")
    }

    /** This computer: the only place Mail signs in to with no TLS (a local bridge, or the tests' server). */
    fun local(host: String) = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
}
