package org.liberationdata.mail.models

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * FornaxModels against a made-up Fornax4j server, found through fornax-api in a temp data directory: never a real model
 * or server (see ServerDiscoveryTest for how the tests keep fornax-api off the real ones).
 */
class FornaxModelsTest {
    private val json = jacksonObjectMapper()
    private val dir: Path = Files.createTempDirectory("fornax-models")
    /** The version the made-up server says it is, in GET /v1/info. */
    @Volatile private var version = "0.4.11"
    private val token = "tok_SECRET_never_logged_0123456789abcdefghijk"
    private val logs = ConcurrentLinkedQueue<String>()

    /** Each request the fake server took: method, path, Authorization, X-Fornax-Priority, body, and whether it was a challenge. */
    data class Asked(val method: String, val path: String, val auth: String?, val priority: String?, val body: JsonNode?, val challenge: Boolean = false)
    private val attestor = FakeAttestor(token)
    /** Whether the fake answers the attestation (false: another program has the port). */
    @Volatile private var attesting = true
    private val asked = ConcurrentLinkedQueue<Asked>()
    /** Each X-Desk-Challenge the fake was sent. */
    private val challenges = ConcurrentLinkedQueue<String>()
    /** The answer for a path; default answers below. */
    @Volatile private var answer: (HttpExchange, Asked) -> Pair<Int, String>? = { _, _ -> null }

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newVirtualThreadPerTaskExecutor()
        createContext("/") { ex ->
            try {
                val bytes = ex.requestBody.readAllBytes()
                val a = Asked(ex.requestMethod, ex.requestURI.path, ex.requestHeaders.getFirst("Authorization"), ex.requestHeaders.getFirst("X-Fornax-Priority"),
                    if (bytes.isEmpty()) null else json.readTree(bytes), ex.requestHeaders.getFirst("X-Desk-Challenge") != null)
                asked += a
                ex.requestHeaders.getFirst("X-Desk-Challenge")?.let { challenges += it }
                // fornax-server answers a challenge on any response, before the key is checked.
                if (attesting) attestor.answer(ex.requestHeaders)?.let { ex.responseHeaders.add("X-Desk-Attestation", it) }
                val (status, body) = when {
                    a.path == "/health" && a.auth == null -> 200 to """{"status": "ok"}"""
                    a.auth != "Bearer $token" -> 401 to """{"error": {"message": "a key is needed", "type": "invalid_request_error", "param": null, "code": "invalid_api_key"}}"""
                    else -> answer(ex, a) ?: defaultAnswer(a)
                }
                val out = body.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(status, if (out.isEmpty()) -1 else out.size.toLong())
                if (out.isNotEmpty()) ex.responseBody.write(out)
            } catch (_: Exception) {
            } finally {
                ex.close()
            }
        }
        start()
    }
    private val port = server.address.port

    private fun defaultAnswer(a: Asked): Pair<Int, String> = when (a.path) {
        "/health" -> 200 to """{"status": "ok"}"""
        "/v1/info" -> 200 to """{"version": "$version"}"""
        "/v1/models" -> 200 to """{"object": "list", "data": [
            {"id": "gemma4-e4b-q4", "title": "gemma-4-E4B-it", "kind": "chat", "state": {"status": "loaded"}, "capabilities": ["chat"]},
            {"id": "qwen3-embedding-0.6b", "title": "Qwen3 Embedding 0.6b", "kind": "embedding", "state": {"status": "not_loaded"}, "unknownField": 1},
            {"id": "qwen3-vl-4b", "kind": "chat", "state": {"status": "downloading"}}]}"""
        "/v1/chat/completions" -> 200 to json.writeValueAsString(mapOf(
            "id" to "c1", "object" to "chat.completion", "model" to a.body!!.path("model").asText(),
            "choices" to listOf(mapOf("index" to 0, "finish_reason" to "stop", "message" to mapOf("role" to "assistant", "content" to """{"subject": "Lunch moves to Friday"}""")))))
        "/v1/embeddings" -> {
            val input = a.body!!.path("input")
            // Answered out of order, by index, as a server may.
            val data = (0 until input.size()).reversed().map { i -> mapOf("object" to "embedding", "index" to i, "embedding" to listOf(i.toFloat(), input[i].asText().length.toFloat())) }
            200 to json.writeValueAsString(mapOf("object" to "list", "model" to a.body.path("model").asText(), "data" to data))
        }
        else -> 404 to """{"error": {"message": "not found", "type": "invalid_request_error", "param": null, "code": null}}"""
    }

    /** This machine's discovery file in [dir], as fornax-api has it. */
    private val serverJson: Path get() = org.fornax4j.api.ServerDiscovery.file(dir)

    /** The discovery file, as the server writes it (0600), naming the server at [p] run by [pid]. */
    private fun writeServerJson(p: Int = port, pid: Long = ProcessHandle.current().pid()) = Files.writeString(Files.createDirectories(serverJson.parent).resolve("server.json"),
        """{"format": 1, "url": "http://127.0.0.1:$p", "port": $p, "pid": $pid, "version": "0.4.11", "token": "$token", "started": "2026-12-18T05:12:09Z"}""")
        .also { Files.setPosixFilePermissions(it, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }

    /** A process that has ended: its pid names none. */
    private fun deadPid(): Long = ProcessBuilder("true").start().also { it.waitFor() }.pid()

    private fun models(roles: RoleModels = RoleModels.DEFAULT, within: Duration = Duration.ofSeconds(20), background: Duration = within) = FornaxModels(
        ServerDiscovery(dataDir = dir, env = emptyMap<String, String>()::get, log = { logs += it }),
        roles = { roles }, interactiveWithin = within, backgroundWithin = background, log = { logs += it },
    )

    private val schema = json.readTree("""{"type": "object", "properties": {"subject": {"type": "string"}}, "required": ["subject"]}""")

    @AfterTest
    fun stop() {
        server.stop(0)
        logs.forEach { assertFalse(token in it, "token in the log: $it") }
        // The stale check never sends the key: it is a challenge the server answers.
        assertTrue(asked.filter { it.challenge }.all { it.auth == null }, "the key was sent with a challenge")
        // Only canRun() asks /health for more, of a server that has just answered one.
        val first = asked.indexOfFirst { it.path == "/health" && it.auth != null }
        assertTrue(first < 0 || asked.take(first).any { it.challenge }, "the key was sent to /health before a challenge")
    }

    @Test
    fun `chat sends the schema with the token and priority, and gives the parsed answer and its model`() {
        writeServerJson()
        val m = models()
        m.status(check = true)
        val done = m.chat(Role.SUMMARY, listOf(Message.system("Be brief."), Message.user("Lunch?")), schema, "subject", Priority.BACKGROUND, maxTokens = 64)
        assertEquals("Lunch moves to Friday", done.value.path("subject").asText())
        // Named as people say it, not as Fornax4j titles it from the model's file.
        assertEquals(ModelName("gemma4-e4b-q4", "Gemma 4 E4B"), done.model)
        val sent = asked.last { it.path == "/v1/chat/completions" }
        assertEquals("POST", sent.method)
        assertEquals("Bearer $token", sent.auth)
        assertEquals("background", sent.priority)
        val body = sent.body!!
        assertEquals("gemma4-e4b-q4", body.path("model").asText())
        assertEquals(false, body.path("stream").asBoolean())
        assertEquals(false, body.path("enable_thinking").takeIf { it.isBoolean }?.asBoolean(), "a model that can think first answers at once")
        assertEquals(64, body.path("max_tokens").asInt())
        assertEquals("json_schema", body.path("response_format").path("type").asText())
        assertEquals("subject", body.path("response_format").path("json_schema").path("name").asText())
        assertEquals(schema, body.path("response_format").path("json_schema").path("schema"))
        assertEquals(listOf("system" to "Be brief.", "user" to "Lunch?"), body.path("messages").map { it.path("role").asText() to it.path("content").asText() })
    }

    @Test
    fun `interactive is the default priority, and each role asks its own model`() {
        writeServerJson()
        val m = models(RoleModels.withOverrides(mapOf("understand" to "qwen3-8b", "draft" to " ", "nonsense" to "x")))
        m.chat(Role.UNDERSTAND, listOf(Message.user("x")), schema)
        m.chat(Role.DRAFT, listOf(Message.user("x")), schema)
        val chats = asked.filter { it.path == "/v1/chat/completions" }
        assertEquals(listOf("qwen3-8b", "qwen3-4b"), chats.map { it.body!!.path("model").asText() })
        assertEquals(listOf("interactive", "interactive"), chats.map { it.priority })
    }

    @Test
    fun `a vision question sends its pictures as data URIs`() {
        writeServerJson()
        val done = models().chat(Role.VISION, listOf(Message.user("What is this?", listOf(Picture(byteArrayOf(1, 2, 3), "image/png")))), schema)
        assertEquals("qwen3-vl-4b", done.model.id)
        val content = asked.last { it.path == "/v1/chat/completions" }.body!!.path("messages")[0].path("content")
        assertEquals("text", content[0].path("type").asText())
        assertEquals("data:image/png;base64,AQID", content[1].path("image_url").path("url").asText())
    }

    @Test
    fun `embeddings come back in order, in batches, with the model`() {
        writeServerJson()
        val texts = (0 until 300).map { "t".repeat(it % 7 + 1) }
        val done = models().embed(texts)
        assertEquals(300, done.value.size)
        assertEquals("qwen3-embedding-0.6b", done.model.id)
        // Batch 2 starts again at index 0; each vector is [its index in the batch, its text's length].
        assertContentEquals(floatArrayOf(5f, texts[5].length.toFloat()), done.value[5])
        assertContentEquals(floatArrayOf(4f, texts[260].length.toFloat()), done.value[260])
        val calls = asked.filter { it.path == "/v1/embeddings" }
        assertEquals(listOf(256, 44), calls.map { it.body!!.path("input").size() })
        assertTrue(calls.all { it.auth == "Bearer $token" && it.body!!.path("encoding_format").asText() == "float" })
        assertTrue(models().embed(emptyList()).value.isEmpty())
    }

    @Test
    fun `no server, a stale one or a newer one each say so`() {
        assertFailsWith<ModelsException.NoServer> { models().embed(listOf("x")) }
        writeServerJson()
        version = "0.5.0"
        assertFailsWith<ModelsException.NeedsUpdate> { models().embed(listOf("x")) }
        version = "0.4.11"
        val gone = java.net.ServerSocket(0).use { it.localPort }
        writeServerJson(p = gone)
        assertFailsWith<ModelsException.NoServer> { models().chat(Role.SUMMARY, listOf(Message.user("x")), schema) }
        writeServerJson(pid = deadPid())
        assertFailsWith<ModelsException.NoServer> { models().chat(Role.SUMMARY, listOf(Message.user("x")), schema) }
        assertTrue(Files.exists(serverJson))
    }

    @Test
    fun `errors in OpenAI's shape become Mail's`() {
        writeServerJson()
        val m = models()
        fun refuse(status: Int, code: String?, retryAfter: String? = null) {
            answer = { ex, a -> if (a.path.startsWith("/v1/")) { retryAfter?.let { ex.responseHeaders.add("Retry-After", it) }; status to """{"error": {"message": "why", "type": "x", "param": null, "code": ${code?.let { "\"$it\"" }}}}""" } else null }
        }
        refuse(404, "model_not_found")
        val missing = assertFailsWith<ModelsException.NotAvailable> { m.chat(Role.SUMMARY, listOf(Message.user("x")), schema) }
        assertEquals("gemma4-e4b-q4", missing.model)
        assertTrue(missing.message!!.contains("fornax pull gemma4-e4b-q4"))
        refuse(409, "model_not_loaded")
        assertFailsWith<ModelsException.NotAvailable> { m.embed(listOf("x")) }
        refuse(409, "insufficient_memory")
        assertFalse(assertFailsWith<ModelsException.Busy> { m.embed(listOf("x")) }.timedOut)
        refuse(503, "server_busy", "1")
        assertTrue(assertFailsWith<ModelsException.Busy> { m.embed(listOf("x")) }.message!!.contains("1 s"))
        refuse(429, null)
        assertFailsWith<ModelsException.Busy> { m.embed(listOf("x")) }
        refuse(503, "model_failed")
        assertFailsWith<ModelsException.Failed> { m.embed(listOf("x")) }
        refuse(400, "context_length_exceeded")
        assertTrue(assertFailsWith<ModelsException.TooLong> { m.embed(listOf("x")) }.message!!.contains("too long"))
        refuse(500, null)
        assertFailsWith<ModelsException.Failed> { m.embed(listOf("x")) }
        // A reply that isn't the JSON asked for, or one cut off.
        answer = { _, a -> if (a.path == "/v1/chat/completions") 200 to """{"model": "gemma4-e4b-q4", "choices": [{"finish_reason": "stop", "message": {"content": "not json {"}}]}""" else null }
        assertFailsWith<ModelsException.Failed> { m.chat(Role.SUMMARY, listOf(Message.user("x")), schema) }
        answer = { _, a -> if (a.path == "/v1/chat/completions") 200 to """{"model": "gemma4-e4b-q4", "choices": [{"finish_reason": "length", "message": {"content": "{\"subj"}}]}""" else null }
        assertTrue(assertFailsWith<ModelsException.Failed> { m.chat(Role.SUMMARY, listOf(Message.user("x")), schema) }.message!!.contains("cut off"))
        // The server's own message goes to the log, not into what the UI is given.
        assertTrue(logs.any { "why" in it })
    }

    @Test
    fun `a refused token sends Mail to find the server again, and the new one is used`() {
        writeServerJson()
        val m = models()
        m.embed(listOf("x"))
        // A new server started, with a new token: the old one is refused.
        answer = { _, a -> if (a.path == "/v1/embeddings" && asked.count { it.path == "/v1/embeddings" } == 2) 401 to """{"error": {"message": "key", "type": "x", "param": null, "code": null}}""" else null }
        assertFailsWith<ModelsException.NoServer> { m.embed(listOf("x")) }
        answer = { _, _ -> null }
        m.embed(listOf("x"))
        // Attested before each of the three requests: found, attested again, then found again after the refusal.
        assertEquals(3, asked.count { it.path == "/health" }, "health asked again after the refusal")
    }

    @Test
    fun `when the found server's process is gone, or what answers at its port doesn't attest, nothing is sent there and Mail looks again`() {
        writeServerJson()
        val m = models()
        m.embed(listOf("x"))
        // The server died and something else took its port: the token and text must not go there.
        writeServerJson(pid = deadPid())
        assertFailsWith<ModelsException.NoServer> { m.embed(listOf("x")) }
        assertEquals(1, asked.count { it.path == "/v1/embeddings" })
        writeServerJson()
        m.status(check = true)
        m.embed(listOf("x"))
        // The server went and another program took its port (its pid alive again, another process's): it can't attest.
        val keyed = asked.count { it.auth != null }
        attesting = false
        m.status(check = true)
        assertFailsWith<ModelsException.NoServer> { m.chat(Role.SUMMARY, listOf(Message.user("x")), schema) }
        assertEquals(keyed, asked.count { it.auth != null }, "the key went to a port that didn't attest")
        assertEquals(0, asked.count { it.path == "/v1/chat/completions" })
        assertEquals(2, asked.count { it.path == "/v1/embeddings" })
    }

    @Test
    fun `the server is attested before every request, with a fresh nonce, and one that stops attesting is never sent the key`() {
        writeServerJson()
        val m = models()
        m.embed(listOf("x"))
        m.embed(listOf("x"))
        // One attestation per keyed request, each its own nonce.
        assertEquals(2, asked.count { it.path == "/health" })
        assertEquals(2, challenges.map { it.substringBefore('.') }.toSet().size)
        // Its pid still alive (gone to another process) and its port another program's, within the 30 s between looks.
        val keyed = asked.count { it.auth != null }
        attesting = false
        assertFailsWith<ModelsException.NoServer> { m.embed(listOf("x")) }
        assertEquals(keyed, asked.count { it.auth != null }, "the key went to a port that didn't attest")
        assertEquals(2, asked.count { it.path == "/v1/embeddings" })
        attesting = true
        m.status(check = true)
        m.embed(listOf("x"))
        assertEquals(3, asked.count { it.path == "/v1/embeddings" })
    }

    @Test
    fun `a 404 with no model code is a route this Fornax4j lacks, not a missing model`() {
        writeServerJson()
        answer = { _, a -> if (a.path == "/v1/embeddings") 404 to """{"error": {"message": "no route", "type": "invalid_request_error", "param": null, "code": null}}""" else null }
        val e = assertFailsWith<ModelsException.Failed> { models().embed(listOf("x")) }
        assertFalse("isn’t on this computer" in e.message!!, e.message)
    }

    @Test
    fun `a call that takes too long is busy, and one interrupted is cancelled`() {
        writeServerJson()
        val release = CountDownLatch(1)
        answer = { _, a -> if (a.path == "/v1/embeddings") { release.await(10, TimeUnit.SECONDS); null } else null }
        val m = models(within = Duration.ofMillis(500))
        assertTrue(assertFailsWith<ModelsException.Busy> { m.embed(listOf("x")) }.timedOut, "a timeout, for the queue to count")
        var thrown: Throwable? = null
        val caller = Thread.ofPlatform().start { thrown = runCatching { models().embed(listOf("x")) }.exceptionOrNull() }
        Thread.sleep(300)
        caller.interrupt()
        caller.join(2_000)
        assertFalse(caller.isAlive)
        assertIs<InterruptedException>(thrown)
        release.countDown()
    }

    @Test
    fun `a summary asked for has as long as background work, other answers less`() {
        writeServerJson()
        answer = { _, a -> if (a.path == "/v1/chat/completions") Thread.sleep(800); null }
        val m = models(within = Duration.ofMillis(300), background = Duration.ofSeconds(20))
        m.chat(Role.SUMMARY, listOf(Message.user("x")), schema, priority = Priority.INTERACTIVE)
        assertTrue(assertFailsWith<ModelsException.Busy> { m.chat(Role.DRAFT, listOf(Message.user("x")), schema, priority = Priority.INTERACTIVE) }.timedOut)
    }

    @Test
    fun `status says running, the version and each role's model, without the token or URL`() {
        writeServerJson()
        val status = models().status(check = true)
        assertEquals(ModelsStatus.RUNNING, status.state)
        assertEquals("0.4.11", status.version)
        val byRole = status.roles.associateBy { it.role }
        assertEquals(listOf("understand", "summary", "draft", "embed", "vision"), status.roles.map { it.role })
        assertEquals(RoleStatus("summary", "gemma4-e4b-q4", "Gemma 4 E4B", available = true, loaded = true, bytes = 4_590_807_392), byRole["summary"])
        assertEquals(RoleStatus("embed", "qwen3-embedding-0.6b", "Qwen3-Embedding 0.6B", available = true, loaded = false), byRole["embed"])
        // Still downloading: not available yet.
        assertEquals(false, byRole["vision"]!!.available)
        val text = json.writeValueAsString(status)
        assertFalse(token in text)
        assertFalse("127.0.0.1" in text || "http" in text, text)
        assertTrue(asked.filter { it.path == "/v1/models" }.all { it.auth == "Bearer $token" })
    }

    @Test
    fun `whether this computer can run a model is what Fornax4j says, and unknown when it doesn't (#706)`() {
        writeServerJson()
        val m = models()
        fun said(devices: String, estimate: String, health: String = ""): CanRun {
            answer = { _, a -> when {
                a.path == "/health" -> 200 to """{"status": "ok"$health, "devices": [$devices]}"""
                a.path.startsWith("/v1/models/gemma4-e4b-q4/estimate") -> 200 to "[{$estimate}]"
                else -> null
            } }
            return m.canRun(Role.SUMMARY)
        }
        val gpu = """{"type": "integrated_gpu"}, {"type": "cpu"}"""
        fun size(memory: Long = 7_000_796_692, sized: String = "measured", disk: Boolean = true) =
            """"context_length": 8192, "memory_bytes": $memory, "fits": false, "budget_bytes": 25769803776, "sized": "$sized", "download_bytes": 4590807392, "disk_fits": $disk"""
        val yes = said(gpu, size())
        // Not "fits", which is of the memory free now.
        assertEquals(CanRun("yes", null, "gemma4-e4b-q4", "Gemma 4 E4B", 4_590_807_392), yes)
        assertEquals("yes", said(gpu, size(sized = "files")).answer)
        assertEquals("no" to "gpu", said("""{"type": "cpu"}""", size()).let { it.answer to it.why })
        assertEquals("no" to "memory", said(gpu, size(memory = 25_769_803_777)).let { it.answer to it.why })
        assertEquals("no" to "disk", said(gpu, size(disk = false)).let { it.answer to it.why })
        for (unknown in listOf(said("", size()), said(gpu, size(sized = "estimated")), said(gpu, size(memory = -1)),
            said(gpu, """"memory_bytes": 7000796692, "budget_bytes": 25769803776"""))) assertEquals("unknown" to null, unknown.answer to unknown.why)
        // One that downloads nothing can't be given the model, unless it is here.
        val off = """, "downloads": false"""
        assertEquals("unknown" to null, said(gpu, size(), off).let { it.answer to it.why })
        assertEquals("yes", said(gpu, size(sized = "files").replace("4590807392", "0"), off).answer)
        assertTrue(asked.none { it.method != "GET" }, "nothing loaded or downloaded")
        assertEquals(1, logs.count { "whether this computer can run" in it && ": yes; sized measured" in it }, logs.toString())
        Files.delete(serverJson)
        assertEquals("unknown", m.canRun(Role.SUMMARY).answer)
    }

    @Test
    fun `asked whether it can run a model, a server that stops attesting between the two requests isn't sent the key again (#706)`() {
        writeServerJson()
        answer = { _, a -> if (a.path == "/health") { attesting = false; 200 to """{"devices": [{"type": "gpu"}]}""" } else null }
        assertEquals("unknown", models().canRun(Role.SUMMARY).answer)
        assertEquals("/health", asked.last { it.auth != null }.path)
    }

    @Test
    fun `a model not listed is not available, with no server nothing is known, and status is kept until checked`() {
        writeServerJson()
        val m = models(RoleModels.withOverrides(mapOf("summary" to "GEMMA4-E4B-Q4", "draft" to "someone/else:Q4")))
        val status = m.status(check = true)
        assertEquals(true, status.roles.single { it.role == "summary" }.available, "aliases match in any case")
        assertEquals(false, status.roles.single { it.role == "draft" }.available)
        Files.delete(serverJson)
        assertEquals(ModelsStatus.RUNNING, m.status().state, "what was found last, without looking")
        val none = m.status(check = true)
        assertEquals(ModelsStatus.NOT_RUNNING, none.state)
        assertNull(none.version)
        assertTrue(none.roles.all { it.available == null && !it.loaded })
        // The default models are named even with no server to list them; another model by its id.
        assertEquals("Gemma 4 E4B", none.roles.single { it.role == "summary" }.title)
        assertNull(none.roles.single { it.role == "draft" }.title)
        writeServerJson()
        // Nothing more is known of why none ran.
        assertEquals(null to null, none.stuck to none.needs)
        // One of an older line: not used, and said with its version and the one that will do.
        version = "0.3.16"
        val old = m.status(check = true)
        assertEquals(listOf(ModelsStatus.NOT_RUNNING, "too-old", "0.3.16", "0.4.11"), listOf(old.state, old.stuck, old.version, old.needs))
        version = "0.5.0"
        assertEquals(ModelsStatus.NEEDS_UPDATE, m.status(check = true).state)
    }

    @Test
    fun `a server gone between its health and its list is said as none running, with no version or restart (#752)`() {
        writeServerJson()
        // It answers its health, then no longer takes Mail's key: gone, another server started in its place.
        answer = { _, a -> if (a.path == "/v1/models") 401 to """{"error": {"message": "key", "type": "x", "param": null, "code": null}}""" else null }
        val gone = models().status(check = true)
        assertEquals(listOf(ModelsStatus.NOT_RUNNING, null, null, false), listOf(gone.state, gone.version, gone.stuck, gone.restart))
        assertTrue(gone.roles.all { it.available == null })
    }

    private fun summary(s: ModelsStatus) = s.roles.single { it.role == "summary" }
    private fun refusal(code: String) = """{"error": {"message": "no", "type": "invalid_request_error", "param": "model", "code": "$code"}}"""

    @Test
    fun `a model is downloaded by Fornax4j when asked, never by a look, and its status says how far it is and why it failed (#687)`() {
        writeServerJson()
        // The made-up server's word on gemma4-e4b-q4: its state in the list, or null for not listed.
        var state: String? = null
        answer = { _, a ->
            when {
                a.path == "/v1/models" -> 200 to """{"data": [${state?.let { """{"id": "gemma4-e4b-q4", "state": $it}""" } ?: ""}]}"""
                a.path == "/v1/models/gemma4-e4b-q4/download" && a.method == "POST" -> { state = """{"status": "downloading"}"""; 202 to """{"id": "gemma4-e4b-q4"}""" }
                a.path == "/v1/models/gemma4-e4b-q4/download" && a.method == "DELETE" -> { state = null; 200 to """{"id": "gemma4-e4b-q4"}""" }
                else -> null
            }
        }
        val m = models()
        summary(m.status(check = true)).let { assertEquals(listOf<Any?>(false, null, null, 4_590_807_392L), listOf(it.available, it.download, it.problem, it.bytes)) }
        assertTrue(asked.none { it.path.endsWith("/download") }, "a look asked for a download")
        // Begun: how much isn't known yet.
        assertEquals(Downloading(null, null), summary(m.download(Role.SUMMARY)).download)
        assertEquals("POST" to "Bearer $token", asked.single { it.path.endsWith("/download") }.let { it.method to it.auth })
        state = """{"status": "downloading", "progress": 0.4, "downloaded_bytes": 40, "total_bytes": 100}"""
        summary(m.status(check = true)).let { assertEquals(listOf<Any?>(false, Downloading(40, 100), null), listOf(it.available, it.download, it.problem)) }
        // Stopped.
        summary(m.download(Role.SUMMARY, cancel = true)).let { assertEquals(listOf<Any?>(false, null, null), listOf(it.available, it.download, it.problem)) }
        assertEquals("DELETE", asked.last { it.path.endsWith("/download") }.method)
        // Failed on the way: listed, but not here.
        for ((code, problem) in listOf("checksum_mismatch" to DownloadProblem.NOT_GENUINE, "hub_unreachable" to DownloadProblem.NETWORK, "something_new" to DownloadProblem.FAILED)) {
            state = """{"status": "not_loaded", "error": {"code": "$code", "message": "..."}}"""
            summary(m.status(check = true)).let { assertEquals(listOf<Any?>(false, null, problem), listOf(it.available, it.download, it.problem), code) }
        }
        // Here.
        state = """{"status": "not_loaded"}"""
        summary(m.status(check = true)).let { assertEquals(listOf<Any?>(true, null, null), listOf(it.available, it.download, it.problem)) }
    }

    @Test
    fun `a download refused before it begins is said until it is asked for again or the model is here (#687)`() {
        writeServerJson()
        var refused: Pair<Int, String>? = 409 to "insufficient_disk"
        var here = false
        answer = { _, a ->
            when {
                a.path == "/v1/models" -> 200 to """{"data": [${if (here) """{"id": "gemma4-e4b-q4", "state": {"status": "not_loaded"}}""" else ""}]}"""
                a.path.endsWith("/download") -> refused?.let { (status, code) -> status to refusal(code) } ?: (202 to "{}")
                else -> null
            }
        }
        val m = models()
        assertEquals(DownloadProblem.NO_SPACE, summary(m.download(Role.SUMMARY)).problem)
        assertEquals(DownloadProblem.NO_SPACE, summary(m.status(check = true)).problem)
        for ((r, problem) in listOf(
            (404 to "download_route_off") to DownloadProblem.OFF, (503 to "hub_offline") to DownloadProblem.NETWORK,
            (502 to "hub_rate_limited") to DownloadProblem.FAILED, (404 to "model_not_found") to DownloadProblem.FAILED,
        )) {
            refused = r
            assertEquals(problem, summary(m.download(Role.SUMMARY)).problem, r.second)
        }
        // Come by some other way.
        here = true
        assertNull(summary(m.status(check = true)).problem)
        here = false
        assertNull(summary(m.status(check = true)).problem)
        // No server: only that is said.
        Files.delete(serverJson)
        m.download(Role.SUMMARY).let { assertEquals(ModelsStatus.NOT_RUNNING, it.state); assertNull(summary(it).problem) }
    }

    @Test
    fun `a try again refused before it begins says so, not why the try before it failed (#687)`() {
        writeServerJson()
        // Fornax4j keeps the last failure in its list until a download begins.
        answer = { _, a ->
            when {
                a.path == "/v1/models" -> 200 to """{"data": [{"id": "gemma4-e4b-q4", "state": {"status": "not_loaded", "error": {"code": "hub_unreachable", "message": "..."}}}]}"""
                a.path.endsWith("/download") -> 409 to refusal("insufficient_disk")
                else -> null
            }
        }
        val m = models()
        assertEquals(DownloadProblem.NETWORK, summary(m.status(check = true)).problem)
        assertEquals(DownloadProblem.NO_SPACE, summary(m.download(Role.SUMMARY)).problem)
    }

    @Test
    fun `a refusal is the server's that gave it, another may download (#687)`() {
        writeServerJson()
        answer = { _, a ->
            when {
                a.path == "/v1/models" -> 200 to """{"data": []}"""
                a.path.endsWith("/download") -> 404 to refusal("download_route_off")
                else -> null
            }
        }
        val m = models()
        assertEquals(DownloadProblem.OFF, summary(m.download(Role.SUMMARY)).problem)
        val other = ProcessBuilder("sleep", "30").start()
        try {
            writeServerJson(pid = other.pid())
            summary(m.status(check = true)).let { assertEquals(listOf<Any?>(false, null), listOf(it.available, it.problem)) }
        } finally {
            other.destroyForcibly()
        }
    }

    @Test
    fun `a model still loaded can be used, though a download of it failed (#687)`() {
        writeServerJson()
        answer = { _, a ->
            if (a.path == "/v1/models") 200 to """{"data": [{"id": "gemma4-e4b-q4", "state": {"status": "loaded", "error": {"code": "hub_unreachable", "message": "..."}}}]}""" else null
        }
        summary(models().status(check = true)).let { assertEquals(listOf<Any?>(true, true, null), listOf(it.available, it.loaded, it.problem)) }
    }

    @Test
    fun `a model set by hand is asked for by its own id, a slash and all (#687)`() {
        writeServerJson()
        models(RoleModels.withOverrides(mapOf("summary" to "gemma4-e4b-q4/unloadé"))).download(Role.SUMMARY)
        assertEquals("/v1/models/gemma4-e4b-q4/unloadé/download", asked.single { it.method == "POST" }.path)
        asked.clear()
        models(RoleModels.withOverrides(mapOf("summary" to "someone/a model?:Q4_K_M"))).download(Role.SUMMARY)
        assertEquals("/v1/models/someone/a model?:Q4_K_M/download", asked.single { it.method == "POST" }.path)
    }

    @Test
    fun `only status with start runs the launcher Fornax4j's install names, and says Mail started the server until another is found`() {
        // A made-up install in the tests' own account home (TestAccountHome): its launcher notes each run and writes the
        // discovery file of the made-up server, as `fornax server --detach` would.
        val install = TestAccountHome.HOME.resolve(".local/share/fornax")
        val runs = dir.resolve("runs.txt")
        val launcher = Files.createDirectories(install.resolve("fornax-cli-0.4.11/bin")).resolve("fornax")
        val prepared = Files.writeString(dir.resolve("prepared.json"),
            """{"format": 1, "url": "http://127.0.0.1:$port", "port": $port, "pid": ${ProcessHandle.current().pid()}, "version": "0.4.11", "token": "$token", "started": "2026-12-18T05:12:09Z"}""")
        Files.writeString(launcher, "#!/bin/sh\necho run >> '$runs'\numask 077; mkdir -p '${serverJson.parent}' && cp '$prepared' '$serverJson'\n")
        Files.setPosixFilePermissions(launcher, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        Files.writeString(install.resolve("install.json"),
            """{"format": 1, "launcher": "$launcher", "version": "0.4.11", "installedBy": "install.sh", "installedAt": "2026-12-23T01:02:03Z"}""")
        try {
            val m = FornaxModels(
                ServerDiscovery(dataDir = dir, env = emptyMap<String, String>()::get, startWithin = Duration.ofSeconds(10), log = { logs += it }, mayStart = true),
                roles = { RoleModels.DEFAULT }, log = { logs += it },
            )
            // A look, or a call that needs the server, never starts one.
            assertEquals(ModelsStatus.NOT_RUNNING, m.status(check = true).state)
            assertFailsWith<ModelsException.NoServer> { m.embed(listOf("x")) }
            assertFalse(Files.exists(runs))
            // A launcher from before it could start a shared server: said, with the version that can.
            val works = Files.readString(launcher)
            Files.writeString(launcher, "#!/bin/sh\nexit 2\n")
            val old = m.status(check = true, start = Start.ALLOWED)
            assertEquals(listOf(ModelsStatus.NOT_RUNNING, "too-old", null, "0.4.11"), listOf(old.state, old.stuck, old.version, old.needs))
            Files.writeString(launcher, works)
            // Start Fornax4j (start): run once, and Settings is told Mail started it, on later looks too.
            val started = m.status(check = true, start = Start.ALLOWED)
            assertEquals(ModelsStatus.RUNNING, started.state)
            assertTrue(started.startedByMail)
            assertEquals(1, Files.readAllLines(runs).size)
            assertTrue(m.status().startedByMail, "what was found last, without looking")
            assertTrue(m.status(check = true).startedByMail)
            // Found running, a start asked again runs nothing.
            assertTrue(m.status(start = Start.ALLOWED).startedByMail)
            assertEquals(1, Files.readAllLines(runs).size)
            // Another server in its place: not Mail's.
            val other = ProcessBuilder("sleep", "30").start()
            try {
                writeServerJson(pid = other.pid())
                assertFalse(m.status(check = true).startedByMail)
            } finally {
                other.destroyForcibly()
            }
        } finally {
            TestAccountHome.HOME.resolve(".local").toFile().deleteRecursively()
        }
    }

    @Test
    fun `a Fornax4j installed for all users that Mail can't start is said with its launcher, and Settings is told where (#805)`() {
        val shared = Files.createDirectories(TestAccountHome.HOME.resolve(".local/usr/bin")).resolve("fornax")
        Files.writeString(shared, "#!/bin/sh\nexit 1\n")
        Files.setPosixFilePermissions(shared, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        try {
            val m = FornaxModels(
                ServerDiscovery(dataDir = dir, env = emptyMap<String, String>()::get, log = { logs += it }, mayStart = true, forAllUsers = listOf(shared)),
                roles = { RoleModels.DEFAULT }, log = { logs += it },
            )
            val s = m.status(check = true, start = Start.ALLOWED)
            assertEquals(listOf(ModelsStatus.NOT_RUNNING, "all-users", shared.toString(), null), listOf(s.state, s.stuck, s.launcher, s.version))
        } finally {
            TestAccountHome.HOME.resolve(".local").toFile().deleteRecursively()
        }
    }

    @Test
    fun `an install whose app has moved is said as that, with where the app was, and Settings is told (#805)`() {
        // A made-up record of the tests' own account home, naming an app folder that isn't there any more.
        val install = Files.createDirectories(TestAccountHome.HOME.resolve(".local/share/fornax"))
        val app = TestAccountHome.HOME.resolve(".local/Applications/Fornax4j Studio.app")
        Files.writeString(install.resolve("install.json"),
            """{"format": 1, "launcher": "${app.resolve("Contents/Resources/fornax")}", "version": "0.4.14", "installedBy": "studio", "app": "$app"}""")
        try {
            val m = FornaxModels(
                ServerDiscovery(dataDir = dir, env = emptyMap<String, String>()::get, log = { logs += it }, mayStart = true, forAllUsers = emptyList()),
                roles = { RoleModels.DEFAULT }, log = { logs += it },
            )
            val s = m.status(check = true, start = Start.ALLOWED)
            assertEquals(listOf(ModelsStatus.NOT_RUNNING, "install-moved", app.toString(), null), listOf(s.state, s.stuck, s.app, s.launcher))
        } finally {
            TestAccountHome.HOME.resolve(".local").toFile().deleteRecursively()
        }
    }
}
