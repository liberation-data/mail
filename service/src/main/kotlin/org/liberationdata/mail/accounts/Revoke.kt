package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Withdraws Mail's access to a Google account (Google's revoke endpoint, RFC 7009), as signing out does: the
 * permission then leaves the user's Google Account › Security › Your connections to third-party apps too.
 *
 * Given the sign-in's saved token (JSON), revokes its refresh token, which ends every access token from it. True when
 * Google says it is revoked, or that the token was already not valid (revoked elsewhere, or expired); false when Google
 * couldn't be reached or said otherwise, and the user is told to remove access in their Google account. Never logs
 * or shows the token.
 */
class GoogleRevoke(
    private val uri: String = "https://oauth2.googleapis.com/revoke",
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
) : (String) -> Boolean {
    private val json = jacksonObjectMapper()

    override fun invoke(token: String): Boolean {
        val doc = runCatching { json.readTree(token) }.getOrNull() ?: return false
        val secret = doc.path("refresh_token").asText(null)?.takeIf { it.isNotEmpty() } ?: doc.path("token").asText(null) ?: return false
        return try {
            val res = http.send(
                HttpRequest.newBuilder(URI.create(uri))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(GoogleSignIn.form("token" to secret)))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            res.statusCode() == 200 || (res.statusCode() == 400 && "invalid_token" in res.body())
        } catch (_: Exception) {
            false
        }
    }
}
