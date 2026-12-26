package org.liberationdata.mail.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.models.Done
import org.liberationdata.mail.models.Message
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.ModelsStatus
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.models.Role
import org.liberationdata.mail.models.RoleStatus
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
import kotlin.test.assertNull

/** GET /api/models: the models' status for Settings › On-device AI, with no account needed. */
class ApiModelsTest {
    private val dir = Files.createTempDirectory("api-models")
    private val store = MailStore(dir.resolve("mail.db"))
    private val http = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()
    /** Each status asked: whether to look again, and whether a server may be started. */
    private val checks = mutableListOf<Pair<Boolean, Boolean>>()

    private val models = object : Models {
        override fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String, priority: Priority, maxTokens: Int?): Done<JsonNode> = error("not here")
        override fun embed(texts: List<String>, priority: Priority): Done<List<FloatArray>> = error("not here")
        override fun status(check: Boolean, start: Boolean): ModelsStatus {
            checks += check to start
            return ModelsStatus(
                if (check) ModelsStatus.RUNNING else ModelsStatus.NOT_RUNNING,
                if (check) "0.4.5" else null,
                listOf(RoleStatus("summary", "qwen3-4b", "Qwen3 4B Instruct 2507", available = true, loaded = false),
                    RoleStatus("embed", "qwen3-embedding-0.6b", null, available = if (check) false else null, loaded = false)),
                checked = 1234,
                startedByMail = start,
            )
        }
    }

    private val servers = mutableListOf<ApiServer>()
    private fun serve(models: Models?): Int {
        val port = ServerSocket(0).use { it.localPort }
        servers += ApiServer(store, null, port, models = models).also { it.start() }
        return port
    }

    private fun get(port: Int, path: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString())

    @AfterTest
    fun stop() {
        servers.forEach { it.stop() }
        store.close()
    }

    @Test
    fun `gives the status as found last, or found again (and Fornax4j started if installed) with check=1, before any account is signed in`() {
        val port = serve(models)
        val last = get(port, "/api/models")
        assertEquals(200, last.statusCode())
        val body = json.readTree(last.body())
        assertEquals("not-running", body.path("state").asText())
        assertEquals("qwen3-4b", body.path("roles")[0].path("model").asText())
        assertEquals("Qwen3 4B Instruct 2507", body.path("roles")[0].path("title").asText())
        assertEquals(true, body.path("roles")[0].path("available").asBoolean())
        assertEquals(true, body.path("roles")[1].path("available").isNull)
        val checked = json.readTree(get(port, "/api/models?check=1").body())
        assertEquals("running", checked.path("state").asText())
        assertEquals("0.4.5", checked.path("version").asText())
        assertEquals(false, checked.path("roles")[1].path("available").asBoolean())
        // Check again looks again, and may start Fornax4j with the launcher its install names.
        assertEquals(listOf(false to false, true to true), checks)
        assertEquals(true, checked.path("startedByMail").asBoolean())
        // Only what the app shows: no token, no URL.
        assertEquals(setOf("state", "version", "roles", "checked", "startedByMail"), checked.fieldNames().asSequence().toSet())
    }

    @Test
    fun `a service without models says so`() {
        val res = get(serve(null), "/api/models")
        assertEquals(404, res.statusCode())
        assertNull(json.readTree(res.body()).get("state"))
    }
}
