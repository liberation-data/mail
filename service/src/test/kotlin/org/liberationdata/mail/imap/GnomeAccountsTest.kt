package org.liberationdata.mail.imap

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.GreenMailUtil
import com.icegreen.greenmail.util.ServerSetup
import org.junit.jupiter.api.condition.EnabledIf
import org.liberationdata.mail.accounts.AccountEntry
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.FakeOnlineAccounts
import org.liberationdata.mail.accounts.FakeSecretService
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.OnlineAccounts
import org.liberationdata.mail.accounts.SecretNotRemovedException
import org.liberationdata.mail.accounts.Secrets
import org.liberationdata.mail.accounts.elsewhere
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.contacts.AddressBooks
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Adding GNOME's accounts to Mail (#308): a made-up GNOME on a bus of the test's own, and GreenMail for the servers. */
@EnabledIf("canRun")
class GnomeAccountsTest {
    private val email = "bo@example.net"
    private val password = "made-up-app-password"
    private val green = GreenMail(arrayOf(ServerSetup.PROTOCOL_IMAP, ServerSetup.PROTOCOL_SMTP).map { ServerSetup(0, "127.0.0.1", it).dynamicPort() }.toTypedArray()).apply { start(); setUser(email, email, password) }
    private val dir = Files.createTempDirectory("gnome-accounts-test")
    private val bus = FakeSecretService(dir)
    private val gnome = FakeOnlineAccounts(bus.connect())
    private val store = MailStore(dir.resolve("mail.db"))
    private val secrets = MemorySecrets()
    private val list = AccountList(dir.resolve("accounts.json"))
    private val logged = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val connections = AtomicInteger()
    private fun accounts(sync: Boolean, addressBooks: AddressBooks? = null, secrets: Secrets = this.secrets) = Accounts(
        store, secrets, list, ContentFiles(dir), null, gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null,
        sync = sync, everyMillis = 200, log = { logged += it }, addressBooks = addressBooks, gnome = OnlineAccounts { connections.incrementAndGet(); bus.connect() },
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

    private fun addImap(goa: String = "i1", pw: String = password, vararg smtp: Pair<String, Any> = arrayOf("SmtpHost" to "")) =
        gnome.addImap(goa, email, pw, "ImapHost" to "127.0.0.1:${green.imap.port}", "ImapUseSsl" to false, *smtp)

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
    fun `one whose servers were lost with the list of accounts (#837) is offered, and goes on with GNOME's`() {
        addImap()
        list.update { it + AccountEntry(email, provider = "imap") }
        // From when it was signed in to by hand.
        secrets.put(id, "from-before")
        assertEquals("signed-out", accounts.all().single().state)
        assertEquals(listOf(row("i1", email, "imap", "127.0.0.1", false)), offered())
        val (code, view) = call("POST", "/api/accounts/gnome", mapOf("id" to "i1"))
        assertEquals(listOf(200, id, "signed-in", true), listOf(code, view["id"], view["state"], view["gnome"]))
        assertEquals(1, accounts.all().size)
        assertNull(secrets.get(id), "GNOME's is used now, and signing out would leave Mail's own")
    }

    @Test
    fun `Mail's own password neither removed nor noted to be, the account isn't GNOME's yet, and adding it again removes it`() {
        addImap()
        list.update { it + AccountEntry(email, provider = "imap") }
        secrets.put(id, "from-before")
        var locked = true
        val accounts = accounts(sync = false, secrets = object : Secrets by secrets {
            override fun delete(name: String, ask: Boolean) = if (locked) throw SecretNotRemovedException(IllegalStateException("locked")) else secrets.delete(name, ask)
        })
        try {
            // Where it would be noted can't be written.
            val left = Files.createDirectory(dir.resolve("left-in-keyring"))
            assertFailsWith<java.io.IOException> { accounts.addGnome("i1") }
            assertEquals(listOf(AccountEntry(email, provider = "imap")), list.all())
            Files.delete(left)
            locked = false
            assertEquals("signed-in", accounts.addGnome("i1")?.state)
            assertNull(secrets.get(id))
        } finally {
            accounts.runs().forEach { it.stop() }
        }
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
        // GNOME has no SMTP server for it: that is put right there too.
        assertContains(assertFailsWith<SendRefusedException> { accounts.run(id)!!.outbox.send(id, SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = "send-id-no-smtp-0")) }.message!!, "in GNOME’s Settings, under Online Accounts")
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
        assertEquals(401 to "127.0.0.1 turned down the password GNOME has. Sign in to it again in GNOME’s Settings, under Online Accounts.", add("i1").let { it.first to it.second["error"] })
        gnome.locked = true
        assertEquals(400 to "GNOME didn't give Mail this account's password. If your keyring is locked, unlock it, then try again.", add("i1").let { it.first to it.second["error"] })
        // GNOME not answering isn't the account gone.
        gnome.close()
        assertEquals(400, add("i1").first)
        assertEquals(emptyList(), accounts.all())
    }

