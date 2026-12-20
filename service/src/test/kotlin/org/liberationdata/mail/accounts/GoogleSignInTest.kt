package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The desktop sign-in against a made-up Google on localhost: nothing here reaches Google. */
class GoogleSignInTest {
    private val json = jacksonObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val exchanged = mutableListOf<Map<String, String>>()
    private var grantedScope = "https://www.googleapis.com/auth/gmail.modify"
    private var tokenStatus = 200
    private val google = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/token") { ex ->
            exchanged += GoogleSignIn.query(String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8))
            val body = if (tokenStatus == 200) json.writeValueAsBytes(mapOf("access_token" to "at-1", "refresh_token" to "rt-1", "expires_in" to 3599, "scope" to grantedScope))
            else json.writeValueAsBytes(mapOf("error" to "invalid_grant"))
            ex.sendResponseHeaders(tokenStatus, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        createContext("/profile") { ex ->
            val ok = ex.requestHeaders.getFirst("Authorization") == "Bearer at-1"
            val body = json.writeValueAsBytes(if (ok) mapOf("emailAddress" to "alex@example.com") else mapOf("error" to "no"))
            ex.sendResponseHeaders(if (ok) 200 else 401, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        start()
    }
    private val base = "http://127.0.0.1:${google.address.port}"
    private val client = OAuthClient("client-1", "secret-1", authUri = "$base/auth", tokenUri = "$base/token")

    @AfterTest
    fun stop() = google.stop(0)

    private fun signIn(timeout: Duration = Duration.ofMinutes(1)): Pair<Map<String, String>, CompletableFuture<Result<SignedIn>>> {
        val done = CompletableFuture<Result<SignedIn>>()
        val url = GoogleSignIn(client, profileUrl = "$base/profile", timeout = timeout).start { done.complete(it) }
        assertTrue(url.startsWith("$base/auth?"))
        return GoogleSignIn.query(URI.create(url).rawQuery) to done
    }

    /** The browser coming back from Google to Mail's listener. */
    private fun back(asked: Map<String, String>, vararg q: Pair<String, String>): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI.create(asked["redirect_uri"] + "?" + GoogleSignIn.form(*q))).GET().build(), HttpResponse.BodyHandlers.ofString())

    @Test
    fun `asks Google for a lasting sign-in to Gmail, with PKCE, and back to a listener on this computer only`() {
        val (asked, _) = signIn()
        assertEquals("client-1", asked["client_id"])
        assertEquals("code", asked["response_type"])
        assertEquals("https://www.googleapis.com/auth/gmail.modify", asked["scope"])
        assertEquals("S256", asked["code_challenge_method"])
        assertEquals("offline", asked["access_type"])
        assertTrue(asked["redirect_uri"]!!.matches(Regex("http://127\\.0\\.0\\.1:\\d+/")))
        assertTrue(asked["state"]!!.length >= 40)
    }

    @Test
    fun `signs in, the code exchanged with its verifier, and the account is the one Gmail names`() {
        val (asked, done) = signIn()
        val page = back(asked, "state" to asked["state"]!!, "code" to "code-1")
        assertEquals(200, page.statusCode())
        assertTrue("its permission for alex@example.com" in page.body())
        // The page names the app as the window does.
        assertTrue("<title>Liberation Mail</title>" in page.body() && ">Liberation Mail</h1>" in page.body())
        val signed = done.get(5, TimeUnit.SECONDS).getOrThrow()
        assertEquals("alex@example.com", signed.email)
        assertEquals("rt-1", signed.token.path("refresh_token").asText())
        assertEquals("client-1", signed.token.path("client_id").asText())
        val sent = exchanged.single()
        assertEquals("code-1", sent["code"])
        assertEquals(asked["redirect_uri"], sent["redirect_uri"])
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(sent["code_verifier"]!!.toByteArray()))
        assertEquals(asked["code_challenge"], challenge)
    }

    @Test
    fun `the signed-in page always reaches the browser whole before the listener goes`() {
        // Stopping the listener at once could cut the page short, and the browser then asked a closed port again.
        repeat(25) {
            val (asked, done) = signIn()
            val page = back(asked, "state" to asked["state"]!!, "code" to "code-$it")
            assertEquals(200, page.statusCode())
            assertTrue("You can close this tab" in page.body())
            assertTrue(done.get(5, TimeUnit.SECONDS).isSuccess)
        }
    }

    @Test
    fun `turns away a request without this sign-in's state, and keeps waiting`() {
        val (asked, done) = signIn()
        assertEquals(400, back(asked, "state" to "forged", "code" to "evil").statusCode())
        assertEquals(400, back(asked, "code" to "evil").statusCode())
        assertTrue(exchanged.isEmpty())
        assertTrue(!done.isDone)
        assertEquals(200, back(asked, "state" to asked["state"]!!, "code" to "code-1").statusCode())
        assertEquals("alex@example.com", done.get(5, TimeUnit.SECONDS).getOrThrow().email)
    }

    @Test
    fun `says so when permission wasn't given, or was only partly given`() {
        val (asked, done) = signIn()
        back(asked, "state" to asked["state"]!!, "error" to "access_denied")
        assertTrue("wasn't given permission" in done.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message!!)

        grantedScope = "openid"
        val (asked2, done2) = signIn()
        back(asked2, "state" to asked2["state"]!!, "code" to "code-2")
        assertTrue("leave that box ticked" in done2.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message!!)
    }

    @Test
    fun `says so when Google refuses the code, naming the error but nothing sent`() {
        tokenStatus = 400
        val (asked, done) = signIn()
        back(asked, "state" to asked["state"]!!, "code" to "code-1")
        val message = done.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message!!
        assertTrue("invalid_grant" in message)
        assertTrue("code-1" !in message && "secret-1" !in message)
    }

    @Test
    fun `gives up after a while, and its listener goes`() {
        val (asked, done) = signIn(timeout = Duration.ofMillis(200))
        assertTrue("too long" in done.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message!!)
        Thread.sleep(200)
        assertTrue(runCatching { back(asked, "state" to asked["state"]!!, "code" to "late") }.isFailure)
    }

    @Test
    fun `a newer sign-in ends the one before`() {
        val signIn = GoogleSignIn(client, profileUrl = "$base/profile")
        val first = CompletableFuture<Result<SignedIn>>()
        signIn.start { first.complete(it) }
        signIn.start { }
        assertTrue("newer sign-in" in first.get(5, TimeUnit.SECONDS).exceptionOrNull()!!.message!!)
    }

    @Test
    fun `a damaged client file turns sign-in off without quoting it`() {
        val file = java.nio.file.Files.createTempFile("client", ".json")
        try {
            java.nio.file.Files.writeString(file, "{\"installed\": {\"client_secret\": made-up-secret-word}}")
            val logged = mutableListOf<String>()
            kotlin.test.assertNull(oauthClientAt(file) { logged += it })
            kotlin.test.assertTrue(logged.single().contains("signing in is off"))
            kotlin.test.assertFalse(logged.single().contains("made-up-secret-word"))
            kotlin.test.assertNull(oauthClientAt(file.resolveSibling("missing-client.json")) { logged += it })
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }
}
