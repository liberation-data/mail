package org.liberationdata.mail.pictures

import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.time.Duration
import javax.net.ssl.SSLSocketFactory

/** What fetching a mark certificate gave. */
sealed interface Fetched {
    data class Got(val bytes: ByteArray) : Fetched
    /** The server answered, but not with something Mail takes (an error, too large, a redirect away from https…). */
    data object Refused : Fetched
    /** No answer: tried again sooner. */
    data object Failed : Fetched
}

/** Fetches a BIMI record's mark certificate (its `a=`, a PEM file). Tests give their own; nothing in them reaches the network. */
fun interface MarkFetcher {
    fun fetch(url: URI): Fetched
}

/**
 * Fetches a mark certificate over HTTPS only, as little as it can say about the user: no cookies, no proxy (never the
 * system's: the certificate's server is asked directly), no credentials, and nothing but the URL. At most [maxBytes]
 * (a mark certificate's chain, its logo inside, is 8 to 20 KB), [timeout] for the whole of it. A redirect is followed
 * only to another https URL that [Bimi.httpsUrl] takes, three at most. A host whose name gives an address on this
 * computer or the local network (loopback, private, link-local, carrier-grade NAT, unique-local) is refused, and the
 * connection is made to the very address checked ([PinnedGet]), so a record can't make Mail connect to a device at home.
 */
class HttpsMarkFetcher(
    maxBytes: Int = MAX_BYTES,
    timeout: Duration = Duration.ofSeconds(10),
    addresses: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    /** Opens a connection to the address checked; tests give their own, and the certificates they trust. */
    connect: (InetSocketAddress, Int) -> Socket = PinnedGet.DIRECT,
    tls: SSLSocketFactory = PinnedGet.SYSTEM_TLS,
) : MarkFetcher {
    private val get = PinnedGet(
        accept = "application/pem-certificate-chain, application/x-pem-file, text/plain;q=0.5, */*;q=0.1",
        maxBytes, timeout, addresses, connect, tls,
        redirect = { _, to -> Bimi.httpsUrl(to.toString()) },
    )

    override fun fetch(url: URI): Fetched = Bimi.httpsUrl(url.toString())?.let(get::get) ?: Fetched.Refused

    companion object {
        /** A mark certificate's chain, PEM: real ones are 8 to 20 KB, their logo (at most 32 KiB, gzipped) inside. */
        const val MAX_BYTES = 64 * 1024
        private val NAT64 = byteArrayOf(0, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

        private val TRANSLATED = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0xff.toByte(), 0xff.toByte(), 0, 0)
        private val LOCAL_NAT64 = byteArrayOf(0, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 1)
        private val TEREDO = byteArrayOf(0x20, 0x01, 0, 0)

        /** [input]'s bytes, or null when there are more than [max]. */
        fun readCapped(input: InputStream, max: Int): ByteArray? {
            val bytes = input.readNBytes(max + 1)
            return bytes.takeIf { it.size <= max }
        }

        /** An address on this computer or a local network: never asked for anything. */
        fun local(a: InetAddress): Boolean {
            if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return true
            val b = a.address
            return when (a) {
                // 100.64.0.0/10, carrier-grade NAT (and tailnets); 0.0.0.0/8; 192.0.0.0/24; 198.18.0.0/15, benchmarking.
                is Inet4Address -> {
                    val o0 = b[0].toInt() and 0xff
                    val o1 = b[1].toInt() and 0xff
                    (o0 == 100 && o1 in 64..127) || o0 == 0 || (o0 == 192 && o1 == 0 && (b[2].toInt() and 0xff) == 0) ||
                        (o0 == 198 && o1 in 18..19) || o0 >= 240
                }
                // fc00::/7, unique local; 64:ff9b:1::/48, a network's own NAT64; 2001::/32, Teredo, which hides an IPv4 one. An address that carries an IPv4 one is judged as that IPv4 address:
                // IPv4-mapped (::ffff:0:0/96), IPv4-translated (::ffff:0:0:0/96) and IPv4-compatible (::/96), NAT64 (64:ff9b::/96), 6to4 (2002::/16).
                is Inet6Address -> {
                    val v4 = when {
                        b.take(10).all { it == 0.toByte() } && b[10] == 0xff.toByte() && b[11] == 0xff.toByte() -> b.copyOfRange(12, 16)
                        b.take(12).all { it == 0.toByte() } -> b.copyOfRange(12, 16)
                        b.take(12) == NAT64.toList() || b.take(12) == TRANSLATED.toList() -> b.copyOfRange(12, 16)
                        b[0] == 0x20.toByte() && b[1] == 0x02.toByte() -> b.copyOfRange(2, 6)
                        else -> null
                    }
                    (b[0].toInt() and 0xfe) == 0xfc || b.take(6) == LOCAL_NAT64.toList() || b.take(4) == TEREDO.toList() || (v4 != null && local(InetAddress.getByAddress(v4)))
                }
                else -> false
            }
        }
    }
}
