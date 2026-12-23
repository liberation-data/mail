package org.liberationdata.mail.gmail

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.sync.SyncProblem
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A made-up token against a local token endpoint: refreshed when near expiry, written back owner-only. */
class OAuthTokenTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private var calls = 0
    private var status = 200
    private var form = ""
    private var error = "invalid_grant"

    init {
        server.createContext("/token") { ex ->
            calls++
            form = ex.requestBody.readAllBytes().decodeToString()
            val body = if (status == 200) """{"access_token":"fresh-access","expires_in":3599,"token_type":"Bearer"}""" else """{"error":"$error"}"""
            ex.sendResponseHeaders(status, body.length.toLong())
            ex.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    private fun tokenFile(expiry: String): java.nio.file.Path {
        val dir = Files.createTempDirectory("token-test")
        val f = dir.resolve("token.json")
        Files.writeString(f, """{"token":"old-access","refresh_token":"made-up-refresh","token_uri":"http://127.0.0.1:${server.address.port}/token","client_id":"cid","client_secret":"csecret","scopes":["https://www.googleapis.com/auth/gmail.modify"],"expiry":"$expiry"}""")
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"))
        return f
    }

    @Test
    fun `a current token is used as it is`() {
        val t = OAuthToken(tokenFile("2999-01-01T00:00:00Z"))
        assertEquals("old-access", t.accessToken())
        assertEquals(0, calls)
    }

    @Test
    fun `an expired token is refreshed and written back 0600`() {
        val f = tokenFile("2020-01-01T00:00:00Z")
        val now = Instant.parse("2026-12-16T00:00:00Z")
        val t = OAuthToken(f, clock = { now })
        assertEquals("fresh-access", t.accessToken())
        assertEquals(1, calls)
        assertTrue("grant_type=refresh_token" in form && "refresh_token=made-up-refresh" in form)
        val saved = jacksonObjectMapper().readTree(f.toFile())
        assertEquals("fresh-access", saved["token"].asText())
        assertEquals("made-up-refresh", saved["refresh_token"].asText())
        assertEquals("2026-12-16T00:59:59Z", saved["expiry"].asText())
        assertEquals("cid", saved["client_id"].asText())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)))
        // No temp file is left beside it.
        assertEquals(listOf("token.json"), Files.list(f.parent).map { it.fileName.toString() }.toList())
        // And it is not refreshed again while current.
        t.accessToken()
        assertEquals(1, calls)
    }

    @Test
    fun `a refused refresh says so without the secrets`() {
        status = 400
        val e = assertFailsWith<IllegalStateException> { OAuthToken(tokenFile("2020-01-01T00:00:00Z")).accessToken() }
        assertTrue("invalid_grant" in e.message!!)
        assertTrue("made-up-refresh" !in e.message!! && "csecret" !in e.message!!)
    }

    @Test
    fun `only invalid_grant ends the sign-in - Google down for a moment, or turning Mail away for now, does not`() {
        status = 400
        assertFailsWith<SignInEndedException> { OAuthToken(tokenFile("2020-01-01T00:00:00Z")).accessToken() }
        for ((code, said) in listOf(500 to "internal_failure", 503 to "", 429 to "rate_limit_exceeded")) {
            status = code
            error = said
            val e = assertFailsWith<IllegalStateException> { OAuthToken(tokenFile("2020-01-01T00:00:00Z")).accessToken() }
            assertEquals(SyncProblem.FAILED, SyncProblem.of(e), "HTTP $code")
        }
    }

    @Test
    fun `expiry formats google-auth writes`() {
        assertEquals(Instant.parse("2026-12-15T20:51:55Z"), OAuthToken.parseExpiry("2026-12-15T20:51:55Z"))
        assertEquals(Instant.parse("2026-12-15T20:51:55.123456Z"), OAuthToken.parseExpiry("2026-12-15T20:51:55.123456"))
    }
}