    @Test
    fun `a password turned down is said, and a new one in GNOME is taken up by all its work`() {
        addImap()
        accounts.addGnome("i1")
        accounts.runs().forEach { it.stop() }
        addImap(pw = "from-before")
        val later = accounts(sync = true).apply { startAll() }
        try {
            await { later.all().single().state == "refused" && later.run(id)?.idle?.running == false }
            addImap()
            await { later.all().single().state == "signed-in" && later.run(id)?.idle?.running == true }
        } finally {
            later.runs().forEach { it.stop() }
        }
    }

    @Test
    fun `sends with the name and password GNOME has for its SMTP server, and says where they are put right`() {
        val smtp = arrayOf("SmtpHost" to "127.0.0.1:${green.smtp.port}", "SmtpUseTls" to false, "SmtpUserName" to "bo-sends")
        green.setUser("bo-sends@example.net", "bo-sends", "made-up-for-sending")
        addImap(smtp = smtp)
        accounts.addGnome("i1")
        fun send(sendId: String) = accounts.run(id)!!.outbox.send(id, SendRequest(to = "tess@example.com", subject = "Hello", text = "Hi.", html = "<p>Hi.</p>", sendId = sendId))
        assertContains(assertFailsWith<SendRefusedException> { send("send-id-refused-0") }.message!!, "sign in to this account again in GNOME’s Settings, under Online Accounts.")
        assertEquals("send-refused", accounts.all().single().state)
        gnome.locked = true
        assertContains(assertFailsWith<NotSentException> { send("send-id-locked-00") }.message!!, "Nothing was sent: GNOME didn't give Mail the password")
        assertFalse(accounts.waitsForKeyring(id))
        gnome.locked = false
        gnome.setSmtpPassword("i1", "made-up-for-sending")
        send("send-id-goes-0000")
        assertEquals("signed-in", accounts.all().single().state)
        assertFalse(logged.any { "made-up" in it })
    }

    @Test
    fun `contacts turned down before are tried again at the start, and GNOME is asked once for all the accounts`() {
        val icloud = ImapSettings(Presets.ICLOUD, null, "imap.mail.me.com", 993, username = email)
        list.save(listOf(AccountEntry(email, provider = "imap", imap = icloud, gnome = "i1"), AccountEntry("di@example.org", provider = "imap", imap = icloud, gnome = "i2")))
        val books = AddressBooks(dir.resolve("contacts")).apply { notAllowed(id) }
        assertEquals("refused", books.problem(id))
        // Nothing is synced or read: only started.
        val later = accounts(sync = false, books).apply { startAll() }
        assertNull(books.problem(id))
        connections.set(0)
        assertEquals(listOf("signed-out", "signed-out"), later.all().map { it.state })
        assertEquals(1, connections.get())
        later.runs().forEach { it.stop() }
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
    fun `switched off in GNOME while Mail is connected, nothing more comes in until it is on again`() {
        fun deliver(subject: String) = green.userManager.getUserByEmail(email).deliver(GreenMailUtil.createTextEmail(email, "tess@example.com", subject, "Hi.", green.imap.serverSetup))
        fun held() = store.held(id).size
        addImap()
        accounts.addGnome("i1")
        accounts.runs().forEach { it.stop() }
        val later = accounts(sync = true).apply { startAll() }
        val told = AtomicInteger()
        val listening = store.changes.listen { kind, ids -> if (kind == Changes.Kind.ACCOUNTS && id in ids) told.incrementAndGet() }
        try {
            deliver("On")
            await { held() == 1 && later.run(id)!!.idle!!.idles > 0 }
            val first = later.run(id)!!
            gnome.switchOff("i1")
            await { first.state == "signed-out" && first.idle!!.ended == "no-password" }
            deliver("Off")
            // A few rounds more, each asking GNOME again.
            val rounds = logged.count { "Sync failed" in it }
            await { logged.count { "Sync failed" in it } >= rounds + 3 }
            assertEquals(listOf(1, 1), listOf(held(), told.get()))
            addImap()
            await { held() == 2 && later.run(id)!!.let { it.state == "signed-in" && it.idle!!.running && it.idle!!.idles > 0 } }
            // No answer from GNOME isn't the account gone: mail goes on coming in.
            gnome.close()
            deliver("No answer")
            await { held() == 3 }
            assertEquals("signed-in", later.all().single().state)
        } finally {
            listening.close()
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
        // A Mail from before can still read a list with none of GNOME's.
        assertFalse("gnome" in Files.readString(dir.resolve("accounts.json")) || "smtpUsername" in Files.readString(dir.resolve("accounts.json")))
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
