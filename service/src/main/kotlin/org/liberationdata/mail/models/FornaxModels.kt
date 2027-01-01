package org.liberationdata.mail.models

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/*
 * [Models] on the Fornax4j server this user's apps share on this computer, found by [ServerDiscovery] (fornax-api's
 * SharedServer), over its OpenAI-shaped HTTP API (Fornax4j's "OpenAI-compatible server" guide):
 *
 *   POST /v1/chat/completions   chat, with response_format json_schema: the reply held to the schema by its grammar
 *   POST /v1/embeddings         vectors, as floats
 *   POST, DELETE /v1/models/<id>/download   has the server download a model, or stop
 *   GET  /health                the devices models run on (for canRun()), and the calls under way (for activity(), with no token)
 *   GET  /v1/models/<id>/estimate   the memory and disk a model would take, before it is downloaded (for canRun())
 *   GET  /v1/models             what the server can run here: each model's id, title and state (for status())
 *
 * Every request carries `Authorization: Bearer <key>` ([FornaxKey]: the discovery file's token), sent only to a server
 * that has just proved it holds that token ([ServerDiscovery.stillRunning], fornax-api's find: before every request, a
 * fresh nonce each time), and `X-Fornax-Priority` ([Priority]). Errors are OpenAI's ({"error": {"message", "type",
 * "param", "code"}}) and become [ModelsException]s. A refused token or a server that stopped answering sends Mail to
 * find the server again; so does [status] with check, which the app's Start Fornax4j and the service's timer call. Only
 * [status] with start may start a server ([Models.status]), and only with the launcher Fornax4j's install names
 * ([ServerDiscovery]): with none, the feature says so.
 */
