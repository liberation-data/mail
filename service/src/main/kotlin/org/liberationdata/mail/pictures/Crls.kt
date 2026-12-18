package org.liberationdata.mail.pictures

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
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
 * The connection is made to the very address that was checked, so DNS can't answer one way for the check and
 * another for the connection.
 */
class HttpCrlFetcher(
    private val maxBytes: Int = MAX_BYTES,
    private val timeout: Duration = Duration.ofSeconds(10),
    private val addresses: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    /** Opens a connection to the address checked; tests give their own. */
    private val connect: (InetSocketAddress, Int) -> Socket = { to, ms -> Socket(Proxy.NO_PROXY).also { it.connect(to, ms) } },
) : CrlFetcher {
    override fun fetch(url: URI): Fetched {
        val first = httpUrl(url.toString()) ?: return Fetched.Refused
        var next = first
        val deadline = System.nanoTime() + timeout.toNanos()
        repeat(HttpsMarkFetcher.MAX_REDIRECTS + 1) {
            val found = try {
                addresses(next.host)
            } catch (_: IOException) {
                return Fetched.Failed
            }
            if (found.isEmpty() || found.any(HttpsMarkFetcher::local)) return Fetched.Refused
            val response = try {
                get(found, next, deadline)
            } catch (_: IOException) {
                return Fetched.Failed
            } ?: return Fetched.Refused
            when (response.status) {
                200 -> return response.body?.let(Fetched::Got) ?: Fetched.Refused
                301, 302, 303, 307, 308 -> {
                    val location = response.location ?: return Fetched.Refused
                    val to = runCatching { next.resolve(location) }.getOrNull()?.let { httpUrl(it.toString()) } ?: return Fetched.Refused
                    if (to.host != first.host) return Fetched.Refused
                    next = to
                }
                in 500..599 -> return Fetched.Failed
                else -> return Fetched.Refused
            }
        }
        return Fetched.Refused
    }

    private class Response(val status: Int, val location: String?, val body: ByteArray?)

    /** One HTTP/1.0 GET (so never chunked), to the first of [found] that answers; null when the answer isn't one Mail takes. */
    private fun get(found: List<InetAddress>, url: URI, deadline: Long): Response? {
        var socket: Socket? = null
        var failure: IOException? = null
        for (a in found) {
            try {
                socket = connect(InetSocketAddress(a, 80), remainingMillis(deadline))
                break
            } catch (e: IOException) {
                failure = e
            }
        }
        (socket ?: throw failure ?: IOException("no address")).use { s ->
            s.soTimeout = remainingMillis(deadline)
            val path = (url.rawPath?.ifEmpty { "/" } ?: "/") + (url.rawQuery?.let { "?$it" } ?: "")
            s.getOutputStream().apply {
                write("GET $path HTTP/1.0\r\nHost: ${url.host}\r\nAccept: application/pkix-crl, */*;q=0.1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
            val input = Deadlined(BufferedInputStream(s.getInputStream()), deadline)
            val statusLine = line(input) ?: return null
            val status = Regex("^HTTP/1\\.[01] (\\d{3})(?: .*)?$").find(statusLine)?.groupValues?.get(1)?.toInt() ?: return null
            val headers = HashMap<String, String>()
            var headerBytes = 0
            while (true) {
                val l = line(input) ?: return null
                if (l.isEmpty()) break
                headerBytes += l.length
                if (headerBytes > MAX_HEADER_BYTES) return null
                val colon = l.indexOf(':').takeIf { it > 0 } ?: continue
                headers.merge(l.substring(0, colon).trim().lowercase(Locale.ROOT), l.substring(colon + 1).trim()) { a, b -> "$a, $b" }
            }
            if (status != 200) return Response(status, headers["location"], null)
            if (headers.containsKey("transfer-encoding")) return null
            val length = headers["content-length"]?.let { it.toLongOrNull() ?: return null }
            if (length != null && length > maxBytes) return null
            val body = HttpsMarkFetcher.readCapped(input, maxBytes) ?: return null
            if (length != null && body.size.toLong() != length) throw IOException("cut short")
            return Response(status, null, body)
        }
    }

    /** A header line, CRLF or LF ended; null at the end of the stream or past [MAX_HEADER_BYTES]. */
    private fun line(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            out.write(b)
            if (out.size() > MAX_HEADER_BYTES) return null
        }
        return out.toString(Charsets.ISO_8859_1).removeSuffix("\r")
    }

    /** Reads that fail once [deadline] (System.nanoTime) has passed, so a slow server can't hold a fetch past its timeout. */
    private class Deadlined(private val input: InputStream, private val deadline: Long) : InputStream() {
        private fun check() {
            if (System.nanoTime() > deadline) throw SocketTimeoutException("CRL fetch took too long")
        }

        override fun read(): Int = check().let { input.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = check().let { input.read(b, off, len) }
    }

    companion object {
        /** Real mark certificate CRLs are 1 to 16 KB (DigiCert's VMC CA's, 342 entries, the largest, 2026-12-18). */
        const val MAX_BYTES = 256 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024

        private fun remainingMillis(deadline: Long): Int =
            ((deadline - System.nanoTime()) / 1_000_000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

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
