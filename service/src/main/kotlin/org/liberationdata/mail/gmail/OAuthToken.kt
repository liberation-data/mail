package org.liberationdata.mail.gmail

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** Where a token is kept between runs: a file (the command line, tests) or the system keyring (the app). */
interface TokenStore {
    /** What is kept, or null when nothing is. Named in errors by [describe], never by its contents. */
    fun read(): ObjectNode?
    fun write(node: ObjectNode)
    fun describe(): String
}

/** The token in a file, google-auth's format, written owner-only (0600) by a rename so it is never half-written. */
class FileTokenStore(private val file: Path) : TokenStore {
    private val json = jacksonObjectMapper()

    override fun read(): ObjectNode? = if (Files.isRegularFile(file)) json.readTree(file.toFile()) as? ObjectNode else null

    override fun write(node: ObjectNode) {
        val dir = file.toAbsolutePath().parent
        val owner = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val tmp = Files.createTempFile(dir, ".token-", ".tmp", owner)
        try {
            Files.write(tmp, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(node))
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    override fun describe() = "the OAuth token at $file"
}

/**
 * The saved OAuth token, in the format Python's google-auth writes (`token`, `refresh_token`, `token_uri`,
 * `client_id`, `client_secret`, `scopes`, `expiry`), kept in a [TokenStore]. An access token near its expiry is
 * refreshed with the refresh token, and kept again. The values are never logged: errors name where it is kept and the
 * HTTP status, not what was sent or received.
 */
class OAuthToken(private val store: TokenStore, private val http: HttpClient = HttpClient.newHttpClient(), private val clock: () -> Instant = Instant::now) {

    constructor(file: Path, http: HttpClient = HttpClient.newHttpClient(), clock: () -> Instant = Instant::now) : this(FileTokenStore(file), http, clock)

    private val json = jacksonObjectMapper()
    private var doc: ObjectNode = read()

    private fun read(): ObjectNode {
        val node = store.read()
        require(node != null) { "No OAuth token: ${store.describe()} is missing" }
        require(node.hasNonNull("refresh_token")) { "${store.describe().replaceFirstChar(Char::uppercase)} has no refresh_token" }
        return node
    }

    val scopes: List<String> get() = doc.path("scopes").map { it.asText() }

    /** A current access token, refreshed first when it expires within a minute (or [force]). */
    @Synchronized
    fun accessToken(force: Boolean = false): String {
        val expiry = doc.path("expiry").asText(null)?.let(::parseExpiry)
        val token = doc.path("token").asText(null)
        if (force || token.isNullOrEmpty() || expiry == null || expiry.isBefore(clock().plusSeconds(60))) refresh()
        return doc.path("token").asText()
    }

    private fun refresh() {
        val form = mapOf(
            "grant_type" to "refresh_token",
            "refresh_token" to doc.path("refresh_token").asText(),
            "client_id" to doc.path("client_id").asText(),
            "client_secret" to doc.path("client_secret").asText(),
        ).entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, StandardCharsets.UTF_8)}" }
        val uri = doc.path("token_uri").asText("https://oauth2.googleapis.com/token")
        val res = http.send(
            HttpRequest.newBuilder(URI.create(uri))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (res.statusCode() != 200) {
            // Google's error body names the error ("invalid_grant") and holds no secret; the request is not shown.
            val error = runCatching { json.readTree(res.body()).path("error").asText() }.getOrDefault("")
            throw IllegalStateException("Refreshing the OAuth token failed: HTTP ${res.statusCode()} $error")
        }
        val body = json.readTree(res.body())
        val next = doc.deepCopy()
        next.put("token", body.path("access_token").asText())
        val seconds = body.path("expires_in").asLong(3600)
        next.put("expiry", formatExpiry(clock().plusSeconds(seconds)))
        // Google may hand out a new refresh token; keep it if so.
        body.path("refresh_token").asText(null)?.takeIf { it.isNotEmpty() }?.let { next.put("refresh_token", it) }
        store.write(next)
        doc = next
    }

    companion object {
        /** google-auth writes `2026-12-15T20:51:55Z`, sometimes with microseconds, sometimes with no zone (UTC). */
        fun parseExpiry(text: String): Instant? = runCatching {
            val t = text.trim()
            if (t.endsWith("Z") || t.contains('+')) Instant.parse(t) else Instant.parse("${t}Z")
        }.getOrNull()

        fun formatExpiry(at: Instant): String = DateTimeFormatter.ISO_INSTANT.format(at.truncatedTo(ChronoUnit.SECONDS))
    }
}