class FornaxModels(
    private val discovery: ServerDiscovery,
    /** The model for each role, read on every call (preferences.json may change it). */
    private val roles: () -> RoleModels = { RoleModels.DEFAULT },
    /** How long a call may take, by priority (a summary has the longer at either: nobody looks at a spinner for it): a first call may wait for its model to load. */
    private val interactiveWithin: Duration = Duration.ofMinutes(3),
    private val backgroundWithin: Duration = Duration.ofMinutes(15),
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) : Models {
    private val json = jacksonObjectMapper()
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER)
        // Never through a proxy, which the JVM's default selector may name for loopback too: the key stays on this computer.
        .proxy(HttpClient.Builder.NO_PROXY)
        .version(HttpClient.Version.HTTP_1_1)
        .build()

    @Volatile private var found: Found? = null
    @Volatile private var last: ModelsStatus? = null

    /**
     * The server to send the key to: the one found last, once it has attested again (a fresh nonce, before every request
     * that carries the key); else found now (attested as it is found) when none has been looked for yet or the one found
     * failed to attest. One that fails is dropped, and nothing is sent to it.
     */
    private fun server(): FornaxServer = when (val f = found.let { if (it == null || (it is Found.Running && !discovery.stillRunning(it.server))) refind(Start.NEVER) else it }) {
        is Found.Running -> f.server
        is Found.NeedsUpdate -> throw ModelsException.NeedsUpdate()
        is Found.NotRunning -> throw ModelsException.NoServer()
    }

    @Synchronized
    private fun refind(start: Start): Found = discovery.findAndSay(found, start).also {
        found = it
        // Another server may download what the last one refused to (updated, or started with downloads on).
        if (it is Found.Running && it.server.pid != lastPid) {
            refusedDownloads.clear()
            lastPid = it.server.pid
        }
    }

    /** The process of the server found last. */
    private var lastPid: Long? = null

    override fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String, priority: Priority, maxTokens: Int?): Done<JsonNode> {
        require(role != Role.EMBED) { "embed is not a chat role" }
        val model = roles()[role]
        val body = obj().put("model", model).put("stream", false)
            // A model that can think first may do nothing else until its answer is cut off (Qwen3.5).
            .put("enable_thinking", false)
        body.putArray("messages").also { list -> messages.forEach { list.add(message(it)) } }
        body.putObject("response_format").put("type", "json_schema").putObject("json_schema")
            .put("name", name).put("strict", true).set<JsonNode>("schema", schema)
        maxTokens?.let { body.put("max_tokens", it) }
        val res = post("/v1/chat/completions", body, model, priority, long = role == Role.SUMMARY)
        val choice = res.path("choices").path(0)
        if (choice.path("finish_reason").asText() == "length") throw ModelsException.Failed("The answer from $model was cut off before it was complete.")
        val content = choice.path("message").path("content").takeIf { it.isTextual }?.asText()
            ?: throw ModelsException.Failed("$model gave no answer.")
        val parsed = runCatching { json.readTree(content) }.getOrNull()
            ?: throw ModelsException.Failed("The answer from $model wasn’t the JSON asked for.")
        return Done(parsed, nameOf(res.path("model").asText(model)))
    }

    override fun embed(texts: List<String>, priority: Priority): Done<List<FloatArray>> {
        val model = roles()[Role.EMBED]
        if (texts.isEmpty()) return Done(emptyList(), nameOf(model))
        require(texts.none { it.isEmpty() }) { "an empty text has no embedding" }
        val vectors = ArrayList<FloatArray>(texts.size)
        var answered = model
        for (batch in texts.chunked(EMBED_BATCH)) {
            val body = obj().put("model", model).put("encoding_format", "float")
            body.putArray("input").also { a -> batch.forEach(a::add) }
            val res = post("/v1/embeddings", body, model, priority)
            val data = res.path("data").takeIf { it.isArray && it.size() == batch.size }
                ?: throw ModelsException.Failed("$model gave ${res.path("data").size()} vectors for ${batch.size} texts.")
            val byIndex = arrayOfNulls<FloatArray>(batch.size)
            data.forEachIndexed { i, d ->
                val at = d.path("index").takeIf { it.isInt }?.asInt() ?: i
                val e = d.path("embedding")
                if (at !in byIndex.indices || !e.isArray) throw ModelsException.Failed("$model gave a vector Mail couldn’t read.")
                byIndex[at] = FloatArray(e.size()) { k -> e[k].floatValue() }
            }
            byIndex.forEach { vectors += it ?: throw ModelsException.Failed("$model left a text without a vector.") }
            answered = res.path("model").asText(model)
        }
        return Done(vectors, nameOf(answered))
    }

    override fun status(check: Boolean, start: Start): ModelsStatus {
        if (!check && start == Start.NEVER) last?.let { return it }
        val looked = refind(start)
        val installed = discovery.installedVersion()
        val roles = roles()
        val listed: Map<String, JsonNode>? = (looked as? Found.Running)?.let { running ->
            runCatching { listModels(running.server) }.onFailure {
                // Gone between its health and the list: found again on the next check.
                if (it is ModelsException.NoServer) found = null
            }.getOrNull()
        }
        // Gone so: none running, said with neither its version nor a restart, as every part of the status says it.
        val f = if (looked is Found.Running && found !is Found.Running) Found.NotRunning(ServerDiscovery.NOT_RUNNING) else looked
        val status = ModelsStatus(
            state = when (f) {
                is Found.Running -> ModelsStatus.RUNNING
                is Found.NeedsUpdate -> ModelsStatus.NEEDS_UPDATE
                is Found.NotRunning -> ModelsStatus.NOT_RUNNING
            },
            version = (f as? Found.Running)?.server?.version ?: (f as? Found.NotRunning)?.version,
            stuck = (f as? Found.NotRunning)?.stuck?.json,
            launcher = (f as? Found.NotRunning)?.launcher,
            app = (f as? Found.NotRunning)?.app,
            needs = (f as? Found.NotRunning)?.takeIf { it.stuck == Stuck.TOO_OLD }?.let { ServerDiscovery.STARTS_FROM },
            startedByMail = (f as? Found.Running)?.startedByMail == true,
            installed = installed,
            restart = restartable(f, installed),
            roles = Role.entries.map { role ->
                val id = roles[role]
                val entry = listed?.get(id.lowercase())
                val state = entry?.path("state")
                val downloading = state?.path("status")?.asText() == "downloading"
                val loaded = state?.path("status")?.asText() == "loaded"
                // Listed with it only when a download failed, and so not here; one still loaded can be used all the same.
                val failed = state?.takeIf { !loaded }?.path("error")?.path("code")?.takeIf { it.isTextual }?.let { DownloadProblem.of(it.asText()) ?: DownloadProblem.FAILED }
                val available = listed?.let { entry != null && !downloading && failed == null }
                if (available == true || downloading) refusedDownloads.remove(id.lowercase())
                RoleStatus(
                    role = role.json,
                    model = id,
                    title = RoleModels.nameOf(id, entry?.path("title")?.takeIf { it.isTextual }?.asText() ?: titles[id.lowercase()]),
                    available = available,
                    loaded = loaded,
                    bytes = RoleModels.KNOWN_BYTES[id.lowercase()],
                    download = if (downloading) Downloading(state?.path("downloaded_bytes").bytes(), state?.path("total_bytes").bytes()) else null,
                    problem = if (available == false && !downloading) refusedDownloads[id.lowercase()] ?: failed else null,
                )
            },
            checked = clock(),
        )
        last = status
        return status
    }

    /**
     * Whether restarting [f]'s server would bring the one [installed], a later one Mail uses (#752): the one running
     * too old for Mail, or Mail's and just older. One of a newer line, or none, isn't.
     */
    private fun restartable(f: Found, installed: String?): Boolean {
        val running = (f as? Found.Running)?.server?.version ?: (f as? Found.NotRunning)?.version ?: return false
        return installed != null && ServerDiscovery.usable(installed) && ServerDiscovery.later(installed, running)
    }

    override fun activity(): Activity? {
        val server = discovery.running() ?: return null
        val listed = runCatching { send(server, HttpRequest.newBuilder(server.url.resolve("/v1/models")).GET(), "models", Priority.INTERACTIVE, Duration.ofSeconds(10)) }.getOrNull() ?: return null
        fun titled(status: String) = listed.path("data").filter { it.path("state").path("status").asText() == status }
            // By the names people say (models.json's, RoleModels.nameOf), else Fornax4j's title, else the id.
            .map { m -> m.path("id").asText().let { id -> RoleModels.nameOf(id, m.path("title").takeIf { it.isTextual }?.asText()) ?: id } }
        // GET /health's gpu: each device's calls running and parked, of every class. Asked without the token, as the
        // look for the server is: a caller its access policy doesn't let observe the server gets no gpu, and then it isn't known.
        val working = runCatching { health(server) }.getOrNull()?.path("gpu")?.takeIf { it.isObject }?.let { devices ->
            devices.elements().asSequence().sumOf { d -> WORKING.sumOf { d.path(it).asInt(0) } }
        }
        return Activity(titled("loaded"), titled("downloading"), working)
    }

    /** GET /health of [server], with no token. */
    private fun health(server: FornaxServer): JsonNode? {
        val req = HttpRequest.newBuilder(server.url.resolve("/health")).timeout(Duration.ofSeconds(5)).header("Accept", "application/json").GET().build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofByteArray())
        return if (res.statusCode() == 200) json.readTree(res.body()) else null
    }

    private fun JsonNode?.bytes(): Long? = this?.takeIf { it.isIntegralNumber }?.asLong()

    /**
     * Why a download was refused before it began, by the model's id in lower case: Fornax4j's list doesn't say, and still has
     * the failure before it. Until it is asked for again, is here, or another server runs.
     */
    private val refusedDownloads = ConcurrentHashMap<String, DownloadProblem>()

    override fun download(role: Role, cancel: Boolean): ModelsStatus {
        val model = roles()[role]
        refusedDownloads.remove(model.lowercase())
        try {
            val server = server()
            // The id's own characters escaped, but for the slash of an org/name one, which the route has as it is.
            val path = URI(null, null, "/v1/models/$model/download", null).rawPath
            val req = HttpRequest.newBuilder(server.url.resolve(path))
            send(server, if (cancel) req.DELETE() else req.POST(HttpRequest.BodyPublishers.noBody()), model, Priority.INTERACTIVE, Duration.ofSeconds(20))
        } catch (e: ModelsException) {
            // No server is the status's to say; and one that couldn't be stopped is still listed.
            if (!cancel && e !is ModelsException.NoServer && e !is ModelsException.NeedsUpdate)
                refusedDownloads[model.lowercase()] = (e as? ModelsException.NotDownloaded)?.problem ?: DownloadProblem.FAILED
        }
        return status(check = true)
    }

    /**
     * As Fornax4j measured the model, or worked it out from its files. One only `estimated` may take more, and one with
     * no `sized` may come from a Fornax4j that can't tell: unknown. Weighed against the whole budget, not what is free now:
     * another model loaded at the moment doesn't mean this one never fits.
     */
    override fun canRun(role: Role): CanRun {
        val model = roles()[role]
        val unknown = CanRun(CanRun.UNKNOWN, model = model, title = nameOf(model).title)
        return try {
            // Each attested first, as every request with the key is.
            fun get(path: String) = server().let { send(it, HttpRequest.newBuilder(it.url.resolve(path)).GET(), model, Priority.INTERACTIVE, Duration.ofSeconds(10)) }
            val health = get("/health")
            val devices = health.path("devices").map { it.path("type").asText() }
            val at = get("${URI(null, null, "/v1/models/$model/estimate", null).rawPath}?context_length=$CAN_RUN_CONTEXT").path(0)
            val memory = at.path("memory_bytes").bytes()
            val budget = at.path("budget_bytes").bytes()
            val said = unknown.copy(download = at.path("download_bytes").bytes())
            when {
                // Its devices not listed yet, or not for Mail to see.
                devices.isEmpty() -> said
                devices.none { it == "gpu" || it == "integrated_gpu" } -> said.copy(answer = CanRun.NO, why = "gpu")
                at.path("sized").asText() !in setOf("measured", "files") || memory == null || memory < 0 || budget == null -> said
                memory > budget -> said.copy(answer = CanRun.NO, why = "memory")
                !at.path("disk_fits").isBoolean -> said
                !at.path("disk_fits").asBoolean() -> said.copy(answer = CanRun.NO, why = "disk")
                // It downloads for nobody (`--no-download-route`), and the model isn't here: not to be promised.
                health.path("downloads").let { it.isBoolean && !it.asBoolean() } && said.download != 0L -> said
                else -> said.copy(answer = CanRun.YES)
            }.also { sayCanRun("Models: whether this computer can run $model: ${it.answer}${it.why?.let { w -> " ($w)" } ?: ""}; sized ${at.path("sized").asText("not said")}, $memory of $budget bytes") }
        } catch (e: ModelsException) {
            unknown.also { sayCanRun("Models: whether this computer can run $model: unknown; ${e.message}") }
        }
    }

    /** Said when it changes: the first-run screen asks again while it isn't known. */
    private fun sayCanRun(line: String) {
        if (line != saidCanRun) log(line)
        saidCanRun = line
    }

    @Volatile private var saidCanRun: String? = null

    /** Fornax4j's names for models, as GET /v1/models last gave them, by id in lower case. */
    @Volatile private var titles: Map<String, String> = emptyMap()

    private fun nameOf(id: String) = ModelName(id, RoleModels.nameOf(id, titles[id.lowercase()]))

    /** GET /v1/models: every model the server can run here, by id in lower case (aliases are matched in any case). */
    private fun listModels(server: FornaxServer): Map<String, JsonNode> {
        val res = send(server, HttpRequest.newBuilder(server.url.resolve("/v1/models")).GET(), "models", Priority.INTERACTIVE, Duration.ofSeconds(10))
        val all = res.path("data").filter { it.path("id").isTextual }.associateBy { it.path("id").asText().lowercase() }
        titles = all.mapNotNull { (id, m) -> m.path("title").takeIf { it.isTextual }?.asText()?.let { id to it } }.toMap()
        return all
    }

    private fun post(path: String, body: ObjectNode, model: String, priority: Priority, long: Boolean = false): JsonNode {
        val server = server()
        val req = HttpRequest.newBuilder(server.url.resolve(path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)))
        return send(server, req, model, priority, if (long || priority == Priority.BACKGROUND) backgroundWithin else interactiveWithin)
    }

    /** Sends [req] to [server] with its token and [priority], within [within]; interrupting the thread cancels it. */
    private fun send(server: FornaxServer, req: HttpRequest.Builder, model: String, priority: Priority, within: Duration): JsonNode {
        val request = req.timeout(within)
            .header("Authorization", server.key.bearer())
            .header("X-Fornax-Priority", priority.header)
            .header("Accept", "application/json")
            .build()
        val future = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray())
        val res = try {
            future.get(within.toMillis() + 1_000, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            // Cancelled: the request is dropped, and Fornax4j stops the work (a streamed one at once).
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw e
        } catch (e: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            throw ModelsException.Busy("$model took too long.", timedOut = true)
        } catch (e: CancellationException) {
            throw ModelsException.Failed("The request to $model was cancelled.")
        } catch (e: ExecutionException) {
            throw failure(e.cause ?: e, model)
        }
        // 202: a download begun.
        if (res.statusCode() == 200 || res.statusCode() == 202) {
            return runCatching { json.readTree(res.body()) }.getOrNull() ?: throw ModelsException.Failed("Fornax4j gave an answer Mail couldn’t read.")
        }
        throw refused(res.statusCode(), res.body(), res.headers().firstValue("Retry-After").orElse(null), model)
    }

    private fun failure(e: Throwable, model: String): ModelsException = when (e) {
        is HttpTimeoutException -> ModelsException.Busy("$model took too long.", timedOut = true)
        is ConnectException -> {
            // The server has gone: look for it again next time.
            found = null
            ModelsException.NoServer("it stopped answering")
        }
        is IOException -> {
            found = null
            ModelsException.NoServer("the connection was lost")
        }
        else -> ModelsException.Failed("Fornax4j couldn’t be asked (${e.javaClass.simpleName}).")
    }

    /** An error status, as a [ModelsException], by OpenAI's error shape. The server's own message goes to the log only. */
    private fun refused(status: Int, body: ByteArray, retryAfter: String?, model: String): ModelsException {
        val error = runCatching { json.readTree(body).path("error") }.getOrNull()
        val code = error?.path("code")?.asText("").orEmpty()
        val message = error?.path("message")?.asText("").orEmpty()
        log("Models: $model refused, $status${if (code.isEmpty()) "" else " $code"}${if (message.isEmpty()) "" else ": ${message.take(300)}"}")
        return when {
            // Not Mail's token any more: a new server started. Found again next time.
            status == 401 || status == 403 -> { found = null; ModelsException.NoServer("it no longer takes Mail’s key") }
            DownloadProblem.of(code) != null -> ModelsException.NotDownloaded(DownloadProblem.of(code)!!)
            code == "model_not_found" -> ModelsException.NotAvailable(model)
            // No such route: a Fornax4j without this part of the API.
            status == 404 -> ModelsException.Failed("This Fornax4j can’t do what Mail asked; it may need an update.")
            code == "model_not_loaded" -> ModelsException.NotAvailable(model)
            code == "insufficient_memory" -> ModelsException.Busy("there isn’t enough memory free for $model now.")
            status == 429 || code == "server_busy" || (status == 503 && code != "model_failed") ->
                ModelsException.Busy("it has too much to do now${if (retryAfter != null) "; try again in $retryAfter s" else ""}.")
            code == "model_failed" -> ModelsException.Failed("$model failed while it worked.")
            code == "context_length_exceeded" -> ModelsException.TooLong(model)
            else -> ModelsException.Failed("Fornax4j refused the request ($status).")
        }
    }

    private fun obj(): ObjectNode = JsonNodeFactory.instance.objectNode()

    private fun message(m: Message): ObjectNode {
        val node = obj().put("role", m.role)
        if (m.pictures.isEmpty()) return node.put("content", m.text)
        val parts = node.putArray("content")
        parts.addObject().put("type", "text").put("text", m.text)
        m.pictures.forEach { p ->
            parts.addObject().put("type", "image_url").putObject("image_url")
                .put("url", "data:${p.mimeType};base64,${Base64.getEncoder().encodeToString(p.bytes)}")
        }
        return node
    }

    companion object {
        /** Texts per embeddings request (Fornax4j takes up to 2048). */
        const val EMBED_BATCH = 256
        /** Tokens a model must have room for to be offered: Fornax4j's figure before a download covers up to 10,240. */
        const val CAN_RUN_CONTEXT = 8192

        /** GET /health's counts, per device, of the calls under way: running, or parked to let another go first. */
        private val WORKING = listOf("live_running", "interactive_running", "batch_running", "batch_parked", "background_running", "background_parked")
    }
}
