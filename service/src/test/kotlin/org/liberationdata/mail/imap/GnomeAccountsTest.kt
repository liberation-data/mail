package org.liberationdata.mail.imap

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import org.junit.jupiter.api.condition.EnabledIf
import org.liberationdata.mail.accounts.AccountEntry
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.FakeOnlineAccounts
import org.liberationdata.mail.accounts.FakeSecretService
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.OnlineAccounts
import org.liberationdata.mail.accounts.elsewhere
import org.liberationdata.mail.api.ApiServer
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
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Adding GNOME's accounts to Mail (#308): a made-up GNOME on a bus of the test's own, and GreenMail for the servers. */
@EnabledIf("canRun")
class GnomeAccountsTest {
    private val email = "bo@example.net"
    private val password = "made-up-app-password"
    private val green = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort()).apply { start(); setUser(email, email, password) }
    private val dir = Files.createTempDirectory("gnome-accounts-test")
    private val bus = FakeSecretService(dir)
    private val gnome = FakeOnlineAccounts(bus.connect())
    private val store = MailStore(dir.resolve("mail.db"))
    private val secrets = MemorySecrets()
    private val list = AccountList(dir.resolve("accounts.json"))
    private val logged = java.util.Collections.synchronizedList(mutableListOf<String>())
    private fun accounts(sync: Boolean) = Accounts(
        store, secrets, list, ContentFiles(dir), null, gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null,
        sync = sync, everyMillis = 200, log = { logged += it }, gnome = OnlineAccounts(bus::connect),
    )
    private val accounts = accounts(sync = false)
    private val id = Ids.account(email, "imap")
    private val json = jacksonObjectMapper()
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, secret = "s".repeat(64), accounts = accounts).apply { start() }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        server.stop()
        accounts.runs().forEach { it.stop() }
        gnome.close()
        bus.close()
        green.stop()
        store.close()
        dir.deleteRecursively()
    }

    private fun addImap(goa: String = "i1", pw: String = password) =
        gnome.addImap(goa, email, pw, "ImapHost" to "127.0.0.1:${green.imap.port}", "ImapUseSsl" to false, "SmtpHost" to "")

    private fun call(method: String, path: String, body: Any? = null, secret: Boolean = true): Pair<Int, Map<String, Any?>> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) req.header("Content-Type", "application/json")
        if (secret) req.header("X-Mail-Secret", "s".repeat(64))
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to json.readValue(it.body()) }
    }

    private fun offered() = call("GET", "/api/accounts/gnome").second["accounts"]
    private fun row(goa: String, email: String, kind: String, service: String, inMail: Boolean) = mapOf("id" to goa, "email" to email, "kind" to kind, "service" to service, "inMail" to inMail)

    @Test
    fun `GNOME's are listed, those Mail has marked, and one it can't reach safely left out`() {
        assertEquals(emptyList<Any>(), offered())
        addImap()
        gnome.addGoogle("g1", "ada@example.org")
        gnome.addGoogle("g2", "cy@example.org")
        gnome.addImap("i2", "di@example.org", "made-up", "ImapUseSsl" to false)
        list.update { it + AccountEntry("ada@example.org") }
        assertEquals(
            listOf(row("g1", "ada@example.org", "google", "Gmail", true), row("i1", email, "imap", "127.0.0.1", false), row("g2", "cy@example.org", "google", "Gmail", false)),
            offered(),
        )
        assertEquals(403, call("POST", "/api/accounts/gnome", mapOf("id" to "i1"), secret = false).first)
    }

    @Test
    fun `one is added with its password left in GNOME, and signed out of, stays there`() {
        addImap()
        val (code, view) = call("POST", "/api/accounts/gnome", mapOf("id" to "i1"))
        assertEquals(listOf(200, id, "signed-in", true), listOf(code, view["id"], view["state"], view["gnome"]))
        assertNull(secrets.get("imap:$email"))
        assertFalse(password in Files.readString(dir.resolve("accounts.json")) || logged.any { password in it })
        // Nothing of it is waited for in a keyring.
        assertFalse(list.elsewhere(secrets))
        accounts.run(id)!!.engine.run()
        assertEquals(listOf(row("i1", email, "imap", "127.0.0.1", true)), offered())
        assertEquals(200, call("DELETE", "/api/accounts/$id").first)
        assertEquals(emptyList(), accounts.all())
        assertEquals(listOf(row("i1", email, "imap", "127.0.0.1", false)), offered())
    }

    @Test
    fun `one that can't be added says why, and nothing is kept`() {
        fun add(goa: String) = call("POST", "/api/accounts/gnome", mapOf("id" to goa))
        assertEquals(404, add("nobody").first)
        gnome.addGoogle("g1", "ada@example.org")
        assertEquals(404, add("g1").first)
        addImap(pw = "another")
        assertEquals(401, add("i1").first)
        gnome.locked = true
        assertEquals(400 to "GNOME didn't give Mail this account's password. If your keyring is locked, unlock it, then try again.", add("i1").let { it.first to it.second["error"] })
        assertEquals(emptyList(), accounts.all())
    }

    @Test
    fun `switched off in GNOME, its mail stays and it is said, and on again it goes on by itself`() {
        addImap()
        accounts.addGnome("i1")
        accounts.runs().forEach { it.stop() }
        gnome.switchOff("i1")
        assertEquals(listOf("signed-out"), accounts.all().map { it.state })
        // Mail starts while it is off.
        val later = accounts(sync = true).apply { startAll() }
        try {
            await { later.run(id)?.state == "signed-out" }
            assertEquals(listOf(id), later.ids())
            addImap()
            await { later.run(id)?.state == "signed-in" && later.all().single().state == "signed-in" }
            // It isn't given for now: that is no word on the account.
            gnome.locked = true
            assertEquals("signed-in", later.all().single().state)
        } finally {
            later.runs().forEach { it.stop() }
        }
    }

    @Test
    fun `one Mail has with a password of its own isn't replaced, and one added again in GNOME goes on with that`() {
        addImap()
        accounts.addGnome("i1")
        gnome.switchOff("i1")
        addImap("i9")
        assertEquals(listOf(row("i9", email, "imap", "127.0.0.1", false)), offered())
        assertEquals(200, call("POST", "/api/accounts/gnome", mapOf("id" to "i9")).first)
        assertEquals(listOf("i9"), list.all().map { it.gnome })
        // Signed in to by hand: Mail's own from then on.
        accounts.addImap(ImapRequest(email = email, service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = green.imap.port, imapSecurity = Security.NONE), password)
        assertEquals(listOf(null), list.all().map { it.gnome })
        assertEquals(password, secrets.get("imap:$email"))
        assertEquals(400, call("POST", "/api/accounts/gnome", mapOf("id" to "i9")).first)
    }

    private fun await(what: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000
        while (!what()) {
            assertTrue(System.nanoTime() < until, "waited too long: $logged")
            Thread.sleep(50)
        }
    }

    companion object {
        @JvmStatic fun canRun() = FakeSecretService.canRun
    }
}
