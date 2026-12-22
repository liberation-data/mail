package org.liberationdata.mail.net

import org.liberationdata.mail.pictures.SystemTxtResolver
import org.liberationdata.mail.pictures.TxtAnswer
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** That the guard is in place (#323). Were it not, nothing here would reach anyone either: a name ending in .invalid is no one's (RFC 2606). */
class ThisComputerOnlyTest {
    /** Asking for [name] with [work] fails, and by the guard: the network is never asked. */
    private fun refused(name: String, work: (String) -> Unit) {
        assertFailsWith<java.io.IOException>(name) { work(name) }
        assertTrue(name in ThisComputerOnly.refused, "Not refused by the guard: $name")
    }

    private fun get(url: String): Int =
        HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()
            .send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.discarding()).statusCode()

    @Test
    fun `no other computer is reached by its name, whichever client asks`() {
        // A name each: Java remembers one it couldn't look up.
        refused("name.invalid") { InetAddress.getByName(it) }
        refused("socket.invalid") { Socket(it, 993).close() }
        refused("url.invalid") { (URI("http://$it/").toURL().openConnection() as HttpURLConnection).responseCode }
        refused("http.invalid") { get("http://$it/") }
        // Its name asked for by its number (kept for documentation, RFC 5737): Java gives the number back.
        assertEquals("192.0.2.1", InetAddress.getByName("192.0.2.1").canonicalHostName)
        assertTrue("192.0.2.1" in ThisComputerOnly.refused)
        assertEquals<TxtAnswer>(TxtAnswer.Failed, SystemTxtResolver().txt("txt.invalid"))
    }

    @Test
    fun `this computer is reached`() {
        ServerSocket(0, 2, InetAddress.getLoopbackAddress()).use { server ->
            for (host in listOf("127.0.0.1", "localhost")) Socket(host, server.localPort).use { assertTrue(it.isConnected) }
        }
    }
}
