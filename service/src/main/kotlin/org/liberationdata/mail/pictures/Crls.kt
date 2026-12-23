package org.liberationdata.mail.pictures

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.GeneralSecurityException
import java.security.cert.CertificateFactory
import java.security.cert.X509CRL
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Fetches a certificate revocation list. Tests give their own; nothing in them reaches the network. */
fun interface CrlFetcher {
    fun fetch(url: URI): Fetched
}

/**
 * The CRLs a mark certificate's chain is checked against ([MarkCertificates]), each fetched from a URL in a
 * certificate's CRL Distribution Points and kept until its nextUpdate, so a CA's list is fetched about once a week
 * however many senders it vouches for. [get] gives one only once it verifies: issued by the certificate's issuer
 * (same name), signed with that issuer's key, current (thisUpdate passed, nextUpdate not); otherwise null, and it is
 * asked for again the next time.
 */
class Crls(private val fetcher: CrlFetcher) {
    private val kept = ConcurrentHashMap<URI, X509CRL>()

    /** The current CRL at [url] for certificates [issuer] issued, verified; null when it can't be fetched or doesn't verify. */
    fun get(url: URI, issuer: X509Certificate, now: Long): X509CRL? {
        kept[url]?.let { if (verifies(it, issuer, now)) return it else kept.remove(url, it) }
        val bytes = (fetcher.fetch(url) as? Fetched.Got)?.bytes ?: return null
        val crl = parse(bytes) ?: return null
        if (!verifies(crl, issuer, now)) return null
        kept[url] = crl
        return crl
    }

    companion object {
        /** Clocks differ: a list issued this much in the future still counts, as the JDK's own CRL check allows. */
        private const val SKEW_MILLIS = 15 * 60_000L

        internal fun parse(bytes: ByteArray): X509CRL? = try {
            CertificateFactory.getInstance("X.509").generateCRL(ByteArrayInputStream(bytes)) as? X509CRL
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }

        internal fun verifies(crl: X509CRL, issuer: X509Certificate, now: Long): Boolean {
            if (crl.issuerX500Principal != issuer.subjectX500Principal) return false
            val next = crl.nextUpdate ?: return false
            if (crl.thisUpdate.time > now + SKEW_MILLIS || next.time <= now) return false
            return try {
                crl.verify(issuer.publicKey)
                true
            } catch (_: GeneralSecurityException) {
                false
            }
        }

        /**
         * Whether [crl], fetched from [url], is a complete list for certificates like [cert]: no critical extension but
         * an Issuing Distribution Point (so never a delta CRL), and that, if there is one, naming [url] (when it names
         * any point), and not limited to some reasons, to attribute certificates, to the other kind of certificate (CA
         * or not), or indirect. So a CA's other, narrower list, signed just as well, can't stand in for this one.
         */
        fun covers(crl: X509CRL, url: URI, cert: X509Certificate): Boolean {
            if (!crl.criticalExtensionOIDs.orEmpty().all { it == ISSUING_DISTRIBUTION_POINT }) return false
            val ext = crl.getExtensionValue(ISSUING_DISTRIBUTION_POINT) ?: return true
            val fields = Der.read(ext)?.takeIf { it.tag == Der.OCTET_STRING }?.content?.let { Der.read(it) }
                ?.takeIf { it.tag == Der.SEQUENCE }?.children() ?: return false
            val ca = cert.basicConstraints != -1
            for (f in fields) {
                val on = f.content.singleOrNull()?.let { it != 0.toByte() }
                when (f.tag) {
                    0xa0 -> {
                        val fullName = f.children()?.singleOrNull()?.takeIf { it.tag == 0xa0 }?.children() ?: return false
                        if (fullName.none { it.tag == 0x86 && HttpCrlFetcher.httpUrl(it.text()) == url }) return false
                    }
                    0x81 -> if (on != false && (on == null || ca)) return false
                    0x82 -> if (on != false && (on == null || !ca)) return false
                    0x84, 0x85 -> if (on != false) return false
                    else -> return false
                }
            }
            return true
        }

        /** The http:// URLs in [cert]'s CRL Distribution Points (full names only), in order. */
        fun urls(cert: X509Certificate): List<URI> {
            val ext = cert.getExtensionValue(CRL_DISTRIBUTION_POINTS) ?: return emptyList()
            val points = Der.read(ext)?.takeIf { it.tag == Der.OCTET_STRING }?.content?.let { Der.read(it) }?.children() ?: return emptyList()
            // DistributionPoint: SEQUENCE { distributionPoint [0] { fullName [0] GeneralNames } ... }; a URI is [6].
            return points.flatMap { point ->
                val name = point.children()?.firstOrNull { it.tag == 0xa0 }?.children()?.firstOrNull { it.tag == 0xa0 }?.children()
                name.orEmpty().filter { it.tag == 0x86 }.mapNotNull { HttpCrlFetcher.httpUrl(it.text()) }
            }
        }

        const val CRL_DISTRIBUTION_POINTS = "2.5.29.31"
        const val ISSUING_DISTRIBUTION_POINT = "2.5.29.28"
    }
}

/**
 * Fetches a CRL over plain http://, the only thing Mail fetches without TLS: a CRL is signed by its CA, so nothing on
 * the way can make one Mail believes ([Crls] checks it), and there is one list per CA, so asking for it says nothing
 * about which senders mailed you. Otherwise as careful as [HttpsMarkFetcher]: a host name only, port 80, no proxy,
 * cookies or credentials, nothing but the URL; at most [maxBytes], [timeout] for the whole of it; a redirect followed
 * only on the same host, three at most; a host that gives an address on this computer or a local network refused.
 * The connection is made to the very address that was checked ([PinnedGet]).
 */
class HttpCrlFetcher(
    maxBytes: Int = MAX_BYTES,
    timeout: Duration = Duration.ofSeconds(10),
    addresses: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    /** Opens a connection to the address checked; tests give their own. */
    connect: (InetSocketAddress, Int) -> Socket = PinnedGet.DIRECT,
) : CrlFetcher {
    private val get = PinnedGet(
        accept = "application/pkix-crl, */*;q=0.1",
        maxBytes, timeout, addresses, connect, PinnedGet.SYSTEM_TLS,
        redirect = { first, to -> httpUrl(to.toString())?.takeIf { it.host == first.host } },
    )

    override fun fetch(url: URI): Fetched = httpUrl(url.toString())?.let(get::get) ?: Fetched.Refused

    companion object {
        /** Real mark certificate CRLs are 1 to 16 KB (DigiCert's VMC CA's, 342 entries, the largest, 2026-12-18). */
        const val MAX_BYTES = 256 * 1024

        /** [s] as a CRL URL Mail fetches: http, a host name (never an address), port 80, no user info; else null. */
        fun httpUrl(s: String): URI? {
            val u = runCatching { URI(s) }.getOrNull() ?: return null
            if (!u.isAbsolute || u.scheme?.lowercase(Locale.ROOT) != "http" || u.rawUserInfo != null) return null
            if (u.port != -1 && u.port != 80) return null
            val host = u.host?.let(Domains::check) ?: return null
            val path = u.rawPath?.ifEmpty { "/" } ?: "/"
            return runCatching { URI("http://$host$path${u.rawQuery?.let { "?$it" } ?: ""}") }.getOrNull()
        }
    }
}
