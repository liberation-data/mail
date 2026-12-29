package org.liberationdata.mail.accounts

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.contacts.AddressBooks
import org.liberationdata.mail.contacts.FakeGoogle
import org.liberationdata.mail.contacts.FakeGoogle.Companion.MAIL
import org.liberationdata.mail.contacts.GoogleContacts
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Two Gmail accounts and their contacts, at a made-up Google on this computer: off until asked for, in the browser, and
 * the sign-in Mail has safe however that ends.
 */
class GoogleAccountContactsTest {
    private val google = FakeGoogle()
    private val ada = "ada@gmail.example"
    private val bo = "bo@gmail.example"
    private val adaId = "gmail:$ada"
    private val boId = "gmail:$bo"
    private val dir = Files.createTempDirectory("google-contacts-test")
    private val folder = dir.resolve("contacts")
    private val store = MailStore(dir.resolve("mail.db"))
    private val logged = CopyOnWriteArrayList<String>()
    private val json = jacksonObjectMapper()
    private val secret = "s".repeat(64)

    /** Each write there was, how often it was read, and a keyring that can refuse a write, or not give what was just written. */
    private class Watched(val kept: Secrets = MemorySecrets()) : Secrets by kept {
        val written = CopyOnWriteArrayList<String>()
        val reads = AtomicInteger()
        @Volatile var locked = false
        /** The next write isn't found when it is first looked for: Secret Service took too long to answer. */
        @Volatile var slow = false
        private val missed = ConcurrentHashMap.newKeySet<String>()
        /** Which read from now on isn't answered in time; 0: none. */
        val miss = AtomicInteger()
        override fun get(name: String): String? {
            reads.incrementAndGet()
            if (miss.get() > 0 && miss.decrementAndGet() == 0) return null
            // Only by the sign-in itself, whose thread it is: not by the window asking how it goes.
            return if (Thread.currentThread().name == "sign-in" && missed.remove(name)) null else kept.get(name)
        }
        override fun put(name: String, value: String) {
            if (locked) throw IllegalStateException("locked")
            written += value
            kept.put(name, value)
            if (slow) missed += name
            slow = false
        }
    }

    /** The keyring of each Accounts made, as it would make one of [secrets] itself: stopped looking after each test (#731). */
    private val keyrings = CopyOnWriteArrayList<Keyring>()
    private fun keyring() = Keyring.of(secrets).also { keyrings += it }

