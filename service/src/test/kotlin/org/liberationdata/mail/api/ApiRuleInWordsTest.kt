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
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.ModelsException
import org.liberationdata.mail.quiet.SaysRule
import org.liberationdata.mail.store.ContentFiles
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** POST /api/quiet-rules/suggest, with a stand-in model (#428). */
class ApiRuleInWordsTest {
    private val dir = Files.createTempDirectory("api-rule-in-words")
    private val store = MailStore(dir.resolve("mail.db"))
    private val secret = "s".repeat(64)
    private val json = jacksonObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val model = SaysRule { """{"wish":"some","who":"sender","about":["receipt"]}""" }
    private val logged = mutableListOf<String>()
    private val accounts = Accounts(store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null, gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {})
    private val ada = Ids.account("ada@example.org")
    private val eve = Ids.account("eve@example.org")
    private val servers = mutableListOf<ApiServer>()

    init {
        accounts.migrate(dir.resolve("no-token.json"))
        accounts.add(SignedIn("ada@example.org", json.createObjectNode().put("refresh_token", "rt").put("token", "at")))
        mail(ada, "m1", "q", 1, "Your receipt for order 4471", "CATEGORY_UPDATES")
        mail(ada, "m2", "r", 2, "New arrivals", "CATEGORY_PROMOTIONS")
        mail(ada, "m3", "s", 3, "New arrivals", "CATEGORY_PROMOTIONS")
        mail(ada, "m4", "i", 4, "Lunch?")
        store.saveFetched(ada, listOf(Mapping.parse(ada, GmailMessage("m0", "spam", listOf("SPAM"), null, 6000, 100, "text/plain", mapOf("from" to "Northwind <orders@northwind.example>", "subject" to "You won", "message-id" to "<m0>")))))
        mail(eve, "m1", "q", 5, "Theirs alone", "CATEGORY_UPDATES")
    }

    private fun mail(account: String, id: String, thread: String, at: Long, subject: String, vararg labels: String) =
        store.saveFetched(account, listOf(Mapping.parse(account, GmailMessage(id, thread, listOf("INBOX", *labels), null, at * 1000, 100, "text/plain", mapOf("from" to "Northwind <orders@northwind.example>", "subject" to subject, "message-id" to "<$id-$account>")))))

    private fun serve(models: Models?): Int = ServerSocket(0).use { it.localPort }.also { port ->
        servers += ApiServer(store, null, port, secret = secret, accounts = accounts, models = models, coalesceMillis = 0, log = { logged += it }).also { it.start() }
    }

    private val port = serve(model)

    @AfterTest
    fun stop() {
        servers.forEach { it.stop() }
        store.close()
        dir.toFile().deleteRecursively()
    }

    private fun suggest(threads: List<String>, said: String, withSecret: Boolean = true, at: Int = port): Pair<Int, JsonNode> {
        val body = json.writeValueAsString(mapOf("threads" to threads, "said" to said))
        val req = HttpRequest.newBuilder(URI("http://127.0.0.1:$at/api/quiet-rules/suggest")).POST(HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json")
        if (withSecret) req.header("X-Mail-Secret", secret)
        val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readTree(res.body())
    }

    @Test
    fun `the rule read in the words, about who the conversation is from, and nothing is kept`() {
        val (status, got) = suggest(listOf(Ids.thread(ada, "i"), Ids.thread(ada, "q")), " the receipts matter ")
        assertEquals(200, status)
        assertEquals(json.readTree("""{"answer":"rule","rules":[{"from":"orders@northwind.example","subject":"receipt"}],"model":"Gemma 4 E4B"}"""), got)
        val data = json.readTree(model.sent.last().text)
        assertEquals("the receipts matter" to "Northwind <orders@northwind.example>", data.path("said").asText() to data.path("sender").asText())
        // Newest first, each once, and none of Spam or another account's.
        assertEquals(listOf("Lunch?", "New arrivals", "Your receipt for order 4471"), data.path("subjects").map { it.asText() })
        assertEquals("newsletter", store.thread(Ids.thread(ada, "r"))?.quiet)
    }

    @Test
    fun `of a conversation of several threads, it is about who its newest in Quiet is from, as the window says`() {
        store.saveFetched(ada, listOf(Mapping.parse(ada, GmailMessage("m5", "t", listOf("INBOX", "CATEGORY_UPDATES"), null, 9000, 100, "text/plain", mapOf("from" to "Library <desk@library.example>", "subject" to "Your receipt", "message-id" to "<m5>")))))
        for (threads in listOf(listOf("q", "t"), listOf("t", "q")))
            assertEquals("desk@library.example", suggest(threads.map { Ids.thread(ada, it) }, "receipts").second.path("rules").path(0).path("from").asText())
    }

    @Test
    fun `the open conversation's subject is read however much is newer, as it is the mail being talked of`() {
        repeat(20) { mail(ada, "n$it", "n$it", 10L + it, "Offer $it", "CATEGORY_PROMOTIONS") }
        val got = suggest(listOf(Ids.thread(ada, "q")), "the receipts").second
        val subjects = json.readTree(model.sent.last().text).path("subjects").map { it.asText() }
        assertEquals((19 downTo 9).map { "Offer $it" } + "Your receipt for order 4471", subjects)
        assertEquals("rule", got.path("answer").asText())
    }

    @Test
    fun `only the app asks, of a conversation in Quiet, where there are models`() {
        val q = listOf(Ids.thread(ada, "q"))
        assertEquals(403, suggest(q, "x", withSecret = false).first)
        assertEquals(400, suggest(q, " ").first)
        assertEquals(400, suggest(q, "x".repeat(501)).first)
        assertEquals(404, suggest(listOf(Ids.thread(ada, "i")), "x").first)
        assertEquals(404, suggest(listOf(Ids.thread(eve, "q")), "x").first)
        assertEquals(404, suggest(emptyList(), "x").first)
        assertEquals(404, suggest(q, "x", at = serve(null)).first)
        assertTrue(model.sent.isEmpty())
    }

    @Test
    fun `a model that can't answer says why, and the words stay out of the log`() {
        model.answer = { throw ModelsException.NoServer() }
        val (status, got) = suggest(listOf(Ids.thread(ada, "q")), "my secret words")
        assertEquals(503 to "Mail’s AI needs Fornax4j running.", status to got.path("error").asText())
        assertFalse(logged.any { "secret" in it || "northwind" in it })
    }
}
