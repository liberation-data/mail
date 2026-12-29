package org.liberationdata.mail.pictures

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Duration
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Mark certificates over https://, from a made-up server on this computer's loopback with a certificate made for the
 * test (good for `bimi.example.org` and `other.example.org`): the fetcher is told each host has a public test address
 * (TEST-NET-3), and its connection there is handed to the made-up server, so nothing reaches the network or DNS.
 */
class HttpsMarkFetcherTest {
    private val server = context.serverSocketFactory.createServerSocket(0, 10, InetAddress.getLoopbackAddress()) as SSLServerSocket
    private val replies = LinkedBlockingQueue<ByteArray>()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val connectedTo = Collections.synchronizedList(mutableListOf<InetSocketAddress>())
    private val asked = Collections.synchronizedList(mutableListOf<String>())
    private val namesAsked = Collections.synchronizedList(mutableListOf<String>())
    /** Whether the server leaves its connection open after answering, as one that ignores `Connection: close` does. */
    @Volatile private var keepsOpen = false
    private val public = InetAddress.getByName("203.0.113.7")

    /** The made-up server's one thread: it may wait for a reply no test gave ([replies]), so it is stopped after each (#731). */
    private val serving = thread(isDaemon = true) {
        while (!server.isClosed) {
            val s = runCatching { server.accept() }.getOrNull() ?: break
            runCatching {
                s.use {
                    val head = StringBuilder()
                    val input = it.getInputStream()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().takeIf { b -> b >= 0 }?.toChar() ?: return@runCatching)
                    requests += head.toString()
                    namesAsked += ((it as SSLSocket).session as ExtendedSSLSession).requestedServerNames.map { n -> (n as SNIHostName).asciiName }
                    it.getOutputStream().write(replies.take())
                    if (keepsOpen) input.read()
                }
            }
        }
    }

    @AfterTest
    fun close() {
        server.close()
        serving.interrupt()
        serving.join(5_000)
    }

    private fun toServer(ms: Int) = Socket().also { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort), ms) }

    private fun fetcher(maxBytes: Int = 100, timeout: Duration = Duration.ofSeconds(10), addresses: (String) -> List<InetAddress> = { listOf(public) }) = HttpsMarkFetcher(
        maxBytes, timeout,
        addresses = { asked += it; addresses(it) },
        connect = { to, ms -> connectedTo += to; toServer(ms) },
        tls = context.socketFactory,
    )

    private fun reply(status: String, headers: String = "", body: String = "") = replies.put("HTTP/1.1 $status\r\n$headers\r\n$body".toByteArray())

    private fun text(f: Fetched) = String(assertIs<Fetched.Got>(f).bytes)

    @Test
    fun `it is fetched from the very address checked, the name looked up once`() {
        reply("200 OK", "Content-Length: 3\r\n", "pem")
        // Asked again, the name would give an address at home.
        val answers = ArrayDeque(listOf(public, InetAddress.getByName("192.168.1.1")))
        assertEquals("pem", text(fetcher { listOf(answers.removeFirst()) }.fetch(URI("https://bimi.example.org/vmc.pem?x=1"))))
        assertEquals(listOf("bimi.example.org"), asked)
        assertEquals(listOf(InetSocketAddress(public, 443)), connectedTo)
        val request = requests.single()
        assertTrue(request.startsWith("GET /vmc.pem?x=1 HTTP/1.1\r\n") && "\r\nHost: bimi.example.org\r\n" in request, request)
        // The TLS handshake names the host too (SNI): a server of many hosts needs it to pick the certificate.
        assertEquals(listOf("bimi.example.org"), namesAsked)
    }

    @Test
    fun `a server without a certificate for the host is never asked, nor one whose certificate isn't trusted`() {
        assertEquals(Fetched.Failed, fetcher().fetch(URI("https://elsewhere.example.org/vmc.pem")))
        val system = HttpsMarkFetcher(addresses = { listOf(public) }, connect = { _, ms -> toServer(ms) })
        assertEquals(Fetched.Failed, system.fetch(URI("https://bimi.example.org/vmc.pem")))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `a redirect goes to another https host, its address checked too, and nowhere else`() {
        reply("302 Found", "Location: https://other.example.org/moved.pem\r\n")
        reply("200 OK", "", "pem")
        assertEquals("pem", text(fetcher().fetch(URI("https://bimi.example.org/vmc.pem"))))
        assertEquals(listOf("bimi.example.org", "other.example.org"), asked)
        assertTrue("\r\nHost: other.example.org\r\n" in requests[1])

        for (to in listOf("http://bimi.example.org/vmc.pem", "https://bimi.example.org:8443/vmc.pem", "https://192.0.2.1/vmc.pem")) {
            reply("301 Moved", "Location: $to\r\n")
            assertEquals(Fetched.Refused, fetcher().fetch(URI("https://bimi.example.org/vmc.pem")), to)
        }
        connectedTo.clear()
        reply("302 Found", "Location: https://other.example.org/moved.pem\r\n")
        val home = fetcher { listOf(if (it == "other.example.org") InetAddress.getByName("192.168.1.1") else public) }
        assertEquals(Fetched.Refused, home.fetch(URI("https://bimi.example.org/vmc.pem")))
        assertEquals(1, connectedTo.size)

        repeat(4) { reply("302 Found", "Location: /again.pem\r\n") }
        assertEquals(Fetched.Refused, fetcher().fetch(URI("https://bimi.example.org/vmc.pem")))
        assertTrue(replies.isEmpty())
    }

    @Test
    fun `a chunked answer is put together, and refused when too large or malformed, failed when cut short`() {
        fun chunked(body: String, maxBytes: Int = 100): Fetched {
            reply("200 OK", "Transfer-Encoding: chunked\r\n", body)
            return fetcher(maxBytes).fetch(URI("https://bimi.example.org/vmc.pem"))
        }
        assertEquals("abcdefghijkl", text(chunked("3\r\nabc\r\n9;x=y\r\ndefghijkl\r\n0\r\n\r\n")))
        assertEquals("abc", text(chunked("00000003\r\nabc\r\n00000000\r\n\r\n")))
        assertEquals(Fetched.Refused, chunked("3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n", maxBytes = 5))
        for (bad in listOf("-1\r\n", "7fffffffff\r\n", "\r\n", "2\r\nabc\r\n0\r\n\r\n")) assertEquals(Fetched.Refused, chunked(bad), bad)
        assertEquals(Fetched.Failed, chunked("9\r\nabc"))
        assertEquals(Fetched.Failed, chunked("3\r\nabc\r\n"))
        reply("200 OK", "Transfer-Encoding: gzip, chunked\r\n", "0\r\n\r\n")
        assertEquals(Fetched.Refused, fetcher().fetch(URI("https://bimi.example.org/vmc.pem")))
    }

    @Test
    fun `an answer is whole at its length, though the server keeps the connection open`() {
        keepsOpen = true
        reply("200 OK", "Content-Length: 3\r\n", "pem")
        assertEquals("pem", text(fetcher(timeout = Duration.ofSeconds(3)).fetch(URI("https://bimi.example.org/vmc.pem"))))
        // No length given: cut at the time given, what came so far isn't taken for the whole.
        reply("200 OK", "", "pem")
        assertEquals(Fetched.Failed, fetcher(timeout = Duration.ofSeconds(1)).fetch(URI("https://bimi.example.org/vmc.pem")))
    }

    @Test
    fun `a connection closed before the answer's headers end is failed, so tried again sooner, and headers that make no sense or never end are refused`() {
        for (cut in listOf("", "HTTP/1.1 20", "HTTP/1.1 200 OK\r\nContent-Le")) {
            replies.put(cut.toByteArray())
            assertEquals(Fetched.Failed, fetcher().fetch(URI("https://bimi.example.org/vmc.pem")), cut)
        }
        reply("200 OK", "Content-Length: -1\r\n", "pem")
        assertEquals(Fetched.Refused, fetcher().fetch(URI("https://bimi.example.org/vmc.pem")))
        // Headers without end: refused.
        reply("200 OK", "X: ${"x".repeat(20_000)}\r\n")
        assertEquals(Fetched.Refused, fetcher().fetch(URI("https://bimi.example.org/vmc.pem")))
        reply("200 OK", "X: y\r\n".repeat(5_000))
        assertEquals(Fetched.Refused, fetcher().fetch(URI("https://bimi.example.org/vmc.pem")))
    }

    @Test
    fun `asked too often is failed, so tried again sooner, and not taken for having none`() {
        for (status in listOf("429 Too Many Requests", "408 Request Timeout", "503 Service Unavailable")) {
            reply(status)
            assertEquals(Fetched.Failed, fetcher().fetch(URI("https://bimi.example.org/vmc.pem")), status)
        }
        reply("404 Not Found")
        assertEquals(Fetched.Refused, fetcher().fetch(URI("https://bimi.example.org/vmc.pem")))
    }

    @Test
    fun `an interim answer is passed over, and an address that doesn't connect for the next`() {
        replies.put("HTTP/1.1 103 Early Hints\r\nLink: </x>\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\npem".toByteArray())
        val second = InetAddress.getByName("203.0.113.8")
        val fetcher = HttpsMarkFetcher(
            addresses = { listOf(public, second) },
            connect = { to, ms -> connectedTo += to; if (to.address == public) throw java.net.ConnectException("refused") else toServer(ms) },
            tls = context.socketFactory,
        )
        assertEquals("pem", text(fetcher.fetch(URI("https://bimi.example.org/vmc.pem"))))
        assertEquals(listOf(public, second), connectedTo.map { it.address })
    }

    @Test
    fun `a server that says nothing is let go of at the time given, in the handshake too`() {
        val started = System.nanoTime()
        // Asked, it never replies.
        assertEquals(Fetched.Failed, fetcher(timeout = Duration.ofMillis(700)).fetch(URI("https://bimi.example.org/vmc.pem")))
        java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { mute ->
            val fetcher = HttpsMarkFetcher(
                timeout = Duration.ofMillis(700), addresses = { listOf(public) }, tls = context.socketFactory,
                connect = { _, ms -> Socket().also { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), mute.localPort), ms) } },
            )
            assertEquals(Fetched.Failed, fetcher.fetch(URI("https://bimi.example.org/vmc.pem")))
        }
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(20))
    }

    @Test
    fun `a server that sends its handshake a byte at a time is let go of at the time given`() {
        java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { slow ->
            // The start of a 16 KB handshake record, then a byte every 50 ms for 30 s: no single read waits long.
            thread(isDaemon = true) {
                runCatching {
                    slow.accept().use {
                        val out = it.getOutputStream()
                        out.write(byteArrayOf(0x16, 3, 3, 0x40, 0))
                        repeat(600) { out.write(0); Thread.sleep(50) }
                    }
                }
            }
            val fetcher = HttpsMarkFetcher(
                timeout = Duration.ofMillis(700), addresses = { listOf(public) }, tls = context.socketFactory,
                connect = { _, ms -> Socket().also { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), slow.localPort), ms) } },
            )
            val started = System.nanoTime()
            assertEquals(Fetched.Failed, fetcher.fetch(URI("https://bimi.example.org/vmc.pem")))
            assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(15))
        }
    }

    companion object {
        /** TLS with one certificate, made by the JDK's keytool for this run, that the server holds and the client trusts. */
        private val context: SSLContext by lazy {
            val dir = Files.createTempDirectory("mark-fetch-tls")
            val file = dir.resolve("tls.p12")
            try {
                val made = ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "tls", "-keyalg", "EC", "-groupname", "secp256r1",
                    "-dname", "CN=bimi.example.org", "-ext", "san=dns:bimi.example.org,dns:other.example.org", "-validity", "2",
                    "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass", "made-up",
                ).redirectErrorStream(true).start()
                val said = made.inputStream.readAllBytes().decodeToString()
                check(made.waitFor() == 0) { said }
                val keys = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(file).use { load(it, "made-up".toCharArray()) } }
                val trusted = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("tls", keys.getCertificate("tls")) }
                SSLContext.getInstance("TLS").apply {
                    init(
                        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, "made-up".toCharArray()) }.keyManagers,
                        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }.trustManagers,
                        null,
                    )
                }
            } finally {
                Files.deleteIfExists(file)
                Files.deleteIfExists(dir)
            }
        }
    }
}
