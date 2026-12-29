package org.liberationdata.mail.accounts

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.contacts.Card
import org.liberationdata.mail.contacts.ComputerBooks
import org.liberationdata.mail.contacts.ComputerContacts
import org.liberationdata.mail.contacts.PhotoKeeper
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** This computer's contacts in the whole service (#152): read unless turned off, and only while there is an account. The books are made up. */
class ComputerContactsSettingTest {
    private val dir = Files.createTempDirectory("computer-contacts-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val json = jacksonObjectMapper()
    private val secret = "s".repeat(64)
    private val email = "ada@example.org"
    private val list = AccountList(dir.resolve("accounts.json"))
    private val reads = AtomicInteger()
    @Volatile private var there = true
    private val contacts = ComputerContacts(object : ComputerBooks {
        override fun available() = there
        override fun read(before: Map<String, List<Card>>, stop: () -> Boolean, photos: PhotoKeeper): ComputerBooks.Reading {
            reads.incrementAndGet()
            return ComputerBooks.Reading(mapOf("a" to listOf(Card("Grace Hopper", emails = listOf("grace@example.net")))), 0)
        }
    }, every = 20)
    /** No sign-in is kept, so nothing of the account's own starts. */
    private val accounts = service()
    private fun service(secrets: Secrets = MemorySecrets(), sync: Boolean = true) =
        Accounts(store, secrets, list, ContentFiles(dir), null, gmailFor = { GmailClient(OAuthToken(it), base = "http://127.0.0.1:1") }, signIn = null, sync = sync, log = {}, preferences = Preferences(dir.resolve("preferences.json")), computerContacts = contacts)
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, secret = secret, accounts = accounts).apply { start() }
    private val http = HttpClient.newHttpClient()

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        contacts.stop()
        server.stop()
        store.close()
        dir.deleteRecursively()
    }

    private fun call(method: String, path: String, body: String? = null, withSecret: Boolean = true): Pair<Int, JsonNode> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
            .header("Content-Type", "application/json")
        if (withSecret) req.header("X-Mail-Secret", secret)
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to json.readTree(it.body()) }
    }

    private fun suggested() = call("GET", "/api/people?q=gra").second["people"].map { it["email"].asText() }
    private fun view(available: Boolean, on: Boolean) = json.readTree("""{"available":$available,"on":$on,"failing":false}""")
    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) {
            check(System.nanoTime() < end) { "never: $what" }
            Thread.sleep(5)
        }
    }

    private fun withAccount() = list.save(listOf(AccountEntry(email)))

    @Test
    fun `suggested unless turned off, which forgets them and stays so`() {
        withAccount()
        assertEquals(200 to view(available = true, on = true), call("GET", "/api/contacts/computer"))
        accounts.startAll()
        until("suggested") { suggested() == listOf("grace@example.net") }
        fun saved() = call("GET", "/api/contacts").second["people"].map { p -> p["addresses"].map { it.asText() } }
        assertEquals(listOf(listOf("grace@example.net")), saved())
        assertEquals(200 to view(available = true, on = false), call("PUT", "/api/contacts/computer", """{"on":false}"""))
        assertEquals(emptyList(), suggested())
        assertEquals(emptyList(), saved())
        val read = reads.get()
        accounts.startAll()
        Thread.sleep(100)
        // One under way as it was turned off may still have been counted.
        assertTrue(reads.get() <= read + 1)
        assertEquals(emptyList(), suggested())
        assertEquals(false, Preferences(dir.resolve("preferences.json")).get().computerContacts)
        call("PUT", "/api/contacts/computer", """{"on":true}""")
        until("suggested again") { suggested().isNotEmpty() }
    }

    @Test
    fun `with no account none are read, and signed out of the last they are forgotten`() {
        accounts.startAll()
        Thread.sleep(100)
        assertEquals(0, reads.get())
        withAccount()
        accounts.startAll()
        until("read") { contacts.people(emptySet()).isNotEmpty() }
        accounts.signOut(Ids.account(email))
        assertEquals(emptyList(), contacts.people(emptySet()))
    }

    @Test
    fun `read once the first account is added, and until the last is signed out of`() {
        fun add(email: String) = accounts.add(SignedIn(email, json.createObjectNode().put("token", "at").put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("token_uri", "http://127.0.0.1:1/none").put("account", email))).id
        accounts.startAll()
        val ada = add(email)
        until("read") { contacts.people(emptySet()).isNotEmpty() }
        val bo = add("bo@example.org")
        accounts.signOut(ada)
        assertEquals(1, contacts.people(emptySet()).size)
        accounts.signOut(bo)
        assertEquals(emptyList(), contacts.people(emptySet()))
    }

    @Test
    fun `they wait for no keyring, and aren't read where nothing is synced`() {
        withAccount()
        service(sync = false).startAll()
        Thread.sleep(100)
        assertEquals(0, reads.get())
        // One that never answers: stopped looking after, as the service's would be as it stops (#731).
        val missing = Keyring({ null }, Duration.ofMillis(20))
        try {
            service(missing).startAll()
            until("read") { contacts.people(emptySet()).isNotEmpty() }
        } finally {
            missing.close()
        }
    }

    @Test
    fun `only the app sets it, and only to true or false, and a computer with none says so`() {
        assertEquals(403, call("PUT", "/api/contacts/computer", """{"on":false}""", withSecret = false).first)
        for (bad in listOf("{}", """{"on":"false"}""", "{oops", "")) assertEquals(400, call("PUT", "/api/contacts/computer", bad).first, bad)
        assertEquals(null, accounts.preferences.get().computerContacts)
        there = false
        assertEquals(200 to view(available = false, on = false), call("GET", "/api/contacts/computer"))
    }
}