    private val secrets = Watched().apply {
        put(ada, google.signIn(ada, MAIL).toString())
        put(bo, google.signIn(bo, MAIL).toString())
        written.clear()
    }
    private val list = AccountList(dir.resolve("accounts.json")).apply { save(listOf(AccountEntry(ada), AccountEntry(bo))) }
    private val signIn = GoogleSignIn(google.client, profileUrl = google.profileUrl)
    private val accounts = accounts()
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, secret = secret, accounts = accounts).apply { start() }
    private val http = HttpClient.newHttpClient()

    private fun accounts(signIn: GoogleSignIn = this.signIn) = Accounts(
        store, keyring(), list, ContentFiles(dir), null,
        gmailFor = { GmailClient(OAuthToken(it), RateLimiter(1e6, burst = 1e6), base = google.gmailUrl) }, signIn = signIn, everyMillis = 600_000, log = { logged += it },
        preferences = Preferences(dir.resolve("preferences.json")), revoke = GoogleRevoke(google.revokeUrl),
        addressBooks = AddressBooks(folder, { logged += it }, every = 30, firstWait = 30, unavailableWait = 50), peopleHttp = google.http(),
    )

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        stop(accounts)
        server.stop()
        keyrings.forEach { it.close() }
        google.close()
        store.close()
        dir.deleteRecursively()
        // Whatever happened: no one from the contacts, and no token, is in the log.
        for (word in listOf("Tess", "tess", "Moss", "moss", "at-", "rt-", "code-", "contacts.readonly")) assertTrue(logged.none { word in it }, "$word in $logged")
    }

    private fun stop(accounts: Accounts) {
        for (id in listOf(adaId, boId)) accounts.addressBooks!!.stop(id)
        accounts.runs().forEach { it.stop() }
    }

    private fun call(method: String, path: String, body: String? = null, withSecret: Boolean = true): Pair<Int, JsonNode> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) req.header("Content-Type", "application/json")
        if (withSecret) req.header("X-Mail-Secret", secret)
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to json.readTree(it.body()) }
    }

    private fun people(typed: String) = call("GET", "/api/people?q=$typed").second["people"].map { it["email"].asText() }
    private fun all() = call("GET", "/api/accounts").second
    private fun account(id: String = adaId) = all()["accounts"].first { it["id"].asText() == id }
    private fun contacts(id: String = adaId) = account(id)["contacts"].let { Triple(it["on"].asBoolean(), it["problem"].asText(null), it["ask"].asBoolean()) }
    private fun progress() = all()["signIn"]
    private fun token(of: String = ada) = json.readTree(secrets.get(of))

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) {
            assertTrue(System.nanoTime() < end, "still waiting: $what; $logged")
            Thread.sleep(10)
        }
    }

    /** Turns the switch on: what Google's page is asked, as the browser sees it. */
    private fun ask(id: String = adaId): Map<String, String> {
        val (status, said) = call("POST", "/api/accounts/sign-in", """{"contacts":"$id"}""")
        assertEquals(200, status)
        return GoogleSignIn.query(URI.create(said["url"].asText()).rawQuery)
    }

    /** The browser coming back from Google. */
    private fun back(asked: Map<String, String>, vararg q: Pair<String, String>): String =
        http.send(HttpRequest.newBuilder(URI.create(asked["redirect_uri"] + "?" + GoogleSignIn.form("state" to asked.getValue("state"), *q))).GET().build(), HttpResponse.BodyHandlers.ofString()).body()

    private fun allow(asked: Map<String, String>, email: String = ada, scopes: List<String> = listOf(MAIL, GoogleContacts.SCOPE), refresh: Boolean = true) =
        back(asked, "code" to google.allow(FakeGoogle.Grant(email, scopes, refresh)))

    private fun ended(): JsonNode {
        until("the end of it") { progress()["state"].asText() != "waiting" }
        return progress()
    }

    @Test
    fun `off and not asked for at sign-in, then asked for with the mail's permission, for the same account`() {
        google.put(ada, "1", "Tess", "tess@elsewhere.example")
        accounts.startAll()
        assertEquals(Triple(false, null, true), contacts())
        Thread.sleep(100)
        assertEquals(0, google.asked.size)
        val plain = GoogleSignIn.query(URI.create(call("POST", "/api/accounts/sign-in").second["url"].asText()).rawQuery)
        assertEquals(MAIL, plain["scope"])
        assertNull(plain["login_hint"])
        // To an address known already (#308): Google's page starts there, and asks for no more.
        val known = GoogleSignIn.query(URI.create(call("POST", "/api/accounts/sign-in", """{"email":"$ada"}""").second["url"].asText()).rawQuery)
        assertEquals(listOf(ada, "consent", plain["scope"]), listOf(known["login_hint"], known["prompt"], known["scope"]))
        // Not just switched on: there is nothing to read them with.
        assertEquals(409, call("PUT", "/api/accounts/$adaId", """{"contacts":true}""").first)
        assertEquals(404, call("POST", "/api/accounts/sign-in", """{"contacts":"imap:cy@example.org"}""").first)
        assertEquals(403, call("POST", "/api/accounts/sign-in", """{"contacts":"$adaId"}""", withSecret = false).first)

        val asked = ask()
        assertEquals(setOf(MAIL, GoogleContacts.SCOPE), asked["scope"]!!.split(' ').toSet())
        assertEquals(ada, asked["login_hint"])
        assertEquals("consent", asked["prompt"])
        assertEquals("offline", asked["access_type"])
        assertNull(asked["include_granted_scopes"])
        assertEquals("waiting" to adaId, progress().let { it["state"].asText() to it["contacts"].asText() })
        assertEquals(Triple(false, null, true), contacts())
        assertTrue("given its permission" in allow(asked))
        assertEquals("signed-in" to adaId, ended().let { it["state"].asText() to it["contacts"].asText() })
        assertEquals(Triple(true, null, false), contacts())
        until("its people") { people("tes") == listOf("tess@elsewhere.example") }
        assertEquals("signed-in", account()["state"].asText())
        // One write, and whole.
        assertEquals(setOf(MAIL, GoogleContacts.SCOPE), json.readTree(secrets.written.single())["scopes"].map { it.asText() }.toSet())
        assertTrue(google.good(token()["refresh_token"].asText(), ada))
        // The one before isn't revoked: that would end this one too.
        assertEquals(0, google.revoked.size)
        assertEquals(Triple(false, null, true), contacts(boId))
        assertTrue(google.asked.all { a -> google.good(a.token!!, ada) })
    }

    @Test
    fun `however it ends without a yes, the sign-in is as it was and the mail goes on`() {
        accounts.startAll()
        val run = accounts.run(adaId)
        val before = secrets.get(ada)
        fun nothingChanged(what: String, says: String) {
            val end = ended()
            assertEquals("failed", end["state"].asText(), what)
            assertTrue(says in end["error"].asText(), "$what: ${end["error"]}")
            assertEquals(before, secrets.get(ada), what)
            assertEquals(Triple(false, null, true), contacts(), what)
            assertEquals("signed-in", account()["state"].asText(), what)
            // Its work wasn't so much as stopped.
            assertTrue(accounts.run(adaId) === run, what)
        }
        back(ask(), "error" to "access_denied")
        nothingChanged("refused", "contacts stay off. Its mail works as before.")
        assertTrue("tick both boxes" in allow(ask(), scopes = listOf(MAIL)))
        nothingChanged("contacts unticked", "tick both boxes")
        allow(ask(), scopes = listOf(GoogleContacts.SCOPE))
        nothingChanged("mail unticked", "tick both boxes")
        allow(ask(), scopes = emptyList())
        nothingChanged("both unticked", "tick both boxes")
        assertTrue("another Google account" in allow(ask(), email = bo))
        nothingChanged("another account", "another Google account, so nothing was changed")
        allow(ask(), refresh = false)
        nothingChanged("no refresh token", "nothing was changed")
        back(ask(), "code" to "made-up")
        nothingChanged("a code Google doesn't take", "Google didn't accept the sign-in")
        google.exchange = { FakeGoogle.Reply(200, """{"access_tok""") }
        allow(ask())
        nothingChanged("cut off halfway", "Try again in a moment")
        google.exchange = null
        secrets.locked = true
        allow(ask())
        nothingChanged("a keyring that won't take it", "contacts stay off. Its mail works as before.")
        secrets.locked = false
        assertEquals(0, secrets.written.size)
        assertEquals(0, google.asked.size)
        assertEquals(0, google.revoked.size)
        // And after all that, yes.
        allow(ask())
        assertEquals("signed-in", ended()["state"].asText())
        assertEquals(Triple(true, null, false), contacts())
    }

    @Test
    fun `allowed, and the new sign-in can't be read back at once, the mail's work goes on and turning them on again does`() {
        google.put(ada, "1", "Tess", "tess@elsewhere.example")
        accounts.startAll()
        val run = accounts.run(adaId)!!
        secrets.slow = true
        allow(ask())
        assertEquals("failed", ended()["state"].asText())
        assertTrue(accounts.run(adaId) === run && !run.stopped)
        // Off, as it says, and Google's yes is kept: nothing more to ask.
        assertEquals(Triple(false, null, false), contacts())
        assertEquals(200, call("PUT", "/api/accounts/$adaId", """{"contacts":true}""").first)
        until("its people") { people("tes").size == 1 }
        assertEquals(Triple(true, null, false), contacts())
    }

    @Test
    fun `allowed but not read back, turning them on with a keyring that is slow again leaves the mail's work going on, as a restart does`() {
        google.put(ada, "1", "Tess", "tess@elsewhere.example")
        accounts.startAll()
        val run = accounts.run(adaId)!!
        secrets.slow = true
        allow(ask())
        ended()
        val kept = secrets.get(ada)
        // The work goes on with the sign-in before, and what it renews isn't written over the new one.
        assertTrue(google.good(run.google!!.accessToken(force = true), ada))
        assertEquals(kept, secrets.get(ada))
        // Given as the switch is looked at, not as the work is to start with it.
        secrets.miss.set(2)
        assertEquals(500, call("PUT", "/api/accounts/$adaId", """{"contacts":true}""").first)
        assertTrue(accounts.run(adaId) === run && !run.stopped)
        assertEquals("signed-in", account()["state"].asText())
        assertEquals(Triple(false, null, false), contacts())
        assertEquals(0, google.asked.size)

        stop(accounts)
        val again = accounts()
        try {
            again.startAll()
            assertTrue(GoogleContacts.SCOPE in again.run(adaId)!!.google!!.scopes)
            assertEquals(listOf("signed-in" to false), again.all().filter { it.id == adaId }.map { it.state to it.contacts!!.on })
            assertEquals(true, again.setContacts(adaId, true)!!.contacts!!.on)
            until("its people") { google.asked.size > 0 && again.addressBooks!!.people(setOf(adaId)).size == 1 }
        } finally {
            stop(again)
        }
    }

    @Test
    fun `work started again with a keyring that doesn't give the sign-in then leaves the work before going on`() {
        accounts.startAll()
        val run = accounts.run(adaId)!!
        // Given as it is looked for, not as the work is to start with it.
        secrets.miss.set(2)
        accounts.startAll()
        assertTrue(accounts.run(adaId) === run && !run.stopped)
    }

    @Test
    fun `turned on as the keyring doesn't give the sign-in, it says they aren't on, though the keyring gives it right after`() {
        accounts.startAll()
        allow(ask())
        ended()
        call("PUT", "/api/accounts/$adaId", """{"contacts":false}""")
        secrets.miss.set(1)
        val (status, said) = call("PUT", "/api/accounts/$adaId", """{"contacts":true}""")
        assertEquals(409, status)
        // Google did give it: what is said is what to do, not that Google said no.
        assertTrue("Turn it on again" in said["error"].asText(), said.toString())
        assertEquals(Triple(false, null, false), contacts())
        assertEquals(200, call("PUT", "/api/accounts/$adaId", """{"contacts":true}""").first)
        assertEquals(Triple(true, null, false), contacts())
    }

    @Test
    fun `asked again, or signed in to for mail, as Google's yes is being taken, that yes is for no one`() {
        accounts.startAll()
        val run = accounts.run(adaId)
        val before = secrets.get(ada)
        // Pressed twice: the second asking is the one that counts.
        var second = emptyMap<String, String>()
        val first = ask()
        google.exchange = { google.exchange = null; second = ask(); null }
        assertTrue("cancelled" in allow(first))
        assertEquals("waiting" to adaId, progress().let { it["state"].asText() to it["contacts"].asText() })
        assertEquals(before, secrets.get(ada))
        // A sign-in for mail takes its place: how that goes is its own.
        google.exchange = { google.exchange = null; call("POST", "/api/accounts/sign-in"); null }
        assertTrue("cancelled" in allow(second))
        assertEquals("waiting" to null, progress().let { it["state"].asText() to it["contacts"].asText(null) })
        assertEquals(before, secrets.get(ada))
        assertEquals(Triple(false, null, true), contacts())
        assertTrue(accounts.run(adaId) === run)
    }

    @Test
    fun `allowed, and the choice can't be written down, the mail goes on with the new sign-in and they stay off`() {
        accounts.startAll()
        val inTheWay = dir.resolve("preferences.json/x")
        Files.createDirectories(inTheWay)
        allow(ask())
        assertEquals("failed", ended()["state"].asText())
        assertTrue(GoogleContacts.SCOPE in accounts.run(adaId)!!.google!!.scopes)
        assertFalse(accounts.run(adaId)!!.stopped)
        assertEquals("signed-in", account()["state"].asText())
        assertEquals(Triple(false, null, false), contacts())
        assertEquals(0, google.asked.size)
        Files.delete(inTheWay)
        Files.delete(inTheWay.parent)
        assertEquals(200, call("PUT", "/api/accounts/$adaId", """{"contacts":true}""").first)
        until("a reading") { google.asked.size > 0 }
    }

    @Test
    fun `a renewed access token the keyring doesn't keep is logged by its kind, and the mail goes on with it`() {
        accounts.startAll()
        val before = secrets.get(ada)
        secrets.locked = true
        val run = accounts.run(adaId)!!
        val renewed = run.google!!.accessToken(force = true)
        assertTrue(google.good(renewed, ada))
        // Had, not asked for again.
        assertEquals(renewed, run.google!!.accessToken())
        assertEquals(before, secrets.get(ada))
        assertTrue(logged.any { "wasn't kept in the keyring (IllegalStateException)" in it }, logged.toString())
        assertFalse(run.stopped)
        secrets.locked = false
        assertEquals(run.google!!.accessToken(force = true), token()["token"].asText())
    }

    @Test
    fun `listing the accounts reads each one's sign-in once, as a locked keyring asks to be unlocked each time`() {
        secrets.reads.set(0)
        assertEquals(listOf(true, true), accounts.all().map { it.contacts!!.ask })
        assertEquals(2, secrets.reads.get())
    }

    @Test
    fun `cancelled in Mail, a yes that comes after is for no one`() {
        accounts.startAll()
        val before = secrets.get(ada)
        val asked = ask()
        assertEquals(200, call("DELETE", "/api/accounts/sign-in?contacts=${URLEncoder.encode(boId, "UTF-8")}").first)
        assertEquals("waiting", progress()["state"].asText())
        assertEquals(403, call("DELETE", "/api/accounts/sign-in?contacts=$adaId", withSecret = false).first)
        // As Google is being asked for the token: cancelled then, too.
        google.exchange = { call("DELETE", "/api/accounts/sign-in?contacts=$adaId"); null }
        assertTrue("cancelled" in allow(asked))
        assertEquals("cancelled", progress()["state"].asText())
        assertEquals(before, secrets.get(ada))
        assertEquals(Triple(false, null, true), contacts())
        // The listener is gone with it.
        val again = ask()
        google.exchange = null
        call("DELETE", "/api/accounts/sign-in?contacts=$adaId")
        runCatching { allow(again) }
        assertEquals(before, secrets.get(ada))
        assertEquals("cancelled", progress()["state"].asText())
    }

    @Test
    fun `left in the browser, or signed out of meanwhile, nothing is kept`() {
        val quick = accounts(GoogleSignIn(google.client, profileUrl = google.profileUrl, timeout = Duration.ofMillis(100)))
        val before = secrets.get(ada)
        quick.askContacts(adaId)
        until("giving up") { quick.signInState?.state == "failed" }
        assertTrue("too long" in quick.signInState!!.error!!)
        assertEquals(before, secrets.get(ada))

        accounts.startAll()
        val asked = ask()
        accounts.signOut(adaId)
        allow(asked)
        assertTrue("signed out of this account meanwhile" in ended()["error"].asText())
        assertNull(secrets.get(ada))
        assertEquals(listOf(boId), accounts.ids())
    }

    @Test
    fun `turned off, the copy goes and nothing is read, and on again needs no asking`() {
        google.put(ada, "1", "Tess", "tess@elsewhere.example")
        accounts.startAll()
        allow(ask())
        until("its people") { people("tes").size == 1 }
        val (status, off) = call("PUT", "/api/accounts/$adaId", """{"contacts":false}""")
        assertEquals(200 to false, status to off["contacts"]["on"].asBoolean())
        assertEquals(emptyList(), people("tes"))
        assertEquals(emptyList(), folder.listDirectoryEntries())
        Thread.sleep(50)
        val asked = google.asked.size
        Thread.sleep(150)
        assertEquals(asked, google.asked.size)
        // Google keeps its permission, which can't be given back alone: nothing is revoked, and the mail goes on.
        assertEquals(0, google.revoked.size)
        assertEquals("signed-in", account()["state"].asText())
        assertEquals(Triple(false, null, false), contacts())
        // Off after a restart too.
        stop(accounts)
        val again = accounts()
        again.startAll()
        Thread.sleep(100)
        assertEquals(asked, google.asked.size)
        stop(again)
        accounts.startAll()
        assertEquals(200, call("PUT", "/api/accounts/$adaId", """{"contacts":true}""").first)
        until("its people again") { people("tes").size == 1 }

        // Signed out of: the people, the choice and the whole grant.
        accounts.signOut(adaId)
        assertEquals(emptyList(), people("tes"))
        assertEquals(emptyList(), folder.listDirectoryEntries())
        assertEquals(1, google.revoked.size)
        assertEquals(emptySet(), accounts.preferences.get().contactsOn)
    }

    @Test
    fun `one account's permission taken back turns its contacts off, says so, and touches neither its mail nor the other's`() {
        google.put(ada, "1", "Tess", "tess@elsewhere.example")
        google.put(bo, "1", "Moss", "moss@elsewhere.example")
        accounts.startAll()
        allow(ask())
        ended()
        allow(ask(boId), email = bo)
        until("both") { people("tes").size == 1 && people("mos").size == 1 }
        google.answer = { a -> if (google.good(a.token!!, ada)) FakeGoogle.error(403, "PERMISSION_DENIED", "ACCESS_TOKEN_SCOPE_INSUFFICIENT") else null }
        until("the refusal") { contacts() == Triple(false, "refused", true) }
        assertEquals(emptyList(), people("tes"))
        assertEquals(listOf("moss@elsewhere.example"), people("mos"))
        assertEquals(Triple(true, null, false), contacts(boId))
        assertEquals("signed-in", account()["state"].asText())
        assertNull(accounts.run(adaId)!!.problemOf(0))
        assertFalse(folder.listDirectoryEntries().any { "tess" in Files.readString(it) })
        // Not asked for again by itself, after a restart neither.
        fun asked() = google.asked.count { google.good(it.token!!, ada) }
        val before = asked()
        accounts.startAll()
        Thread.sleep(150)
        assertEquals(before, asked())
        assertEquals(Triple(false, "refused", true), contacts())
        assertEquals(409, call("PUT", "/api/accounts/$adaId", """{"contacts":true}""").first)
        // Given again.
        google.answer = null
        allow(ask())
        until("its people again") { people("tes").size == 1 }
        assertEquals(Triple(true, null, false), contacts())
    }

    @Test
    fun `signed in to again for its mail alone, its contacts go off and say so`() {
        google.put(ada, "1", "Tess", "tess@elsewhere.example")
        accounts.startAll()
        allow(ask())
        until("its people") { people("tes").size == 1 }
        val plain = GoogleSignIn.query(URI.create(call("POST", "/api/accounts/sign-in").second["url"].asText()).rawQuery)
        assertEquals(MAIL, plain["scope"])
        allow(plain, scopes = listOf(MAIL))
        assertEquals("signed-in", ended()["state"].asText())
        assertEquals(Triple(false, "refused", true), contacts())
        assertEquals(emptyList(), people("tes"))
        assertEquals("signed-in", account()["state"].asText())
        // Off for good clears what it says.
        call("PUT", "/api/accounts/$adaId", """{"contacts":false}""")
        assertEquals(Triple(false, null, true), contacts())
    }

    @Test
    fun `an API that isn't on in the Google project is said once, and what was given is kept`() {
        google.put(ada, "1", "Tess", "tess@elsewhere.example")
        google.answer = { FakeGoogle.error(403, "PERMISSION_DENIED", "SERVICE_DISABLED") }
        accounts.startAll()
        allow(ask())
        until("it to be said") { contacts() == Triple(true, "unavailable", false) }
        until("a few more tries") { google.asked.size > 4 }
        assertEquals(1, logged.count { "People API" in it })
        google.answer = null
        until("its people") { people("tes").size == 1 }
        assertEquals(Triple(true, null, false), contacts())
    }

    @Test
    fun `a Mail without its Google client offers no contacts it can't ask for`() {
        val none = Accounts(store, keyring(), list, ContentFiles(dir), null, gmailFor = { GmailClient(OAuthToken(it), base = google.gmailUrl) }, signIn = null, sync = false, log = {}, addressBooks = AddressBooks(folder))
        assertTrue(none.all().all { it.contacts == null })
        secrets.put(ada, google.signIn(ada, MAIL, GoogleContacts.SCOPE).toString())
        assertNotEquals(null, none.all().first().contacts)
    }
}
