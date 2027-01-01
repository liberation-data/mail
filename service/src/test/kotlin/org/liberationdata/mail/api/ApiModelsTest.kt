package org.liberationdata.mail.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.models.CanRun
import org.liberationdata.mail.models.Done
import org.liberationdata.mail.models.FornaxRestart
import org.liberationdata.mail.models.ServerDiscovery
import org.liberationdata.mail.models.DownloadProblem
import org.liberationdata.mail.models.Downloading
import org.liberationdata.mail.models.Message
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.ModelsStatus
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.models.Role
import org.liberationdata.mail.models.RoleStatus
import org.liberationdata.mail.models.Start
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

/** GET /api/models and POST /api/models/check: the models' status for Settings › On-device AI, with no account needed. */
class ApiModelsTest {
    private val dir = Files.createTempDirectory("api-models")
    private val store = MailStore(dir.resolve("mail.db"))
    private val http = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()
    /** Each status asked: whether to look again, and whether a server may be started. */
    private val checks = mutableListOf<Pair<Boolean, Start>>()

    private val models = object : Models {
        override fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String, priority: Priority, maxTokens: Int?): Done<JsonNode> = error("not here")
        override fun embed(texts: List<String>, priority: Priority): Done<List<FloatArray>> = error("not here")
        override fun status(check: Boolean, start: Start): ModelsStatus {
            checks += check to start
            return ModelsStatus(
                if (check) ModelsStatus.RUNNING else ModelsStatus.NOT_RUNNING,
                if (check) "0.4.5" else null,
                listOf(RoleStatus("summary", "qwen3-4b", "Qwen3 4B Instruct 2507", available = true, loaded = false),
                    RoleStatus("embed", "qwen3-embedding-0.6b", null, available = if (check) false else null, loaded = false)),
                checked = 1234,
                startedByMail = start == Start.ALLOWED,
                stuck = if (check) null else "too-old",
                needs = if (check) null else "0.4.11",
            )
        }
        override fun canRun(role: Role) = if (role == Role.SUMMARY) CanRun(CanRun.NO, "disk", "gemma4-e4b-q4", null, 100) else null
        override fun download(role: Role, cancel: Boolean): ModelsStatus {
            downloads += role to cancel
            return ModelsStatus(ModelsStatus.RUNNING, "0.4.5", listOf(
                RoleStatus("summary", "qwen3-4b", null, available = false, loaded = false, bytes = 100, download = if (cancel) null else Downloading(40, null), problem = if (cancel) DownloadProblem.NO_SPACE else null),
            ), checked = 1234)
        }
    }

    /** Each download asked for, or stopped. */
    private val downloads = mutableListOf<Pair<Role, Boolean>>()

    private val servers = mutableListOf<ApiServer>()
    private fun serve(models: Models?): Int {
        val port = ServerSocket(0).use { it.localPort }
        servers += ApiServer(store, null, port, models = models, secret = SECRET).also { it.start() }
        return port
    }

    private fun get(port: Int, path: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString())

    private fun post(port: Int, path: String, secret: String?): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).POST(HttpRequest.BodyPublishers.noBody())
            .apply { secret?.let { header("X-Mail-Secret", it) } }.build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    @AfterTest
    fun stop() {
        servers.forEach { it.stop() }
        store.close()
    }

    @Test
    fun `whether this computer can run a role's model needs no secret, and is 404 for a role that isn't one (#706)`() {
        val port = serve(models)
        val said = get(port, "/api/models/can-run/summary")
        assertEquals(200, said.statusCode())
        val body = jacksonObjectMapper().readTree(said.body())
        assertEquals(listOf("no", "disk", "gemma4-e4b-q4", "100"), listOf("answer", "why", "model", "download").map { body.path(it).asText() })
        assertEquals(404, get(port, "/api/models/can-run/nonsense").statusCode())
        assertEquals(404, get(serve(null), "/api/models/can-run/summary").statusCode())
        assertEquals(emptyList(), downloads)
    }

    @Test
    fun `gives the status as found last, or found again with check=1, before any account is signed in`() {
        val port = serve(models)
        val last = get(port, "/api/models")
        assertEquals(200, last.statusCode())
        val body = json.readTree(last.body())
        assertEquals("not-running", body.path("state").asText())
        assertEquals("too-old" to "0.4.11", body.path("stuck").asText() to body.path("needs").asText())
        assertEquals("qwen3-4b", body.path("roles")[0].path("model").asText())
        assertEquals("Qwen3 4B Instruct 2507", body.path("roles")[0].path("title").asText())
        assertEquals(true, body.path("roles")[0].path("available").asBoolean())
        assertEquals(true, body.path("roles")[1].path("available").isNull)
        val checked = json.readTree(get(port, "/api/models?check=1").body())
        assertEquals("running", checked.path("state").asText())
        assertEquals("0.4.5", checked.path("version").asText())
        assertEquals(false, checked.path("roles")[1].path("available").asBoolean())
        // A GET, which any web page can make, looks again but never starts Fornax4j.
        assertEquals(listOf(false to Start.NEVER, true to Start.NEVER), checks)
        // Only what the app shows: no token, no URL.
        assertEquals(setOf("state", "version", "roles", "checked", "startedByMail", "stuck", "needs", "installed", "restart", "launcher", "app"), checked.fieldNames().asSequence().toSet())
    }

    @Test
    fun `Check again, with the app's secret only, looks again and may start Fornax4j with the launcher its install names`() {
        val port = serve(models)
        assertEquals(403, post(port, "/api/models/check", null).statusCode())
        assertEquals(403, post(port, "/api/models/check", "not-it").statusCode())
        assertEquals(emptyList(), checks)
        val res = post(port, "/api/models/check", SECRET)
        assertEquals(200, res.statusCode())
        assertEquals(listOf(true to Start.ALLOWED), checks)
        val checked = json.readTree(res.body())
        assertEquals("running", checked.path("state").asText())
        assertEquals(true, checked.path("startedByMail").asBoolean())
        assertEquals(404, post(serve(null), "/api/models/check", SECRET).statusCode())
    }

    @Test
    fun `a model's download is asked for, and stopped, with the app's secret only (#687)`() {
        val port = serve(models)
        fun ask(method: String, role: String, secret: String?) = http.send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/models/download/$role")).method(method, HttpRequest.BodyPublishers.noBody())
                .apply { secret?.let { header("X-Mail-Secret", it) } }.build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        for (method in listOf("POST", "DELETE")) for (secret in listOf(null, "not-it")) assertEquals(403, ask(method, "summary", secret).statusCode())
        assertEquals(404, ask("POST", "songs", SECRET).statusCode())
        assertEquals(emptyList(), downloads)
        val begun = json.readTree(ask("POST", "summary", SECRET).body()).path("roles")[0]
        assertEquals("""{"done":40,"total":null}""", begun.path("download").toString())
        assertEquals(100, begun.path("bytes").asInt())
        assertEquals(true, begun.path("problem").isNull)
        // A problem in the page's words for it.
        assertEquals("no-space", json.readTree(ask("DELETE", "summary", SECRET).body()).path("roles")[0].path("problem").asText())
        assertEquals(listOf(Role.SUMMARY to false, Role.SUMMARY to true), downloads)
    }

    @Test
    fun `Restart, with the app's secret only, is refused when none is offered, and a look says none (#752)`() {
        val port = ServerSocket(0).use { it.localPort }
        // A data directory of the test's own, with no server: nothing real is looked at or stopped.
        val restart = FornaxRestart(models, ServerDiscovery(dataDir = dir.resolve("fornax"), mayStart = false))
        servers += ApiServer(store, null, port, models = models, restart = restart, secret = SECRET).also { it.start() }
        assertEquals(403, post(port, "/api/models/restart", null).statusCode())
        assertEquals(403, post(port, "/api/models/restart", "not-it").statusCode())
        assertEquals(emptyList(), checks)
        assertEquals(409, post(port, "/api/models/restart", SECRET).statusCode())
        val look = json.readTree(get(port, "/api/models/restart?offer=1").body())
        assertEquals("none", look.path("state").asText())
        assertEquals("none", json.readTree(get(serve(models), "/api/models/restart").body()).path("state").asText())
        assertEquals(404, post(serve(models), "/api/models/restart", SECRET).statusCode())
    }

    @Test
    fun `a service without models says so`() {
        val res = get(serve(null), "/api/models")
        assertEquals(404, res.statusCode())
        assertNull(json.readTree(res.body()).get("state"))
    }

    private companion object {
        const val SECRET = "the-app-secret-for-this-run"
    }
}
