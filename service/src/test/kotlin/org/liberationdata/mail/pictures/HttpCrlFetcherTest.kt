package org.liberationdata.mail.pictures

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.time.Duration
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * CRLs over http://, from a made-up server on this computer's loopback: the fetcher is told the CA's host has a
 * public test address (TEST-NET-3), and its connection to that address is handed to the made-up server, so nothing
 * reaches the network or DNS.
 */
class HttpCrlFetcherTest {
    private val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    private val replies = LinkedBlockingQueue<ByteArray>()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val connectedTo = Collections.synchronizedList(mutableListOf<InetSocketAddress>())
    private val public = InetAddress.getByName("203.0.113.7")

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                s.use {
                    val head = StringBuilder()
                    val input = it.getInputStream()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().takeIf { b -> b >= 0 }?.toChar() ?: break)
                    requests += head.toString()
                    it.getOutputStream().write(replies.take())
                }
            }
        }
    }

    @AfterTest
    fun close() = server.close()

    private fun fetcher(addresses: List<InetAddress> = listOf(public), maxBytes: Int = HttpCrlFetcher.MAX_BYTES) = HttpCrlFetcher(
        maxBytes = maxBytes,
        timeout = Duration.ofSeconds(5),
        addresses = { addresses },
        connect = { to, ms -> connectedTo += to; Socket().also { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort), ms) } },
    )

    private fun reply(status: String, headers: String = "", body: ByteArray = ByteArray(0)) =
        replies.put("HTTP/1.1 $status\r\n$headers\r\n".toByteArray() + body)

    @Test
    fun `a CRL is fetched over http, from the address that was checked`() {
        val crl = ByteArray(1000) { it.toByte() }
        reply("200 OK", "Content-Length: 1000\r\n", crl)
        val got = fetcher().fetch(URI("http://crl.example.org/ca1.crl?x=1"))
        assertIs<Fetched.Got>(got)
        assertContentEquals(crl, got.bytes)
        assertEquals(listOf(InetSocketAddress(public, 80)), connectedTo)
        val request = requests.single()
        assertTrue(request.startsWith("GET /ca1.crl?x=1 HTTP/1.0\r\n") && "\r\nHost: crl.example.org\r\n" in request, request)
        // No length given: read to the end.
        reply("200 OK", "", crl)
        assertContentEquals(crl, (fetcher().fetch(URI("http://crl.example.org/ca1.crl")) as Fetched.Got).bytes)
    }

    @Test
    fun `a local address, another scheme or port, or an address for a host - refused, never connected`() {
        for (local in listOf("127.0.0.1", "192.168.1.1", "100.64.0.1", "::1")) {
            assertEquals(Fetched.Refused, fetcher(listOf(InetAddress.getByName(local))).fetch(URI("http://crl.example.org/ca1.crl")), local)
        }
        // One local address among public ones is enough.
        assertEquals(Fetched.Refused, fetcher(listOf(public, InetAddress.getByName("10.0.0.1"))).fetch(URI("http://crl.example.org/ca1.crl")))
        for (url in listOf("https://crl.example.org/ca1.crl", "http://crl.example.org:8080/ca1.crl", "http://192.0.2.1/ca1.crl", "http://u@crl.example.org/ca1.crl", "ftp://crl.example.org/ca1.crl")) {
            assertEquals(Fetched.Refused, fetcher().fetch(URI(url)), url)
        }
        assertTrue(connectedTo.isEmpty())
    }

    @Test
    fun `a redirect is followed only on the same host`() {
        reply("302 Found", "Location: /moved.crl\r\n")
        reply("200 OK", "Content-Length: 3\r\n", byteArrayOf(1, 2, 3))
        assertIs<Fetched.Got>(fetcher().fetch(URI("http://crl.example.org/ca1.crl")))
        assertTrue(requests[1].startsWith("GET /moved.crl "))
        for (to in listOf("http://other.example.org/ca1.crl", "https://crl.example.org/ca1.crl", "http://crl.example.org:8080/ca1.crl")) {
            reply("301 Moved", "Location: $to\r\n")
            assertEquals(Fetched.Refused, fetcher().fetch(URI("http://crl.example.org/ca1.crl")), to)
        }
    }

    @Test
    fun `too large, chunked, an error, or no answer - refused or failed`() {
        reply("200 OK", "Content-Length: 11\r\n", ByteArray(11))
        assertEquals(Fetched.Refused, fetcher(maxBytes = 10).fetch(URI("http://crl.example.org/ca1.crl")))
        reply("200 OK", "", ByteArray(11))
        assertEquals(Fetched.Refused, fetcher(maxBytes = 10).fetch(URI("http://crl.example.org/ca1.crl")))
        reply("200 OK", "Transfer-Encoding: chunked\r\n", "3\r\nabc\r\n0\r\n\r\n".toByteArray())
        assertEquals(Fetched.Refused, fetcher().fetch(URI("http://crl.example.org/ca1.crl")))
        reply("404 Not Found")
        assertEquals(Fetched.Refused, fetcher().fetch(URI("http://crl.example.org/ca1.crl")))
        reply("503 Busy")
        assertEquals(Fetched.Failed, fetcher().fetch(URI("http://crl.example.org/ca1.crl")))
        // Cut short of its length.
        reply("200 OK", "Content-Length: 100\r\n", ByteArray(10))
        assertEquals(Fetched.Failed, fetcher().fetch(URI("http://crl.example.org/ca1.crl")))
        val unresolved = HttpCrlFetcher(addresses = { throw java.net.UnknownHostException(it) }, connect = { _, _ -> error("never") })
        assertEquals(Fetched.Failed, unresolved.fetch(URI("http://crl.example.org/ca1.crl")))
    }

    @Test
    fun `CRL URLs are read from a certificate's distribution points, http only`() {
        val ca = TestMarks()
        assertEquals(listOf(URI(TestMarks.INTER_CRL)), Crls.urls(MarkCertificates.parse(ca.pem())!!.first()))
        assertEquals(listOf(URI(TestMarks.ROOT_CRL)), Crls.urls(ca.intermediate))
        assertEquals(emptyList(), Crls.urls(ca.root))
        assertEquals(emptyList(), Crls.urls(MarkCertificates.parse(ca.pem(crl = "https://crl.example.org/ca1.crl"))!!.first()))
    }
}
