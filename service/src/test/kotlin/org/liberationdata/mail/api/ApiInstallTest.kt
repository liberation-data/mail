package org.liberationdata.mail.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.models.install.FornaxInstall
import org.liberationdata.mail.models.install.StandInInstaller
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** /api/models/install: the offer to install Fornax4j, and only Mail's own window installing it. */
class ApiInstallTest {
    private val dir = Files.createTempDirectory("api-install")
    private val store = MailStore(dir.resolve("mail.db"))
    private val json = jacksonObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val installer = StandInInstaller()
    private val servers = mutableListOf<ApiServer>()
    private fun serve(install: FornaxInstall?): Int = ServerSocket(0).use { it.localPort }.also { port ->
        servers += ApiServer(store, null, port, secret = "s".repeat(64), install = install, log = {}).also { it.start() }
    }
    private val port = serve(FornaxInstall(installer, running = { false }))

    @AfterTest
    fun stop() {
        servers.forEach { it.stop() }
        store.close()
        dir.toFile().deleteRecursively()
    }

    private fun call(method: String, body: String? = null, secret: Boolean = true, type: String = "application/json", at: Int = port): Pair<Int, JsonNode> {
        val req = HttpRequest.newBuilder(URI("http://127.0.0.1:$at/api/models/install")).method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) req.header("Content-Type", type)
        if (secret) req.header("X-Mail-Secret", "s".repeat(64))
        val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readTree(res.body())
    }

    @Test
    fun `offered, installed and cancelled`() {
        assertEquals(409, call("POST", """{"version":"0.5.0"}""").first, "not looked at yet")
        val (status, offered) = call("GET", secret = false)
        assertEquals(200 to "offered", status to offered.path("state").asText())
        assertEquals("0.5.0", offered.path("offer").path("version").asText())
        val (started, installing) = call("POST", """{"version":"0.5.0"}""")
        assertEquals(200 to "installing", started to installing.path("state").asText())
        assertEquals("offered", call("DELETE").second.path("state").asText())
        assertEquals(1, installer.cancelled.get())
    }

    @Test
    fun `only the window installs, and only what it says`() {
        call("GET")
        assertEquals(403, call("POST", """{"version":"0.5.0"}""", secret = false).first)
        assertEquals(403, call("DELETE", secret = false).first)
        assertEquals(415, call("POST", """{"version":"0.5.0"}""", type = "text/plain").first)
        for (body in listOf("", "{", "{}", """{"version":5}""")) assertEquals(400, call("POST", body).first, body)
        assertEquals(409, call("POST", """{"version":"9.9.9"}""").first)
        assertEquals(405, call("PUT", "{}").first)
        assertEquals(0, installer.installs.get())
    }

    @Test
    fun `a Mail that can install none offers none`() {
        val none = serve(null)
        assertEquals("none", call("GET", at = none).second.path("state").asText())
        assertEquals(404, call("POST", """{"version":"0.5.0"}""", at = none).first)
    }
}
