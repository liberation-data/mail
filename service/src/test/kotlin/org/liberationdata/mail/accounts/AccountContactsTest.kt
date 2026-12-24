package org.liberationdata.mail.accounts

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.contacts.AddressBooks
import org.liberationdata.mail.contacts.FakeCardDav
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.imap.ImapSettings
import org.liberationdata.mail.imap.Security
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An iCloud account's address book beside its mail, both on this computer and made up: suggested, switched off, refused, signed out of. */
class AccountContactsTest {
    private val contacts = FakeCardDav(icloud = true)
    private val email = contacts.user
    private val id = "imap:$email"
    private val green = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort()).apply { start(); setUser(email, email, contacts.password) }
    private val dir = Files.createTempDirectory("account-contacts-test")
    private val folder = dir.resolve("contacts")
    private val store = MailStore(dir.resolve("mail.db"))
    private val logged = CopyOnWriteArrayList<String>()
    private val json = jacksonObjectMapper()
    private val secret = "s".repeat(64)
    private val list = AccountList(dir.resolve("accounts.json")).apply {
        fun at(service: String) = ImapSettings(service, null, "127.0.0.1", green.imap.port, Security.NONE, username = email)
        save(listOf(AccountEntry(email, provider = "imap", imap = at("icloud")), AccountEntry("bo@example.org", provider = "imap", imap = at("other"))))
    }
    private val accounts = Accounts(
        store, MemorySecrets().apply { put(id, contacts.password) }, list, ContentFiles(dir), null, gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, everyMillis = 600_000, log = { logged += it },
        addressBooks = AddressBooks(folder, { logged += it }, contacts.http(), every = 30, firstWait = 30),
    )
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, secret = secret, accounts = accounts).apply { start() }
    private val http = HttpClient.newHttpClient()

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        accounts.addressBooks!!.stop(id)
        server.stop()
        accounts.runs().forEach { it.stop() }
        green.stop()
        contacts.close()
        store.close()
        dir.deleteRecursively()
    }

    private fun call(method: String, path: String, body: String? = null, withSecret: Boolean = true): Pair<Int, JsonNode> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
            .header("Content-Type", "application/json")
        if (withSecret) req.header("X-Mail-Secret", secret)
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to json.readTree(it.body()) }
    }

    private fun people(typed: String) = call("GET", "/api/people?q=$typed").second["people"].toList()
    private fun account(at: Int = 0) = call("GET", "/api/accounts").second["accounts"][at]

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) {
            assertTrue(System.nanoTime() < end, "still waiting: $what; $logged")
            Thread.sleep(20)
        }
    }

    @Test
    fun `its people are suggested by the name they have there, until it is switched off or signed out of`() {
        contacts.put("1.vcf", "BEGIN:VCARD\nFN:Harbour Bank\nNICKNAME:Ferrywoman\nEMAIL:tess@elsewhere.example\nEND:VCARD")
        accounts.startAll()
        until("the address book") { people("harb").size == 1 }
        val tess = people("ferry").single()
        assertEquals(listOf("Harbour Bank", "tess@elsewhere.example", "true", "Ferrywoman", "true"), listOf("name", "email", "saved", "foundBy", "foundBySaved").map { tess[it].asText() })
        assertEquals("""{"on":true,"problem":null,"ask":false}""", account()["contacts"].toString())
        assertTrue(account(1)["contacts"].isNull)

        assertEquals(403, call("PUT", "/api/accounts/$id", """{"contacts":false}""", withSecret = false).first)
        assertEquals(400, call("PUT", "/api/accounts/$id", """{"contacts":"no"}""").first)
        assertEquals(404, call("PUT", "/api/accounts/imap:bo@example.org", """{"contacts":true}""").first)
        assertEquals(200, call("PUT", "/api/accounts/$id", """{"name":"Ada"}""").first)
        val (status, off) = call("PUT", "/api/accounts/$id", """{"contacts":false}""")
        assertEquals(200, status)
        assertFalse(off["contacts"]["on"].asBoolean())
        // The name it sends as is as it was.
        assertEquals("Ada", off["name"].asText())
        assertEquals(emptyList(), people("harb"))
        assertEquals(emptyList(), folder.listDirectoryEntries())
        val asked = contacts.asked.size
        Thread.sleep(200)
        assertEquals(asked, contacts.asked.size)
        // Off stays off when Mail starts again.
        accounts.startAll()
        Thread.sleep(200)
        assertEquals(asked, contacts.asked.size)

        call("PUT", "/api/accounts/$id", """{"contacts":true}""")
        until("it on again") { people("harb").size == 1 }
        accounts.signOut(id)
        assertEquals(emptyList(), people("harb"))
        assertEquals(emptyList(), folder.listDirectoryEntries())
    }

    @Test
    fun `people left from before are gone at start where they aren't wanted`() {
        contacts.put("1.vcf", "Tess", "tess@elsewhere.example")
        accounts.startAll()
        until("the address book") { people("tess").size == 1 }
        // Switched off, and Mail stopped before they were removed; or now signed in to at another server.
        accounts.addressBooks!!.stop(id)
        accounts.preferences.update { it.copy(contactsOff = setOf(id)) }
        accounts.startAll()
        assertEquals(emptyList(), people("tess"))
        assertEquals(emptyList(), folder.listDirectoryEntries())
    }

    @Test
    fun `contacts refused or failing change nothing of the mail's sign-in`() {
        contacts.password = "another"
        accounts.startAll()
        until("the refusal") { account()["contacts"]["problem"].asText() == "refused" }
        assertEquals("signed-in", account()["state"].asText())
        assertNull(accounts.run(id)!!.problemOf(0))
        assertEquals(1, contacts.asked.size)
        assertTrue(accounts.checkNow().keys.none { it == email })
        // Off, there is nothing to say.
        call("PUT", "/api/accounts/$id", """{"contacts":false}""")
        assertTrue(account()["contacts"]["problem"].isNull)
        assertFalse(logged.any { contacts.password in it || "1234567" in it })
    }
}
