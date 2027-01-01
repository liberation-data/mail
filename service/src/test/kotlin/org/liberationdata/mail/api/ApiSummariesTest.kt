package org.liberationdata.mail.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.SignedIn
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.models.ModelWork
import org.liberationdata.mail.models.ModelsStatus
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.summaries.StandIn
import org.liberationdata.mail.summaries.Summaries
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** GET and POST /api/threads/<id>/summary, its event and its setting, with a stand-in model. */
class ApiSummariesTest {
    private val dir = Files.createTempDirectory("api-summaries")
    private val store = MailStore(dir.resolve("mail.db"))
    private val files = ContentFiles(dir)
    private val secret = "s".repeat(64)
    private val json = jacksonObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val models = StandIn { "Tess waits for the forms." }
    private val work = ModelWork(models).start()
    private val accounts = Accounts(
        store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), files, null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {},
    )
    private val ada = Ids.account("ada@example.org")
    private val eve = Ids.account("eve@example.org")
    private val servers = mutableListOf<ApiServer>()
    private fun serve(summaries: Summaries?): Int = ServerSocket(0).use { it.localPort }.also { port ->
        servers += ApiServer(store, null, port, files = files, secret = secret, accounts = accounts, models = models, summaries = summaries, coalesceMillis = 0).also { it.start() }
    }
    private val port: Int

    init {
        accounts.migrate(dir.resolve("no-token.json"))
        accounts.add(SignedIn("ada@example.org", json.createObjectNode().put("refresh_token", "rt").put("token", "at")))
        for (acct in listOf(ada, eve)) for (n in 1..3) {
            val id = Ids.message(acct, "m$n")
            store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m$n", "t", listOf("INBOX"), null, n * 1000L, 100, "text/plain", mapOf("from" to if (n == 2) "ada@example.org" else "tess@example.com", "message-id" to "<$n-$acct>")))))
            store.saveContent(listOf(MailStore.Content(id, Ids.thread(acct, "t"), BodyNode(id = id, threadId = Ids.thread(acct, "t"), account = acct, text = (1..150).joinToString(" ") { "w$n-$it" }, plain = true), emptyList())))
        }
        accounts.preferences.update { it.copy(summaries = true) }
        port = serve(Summaries(store, files, models, work, accounts.preferences))
    }

    @AfterTest
    fun stop() {
        servers.forEach { it.stop() }
        work.close()
        store.close()
        dir.toFile().deleteRecursively()
    }

    private fun call(method: String, path: String, body: String? = null, withSecret: Boolean = true, at: Int = port): Pair<Int, JsonNode> {
        val req = HttpRequest.newBuilder(URI("http://127.0.0.1:$at$path")).method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) req.header("Content-Type", "application/json")
        if (withSecret) req.header("X-Mail-Secret", secret)
        val res = models.beforeAnswering { http.send(req.build(), HttpResponse.BodyHandlers.ofString()) }
        return res.statusCode() to json.readTree(res.body())
    }

    private fun path(acct: String) = "/api/threads/${URLEncoder.encode(Ids.thread(acct, "t"), Charsets.UTF_8)}/summary"

    @Test
    fun `asked for by the app, a summary is written, told of by an event, and read`() {
        val lines = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/events")).GET().build(), HttpResponse.BodyHandlers.ofLines()).body().iterator()
        assertEquals("retry: 3000", lines.next())
        assertTrue(call("GET", path(ada)).second.path("summary").isNull)
        val (status, asked) = call("POST", path(ada), "{}")
        assertEquals(200 to true, status to asked.path("writing").asBoolean())
        var line = lines.next()
        while (!line.startsWith("event:")) line = lines.next()
        assertEquals("event: summaries", line)
        assertEquals(listOf(asked.path("id").asText()), json.readTree(lines.next().removePrefix("data: ")).path("ids").map { it.asText() })
        val got = call("GET", path(ada), withSecret = false).second
        assertEquals(setOf("id", "summary", "writing", "due"), got.fieldNames().asSequence().toSet())
        assertFalse(got.path("writing").asBoolean())
        assertEquals("Tess waits for the forms.", got.path("summary").path("text").asText())
        // What it was made from stays in the store.
        assertEquals(setOf("text", "sentences", "model", "writtenAt", "messages", "newer"), got.path("summary").fieldNames().asSequence().toSet())
        // Each sentence with the words it rests on, and the message they are in by its Message-ID.
        val sentence = got.path("summary").path("sentences").single()
        assertEquals("Tess waits for the forms.", sentence.path("text").asText())
        assertEquals(setOf("message", "words"), sentence.path("cites").single().fieldNames().asSequence().toSet())
        // The account's own address is the reader's.
        assertEquals("you", models.asked.single().path("messages")[1].path("from").asText())
        assertFalse(call("POST", path(ada), "{}").second.path("writing").asBoolean())
        assertTrue(call("POST", path(ada), """{"again": true}""").second.path("writing").asBoolean())
        // An account that has none of it has no summary of it.
        assertTrue(call("GET", path(ada) + "?account=bob@example.org").second.path("summary").isNull)
        assertFalse(call("GET", path(ada) + "?account=ada@example.org").second.path("summary").isNull)
    }

    @Test
    fun `only the app asks, for a thread of an account signed in, where there are models`() {
        assertEquals(403, call("POST", path(ada), "{}", withSecret = false).first)
        assertEquals(415, call("POST", path(ada)).first)
        assertEquals(400, call("POST", path(ada), "{oops").first)
        for (method in listOf("GET", "POST")) assertEquals(404, call(method, path(eve), if (method == "POST") "{}" else null).first)
        val without = serve(null)
        for (method in listOf("GET", "POST")) assertEquals(404, call(method, path(ada), if (method == "POST") "{}" else null, at = without).first)
        assertTrue(models.asked.isEmpty())
    }

    @Test
    fun `all written again when the app asks, and kept while none could be (#739)`() {
        assertEquals(403, call("POST", "/api/summaries/again", withSecret = false).first)
        assertEquals(404, call("POST", "/api/summaries/again", at = serve(null)).first)
        call("POST", path(ada), "{}")
        val until = System.currentTimeMillis() + 10_000
        while (call("GET", path(ada)).second.path("summary").isNull) { assertTrue(System.currentTimeMillis() < until); Thread.sleep(5) }
        models.state = ModelsStatus.NOT_RUNNING
        val (status, said) = call("POST", "/api/summaries/again")
        assertEquals(409 to true, status to ("were kept" in said.path("error").asText()))
        assertFalse(call("GET", path(ada)).second.path("summary").isNull)
        models.state = ModelsStatus.RUNNING
        assertEquals(200, call("POST", "/api/summaries/again").first)
        assertTrue(call("GET", path(ada)).second.path("summary").isNull)
    }

    @Test
    fun `off until turned on in Settings (#663)`() {
        accounts.preferences.update { it.copy(summaries = null) }
        assertEquals(false, call("GET", "/api/preferences").second.path("summaries").asBoolean(true))
        assertEquals(false, call("GET", "/api/preferences").second.path("summariesSet").asBoolean(true))
        assertFalse(call("POST", path(ada), "{}").second.path("writing").asBoolean())
        assertTrue(models.asked.isEmpty())
    }

    @Test
    fun `turned off in Settings, there are none`() {
        for (bad in listOf("""{"summaries":"no"}""", """{"summaries":null}""")) assertEquals(400, call("PUT", "/api/preferences", bad).first)
        assertEquals(false, call("PUT", "/api/preferences", """{"summaries":false}""").second.path("summaries").asBoolean(true))
        // First run then leaves it so (#706).
        assertEquals(true, call("GET", "/api/preferences").second.path("summariesSet").asBoolean())
        assertEquals(false, accounts.preferences.get().wantsSummaries())
        assertFalse(call("POST", path(ada), "{}").second.path("writing").asBoolean())
        assertEquals(true, call("PUT", "/api/preferences", """{"summaries":true}""").second.path("summaries").asBoolean())
    }
}
