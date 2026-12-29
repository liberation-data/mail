package org.liberationdata.mail.pictures

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * A GET for the few small files Mail fetches for sender pictures ([HttpsMarkFetcher], [HttpCrlFetcher]), whose URLs
 * come from strangers. The host's addresses are looked up once, refused if any is on this computer or a local network
 * ([HttpsMarkFetcher.local]), and the connection is made to one of the very addresses checked: DNS can't answer one
 * way for the check and another for the connection, as it could if an HTTP client looked the name up again. For https
 * the server must hold a certificate for the URL's host, by the JDK's trust store, as in any HTTPS client.
 *
 * No proxy, cookies or credentials; at most [maxBytes], and [timeout] for the whole of it, redirects included. A
 * redirect is followed, three at most, only where [redirect] (the URL first asked for, the one it leads to) gives a URL.
 */
internal class PinnedGet(
    private val accept: String,
    private val maxBytes: Int,
    private val timeout: Duration,
    private val addresses: (String) -> List<InetAddress>,
    private val connect: (InetSocketAddress, Int) -> Socket,
    private val tls: SSLSocketFactory,
    /** The host is one Mail names, not a stranger: at a local address it is being blocked (by a DNS filter, say), which is no answer of its own. */
    private val known: Boolean = false,
    private val redirect: (first: URI, to: URI) -> URI?,
) {
    /** What [first] gives: a URL [Bimi.httpsUrl] or [HttpCrlFetcher.httpUrl] took (its port is its scheme's own). */
    fun get(first: URI): Fetched {
        var next = first
        val deadline = System.nanoTime() + timeout.toNanos()
        repeat(MAX_REDIRECTS + 1) {
            val response = try {
                val found = addresses(next.host)
                if (found.isEmpty() || found.any(HttpsMarkFetcher::local)) return if (known) Fetched.Failed else Fetched.Refused
                ask(found, next, deadline)
            } catch (_: IOException) {
                return Fetched.Failed
            } ?: return Fetched.Refused
            when (response.status) {
                200 -> return response.body?.let(Fetched::Got) ?: Fetched.Refused
                301, 302, 303, 307, 308 -> {
                    val location = response.location ?: return Fetched.Refused
                    next = runCatching { next.resolve(location) }.getOrNull()?.let { redirect(first, it) } ?: return Fetched.Refused
                }
                // Asked too often, or for too long: no answer, as when it is unwell.
                408, 429, in 500..599 -> return Fetched.Failed
                else -> return Fetched.Refused
            }
        }
        return Fetched.Refused
    }

    private class Response(val status: Int, val location: String?, val body: ByteArray?)

    /** One request, to the first of [found] that answers; null when the answer isn't one Mail takes. */
    private fun ask(found: List<InetAddress>, url: URI, deadline: Long): Response? {
        val secure = url.scheme == "https"
        connected(found, if (secure) 443 else 80, deadline).use { plain ->
            // Closed at the deadline, so a server that sends a byte at a time (in the TLS handshake too) can't hold it longer.
            val cut = CompletableFuture.runAsync({ runCatching { plain.close() } }, CompletableFuture.delayedExecutor(remainingMillis(deadline).toLong(), TimeUnit.MILLISECONDS))
            try {
                val socket = if (secure) secured(plain, url.host) else plain
                val path = (url.rawPath?.ifEmpty { "/" } ?: "/") + (url.rawQuery?.let { "?$it" } ?: "")
                socket.getOutputStream().apply {
                    write("GET $path HTTP/1.1\r\nHost: ${url.host}\r\nUser-Agent: $USER_AGENT\r\nAccept: $accept\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                return read(BufferedInputStream(socket.getInputStream()))
            } finally {
                cut.cancel(false)
            }
        }
    }

    private fun connected(found: List<InetAddress>, port: Int, deadline: Long): Socket {
        var failure: IOException? = null
        for (a in found) {
            if (System.nanoTime() >= deadline) break
            try {
                return connect(InetSocketAddress(a, port), minOf(remainingMillis(deadline), CONNECT_MILLIS))
            } catch (e: IOException) {
                failure = e
            }
        }
        throw failure ?: SocketTimeoutException("no time left to connect")
    }

    /** TLS over [plain], the server's certificate checked to be [host]'s. */
    private fun secured(plain: Socket, host: String): Socket =
        (tls.createSocket(plain, host, 443, true) as SSLSocket).apply {
            sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            startHandshake()
        }

    private fun read(input: InputStream): Response? {
        var status: Int
        var headers: Map<String, String>
        var interim = 0
        do {
            status = STATUS.find(line(input) ?: return null)?.groupValues?.get(1)?.toInt() ?: return null
            headers = headers(input) ?: return null
        } while (status in 100..199 && ++interim <= MAX_INTERIM)
        if (status != 200) return Response(status, headers["location"], null)
        val length = headers["content-length"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: return null }
        val body = when (headers["transfer-encoding"]?.lowercase(Locale.ROOT)) {
            null -> when {
                length == null -> HttpsMarkFetcher.readCapped(input, maxBytes)
                length > maxBytes -> null
                // No further than its length: a server may keep the connection open, though asked to close it.
                else -> input.readNBytes(length.toInt()).also { if (it.size < length) throw IOException("cut short") }
            }
            "chunked" -> chunks(input)
            else -> null
        } ?: return null
        return Response(status, null, body)
    }

    /** The headers up to the empty line, by lower-case name; null when past [MAX_HEADER_BYTES]. */
    private fun headers(input: InputStream): Map<String, String>? {
        val headers = HashMap<String, String>()
        var bytes = 0
        while (true) {
            val l = line(input) ?: return null
            if (l.isEmpty()) return headers
            bytes += l.length
            if (bytes > MAX_HEADER_BYTES) return null
            val colon = l.indexOf(':').takeIf { it > 0 } ?: continue
            headers.merge(l.substring(0, colon).trim().lowercase(Locale.ROOT), l.substring(colon + 1).trim()) { a, b -> "$a, $b" }
        }
    }

    /** A chunked body; null when it is malformed or over [maxBytes]. What follows the last chunk isn't read: the connection ends here. */
    private fun chunks(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = line(input)?.substringBefore(';')?.trim()?.takeIf(CHUNK_SIZE::matches)?.toInt(16) ?: return null
            if (size == 0) return out.toByteArray()
            if (size > maxBytes - out.size()) return null
            val chunk = input.readNBytes(size)
            if (chunk.size < size) throw IOException("cut short")
            out.write(chunk)
            if (line(input)?.isEmpty() != true) return null
        }
    }

    /** A line, CRLF or LF ended; null when past [MAX_HEADER_BYTES]. Throws when the stream ends first: no answer, not a refused one. */
    private fun line(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("cut short")
            if (b == '\n'.code) break
            out.write(b)
            if (out.size() > MAX_HEADER_BYTES) return null
        }
        return out.toString(Charsets.ISO_8859_1).removeSuffix("\r")
    }

    companion object {
        const val MAX_REDIRECTS = 3
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_INTERIM = 5
        private const val CONNECT_MILLIS = 5_000

        /** Says nothing of Mail or its user; some servers refuse a request with none. */
        private const val USER_AGENT = "Java-http-client"
        private val STATUS = Regex("^HTTP/1\\.[01] (\\d{3})(?: .*)?$")
        private val CHUNK_SIZE = Regex("0*[0-9a-fA-F]{1,7}")

        /** Opens a connection to an address, never through a proxy (the system's or Java's). */
        val DIRECT: (InetSocketAddress, Int) -> Socket = { to, ms ->
            val socket = Socket(Proxy.NO_PROXY)
            try {
                socket.connect(to, ms)
                socket
            } catch (e: IOException) {
                socket.close()
                throw e
            }
        }
        val SYSTEM_TLS: SSLSocketFactory by lazy { SSLSocketFactory.getDefault() as SSLSocketFactory }

        private fun remainingMillis(deadline: Long): Int =
            ((deadline - System.nanoTime()) / 1_000_000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    }
}
