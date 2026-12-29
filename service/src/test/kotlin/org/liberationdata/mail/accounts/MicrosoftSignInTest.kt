package org.liberationdata.mail.accounts

import org.liberationdata.mail.graph.FakeMicrosoft
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Signing in to a Microsoft account against a made-up identity platform and Graph: nothing here reaches Microsoft. */
class MicrosoftSignInTest {
    private val ms = FakeMicrosoft()
    private val http = HttpClient.newHttpClient()
    private val client = MicrosoftClient("00000000-0000-0000-0000-000000000001", authority = ms.root)
    private val dir = Files.createTempDirectory("microsoft-sign-in-test")

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        ms.close()
        dir.deleteRecursively()
    }

    private fun signIn(again: String? = null, timeout: Duration = Duration.ofMinutes(1)): Triple<MicrosoftSignIn, Map<String, String>, CompletableFuture<Result<SignedIn>>> {
        val done = CompletableFuture<Result<SignedIn>>()
        val signIn = MicrosoftSignIn(client, graph = ms.base, timeout = timeout)
        val url = signIn.start(again) { done.complete(it) }
        assertTrue(url.startsWith("${ms.root}/common/oauth2/v2.0/authorize?"))
        return Triple(signIn, BrowserSignIn.query(URI.create(url).rawQuery), done)
    }

    /** The browser coming back from Microsoft to Mail's listener (on 127.0.0.1: the redirect names localhost). */
    private fun back(asked: Map<String, String>, vararg q: Pair<String, String>): HttpResponse<String> {
        val redirect = asked.getValue("redirect_uri").replace("//localhost:", "//127.0.0.1:")
        return http.send(HttpRequest.newBuilder(URI.create(redirect + "?" + BrowserSignIn.form(*q))).GET().build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `asks Microsoft for a lasting sign-in to read the mail, with PKCE, back to localhost on this computer, no secret`() {
        val (_, asked, _) = signIn()
        assertEquals(client.clientId, asked["client_id"])
        assertEquals("code", asked["response_type"])
        assertEquals("query", asked["response_mode"])
        assertEquals("S256", asked["code_challenge_method"])
        assertEquals("select_account", asked["prompt"])
        val scopes = asked.getValue("scope").split(' ')
        assertTrue("offline_access" in scopes && "https://graph.microsoft.com/Mail.ReadWrite" in scopes && "https://graph.microsoft.com/User.Read" in scopes)
        // Microsoft ignores the port of a localhost redirect, so the registration names http://localhost alone.
        assertTrue(asked.getValue("redirect_uri").matches(Regex("http://localhost:\\d+/")))
        assertTrue(asked.getValue("state").length >= 40)
        assertFalse(asked.containsKey("client_secret"))
    }

    @Test
    fun `signs in, the code exchanged with its verifier, and the account's address and name are those Graph's me gives`() {
        val (_, asked, done) = signIn()
        val page = back(asked, "state" to asked.getValue("state"), "code" to "code-1")
        assertEquals(200, page.statusCode())
        assertTrue("Microsoft has given its permission for ada@example.org" in page.body())
        val signed = done.get(5, TimeUnit.SECONDS).getOrThrow()
        assertEquals("ada@example.org", signed.email)
        // Only what renewing needs is kept: the refresh token, never the access token.
        assertEquals(ms.refreshToken(1), signed.token.path("refresh_token").asText())
        assertFalse(signed.token.has("token"))
        assertFalse(signed.token.has("client_secret"))
        assertEquals("Ada Lovelace", signed.token.path("name").asText())
        assertEquals("${ms.root}/common/oauth2/v2.0/token", signed.token.path("token_uri").asText())
        val sent = ms.tokenRequests.single()
        assertEquals("authorization_code", sent["grant_type"])
        assertEquals(asked["redirect_uri"], sent["redirect_uri"])
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(sent.getValue("code_verifier").toByteArray()))
        assertEquals(asked["code_challenge"], challenge)
    }

    @Test
    fun `turns away an answer without this sign-in's state, and keeps waiting`() {
        val (_, asked, done) = signIn()
        assertEquals(400, back(asked, "state" to "forged", "code" to "evil").statusCode())
        assertEquals(400, back(asked, "code" to "evil").statusCode())
        assertTrue(ms.tokenRequests.isEmpty() && ms.refusedTokenRequests.isEmpty())
        assertFalse(done.isDone)
        assertEquals(200, back(asked, "state" to asked.getValue("state"), "code" to "code-1").statusCode())
        assertEquals("ada@example.org", done.get(5, TimeUnit.SECONDS).getOrThrow().email)
    }

    @Test
    fun `says so when permission wasn't given, when Microsoft refuses the code, or when reading the mail wasn't allowed`() {
        val (_, asked, done) = signIn()
        back(asked, "state" to asked.getValue("state"), "error" to "access_denied", "error_description" to "The user has denied access")
        assertEquals("Microsoft wasn't given permission, so Mail isn't signed in.", done.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message)

        ms.codeError = "invalid_grant"
        val (_, asked2, done2) = signIn()
        back(asked2, "state" to asked2.getValue("state"), "code" to "code-2")
        val message = done2.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message!!
        assertTrue("invalid_grant" in message && "code-2" !in message, message)

        ms.codeError = null
        ms.grantedScope = "openid offline_access https://graph.microsoft.com/User.Read"
        val (_, asked3, done3) = signIn()
        back(asked3, "state" to asked3.getValue("state"), "code" to "code-3")
        assertTrue("permission to read your mail" in done3.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message!!)
    }

    @Test
    fun `signing in again must be to the same account`() {
        val (_, asked, done) = signIn(again = "bob@example.org")
        assertEquals("bob@example.org", asked["login_hint"])
        assertNull(asked["prompt"])
        back(asked, "state" to asked.getValue("state"), "code" to "code-1")
        assertTrue("another Microsoft account" in done.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message!!)
    }

    @Test
    fun `cancelled, the answer that comes after is for no one, and one waited for too long gives up`() {
        val (signIn, asked, done) = signIn()
        signIn.cancel()
        assertEquals("The sign-in was cancelled.", done.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message)
        assertTrue(runCatching { back(asked, "state" to asked.getValue("state"), "code" to "code-1") }.map { it.statusCode() != 200 }.getOrDefault(true))
        assertTrue(ms.tokenRequests.isEmpty() && ms.refusedTokenRequests.isEmpty())

        val (_, _, slow) = signIn(timeout = Duration.ofMillis(200))
        assertTrue("too long" in slow.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message!!)
    }

    @Test
    fun `Mail's Microsoft client is read from the first file there, and with none Microsoft accounts can't be added`() {
        val home = dir.resolve("home")
        val own = home.resolve(".config/mail/microsoft-client.json")
        val bundled = dir.resolve("bundled.json")
        val env = { vars: Map<String, String> -> { name: String -> vars[name] } }
        assertEquals(listOf(own, bundled), microsoftClientFiles(env(mapOf("MAIL_BUNDLED_MICROSOFT_CLIENT" to bundled.toString())), home))
        // With another home folder, the account's own is looked in too (#646).
        val account = dir.resolve("account")
        assertEquals(listOf(own, account.resolve(".config/mail/microsoft-client.json")), microsoftClientFiles(env(emptyMap()), home, account))
        assertEquals(listOf(bundled), microsoftClientFiles(env(mapOf("MAIL_MICROSOFT_CLIENT" to bundled.toString())), home))
        val logged = mutableListOf<String>()
        assertNull(findMicrosoftClient(listOf(own, bundled)) { logged += it })
        bundled.writeText("""{"client_id": "11111111-2222-3333-4444-555555555555"}""")
        assertEquals(MicrosoftClient("11111111-2222-3333-4444-555555555555"), findMicrosoftClient(listOf(own, bundled)) { logged += it })
        assertEquals("https://login.microsoftonline.com/common/oauth2/v2.0/authorize", MicrosoftClient("x").authUri)
        // A file that isn't a client is passed over, by its error's class alone.
        Files.createDirectories(own.parent)
        own.writeText("""{"client_id": "not a guid"}""")
        assertEquals("11111111-2222-3333-4444-555555555555", findMicrosoftClient(listOf(own, bundled)) { logged += it }?.clientId)
        assertTrue(logged.any { "passed over" in it && "not a guid" !in it })
        assertFailsWith<IllegalArgumentException> { MicrosoftClient.load(own) }
    }
}
