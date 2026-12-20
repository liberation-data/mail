package org.liberationdata.mail.accounts

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.contacts.GoogleContacts
import org.liberationdata.mail.gmail.OAuthToken
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Mail's OAuth client with Google: a desktop ("installed") client, whose secret Google doesn't treat as secret. */
data class OAuthClient(
    val clientId: String,
    val clientSecret: String,
    val authUri: String = "https://accounts.google.com/o/oauth2/v2/auth",
    val tokenUri: String = "https://oauth2.googleapis.com/token",
) {
    companion object {
        /** From the `client_secret.json` Google's console gives for a desktop client (`installed`). */
        fun load(file: Path): OAuthClient {
            val node = jacksonObjectMapper().readTree(file.toFile()).path("installed")
            require(node.hasNonNull("client_id") && node.hasNonNull("client_secret")) { "$file isn't a desktop OAuth client (no installed.client_id)" }
            return OAuthClient(
                clientId = node.path("client_id").asText(),
                clientSecret = node.path("client_secret").asText(),
                authUri = node.path("auth_uri").asText("https://accounts.google.com/o/oauth2/auth"),
                tokenUri = node.path("token_uri").asText("https://oauth2.googleapis.com/token"),
            )
        }
    }
}

/** A finished sign-in: the account's address and its token, in google-auth's format, to keep in the keyring. */
class SignedIn(val email: String, val token: ObjectNode)

/** A sign-in that didn't finish, with words for the person. */
class SignInFailed(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Signs in to Google the way it asks desktop apps to (RFC 8252): Google's page opens in the person's own browser,
 * and its answer comes back to a listener on 127.0.0.1 that lives only for this sign-in. PKCE (S256) ties the answer
 * to this sign-in, and a random state turns away any other request to the listener. One sign-in at a time: a new one
 * ends the one before.
 *
 * Mail asks for `gmail.modify`: read, send, label and move to Trash, but not delete for good or change settings. Seeing
 * the account's contacts too is asked for only when someone turns that on for it ([start]'s contactsOf).
 */
class GoogleSignIn(
    private val client: OAuthClient,
    private val http: HttpClient = HttpClient.newHttpClient(),
    private val profileUrl: String = "https://gmail.googleapis.com/gmail/v1/users/me/profile",
    private val timeout: Duration = Duration.ofMinutes(10),
    private val clock: () -> Instant = Instant::now,
) {
    private val json = jacksonObjectMapper()
    private val random = SecureRandom()
    private var current: Attempt? = null

    /** What is asked of Google: [contactsOf] null, a sign-in; else that this account's contacts may be read as well as its mail. */
    private class Ask(val contactsOf: String?) {
        val scopes = if (contactsOf == null) SCOPES else SCOPES + GoogleContacts.SCOPE
        val refused = if (contactsOf == null) "Google wasn't given permission, so Mail isn't signed in." else "Google wasn't given permission, so this account's contacts stay off. Its mail works as before."

        /** Google lets a person untick permissions: without the mail's, Mail can't read or send, so its sign-in isn't taken. */
        fun check(granted: List<String>) {
            if (contactsOf == null) {
                if (SCOPES.any { it !in granted }) throw SignInFailed("Mail needs permission to read and send your Gmail. Sign in again and leave that box ticked.")
            } else if (scopes.any { it !in granted }) {
                throw SignInFailed("Google wasn't given both permissions, so this account's contacts stay off. Its mail works as before. To suggest its people, turn this on again and leave both boxes ticked.")
            }
        }

        fun check(email: String) {
            if (contactsOf != null && !email.equals(contactsOf, ignoreCase = true)) throw SignInFailed("That was another Google account, so nothing was changed. Turn this on again and choose $contactsOf.")
        }

        fun done(email: String) = if (contactsOf == null) "Mail is signed in as $email. You can close this tab and go back to Mail."
        else "Google has given its permission. You can close this tab and go back to Mail."
    }

    private inner class Attempt(val server: HttpServer, val ask: Ask, val done: (Result<SignedIn>) -> Unit) {
        @Volatile var finished = false

        fun finish(result: Result<SignedIn>) {
            synchronized(this) {
                if (finished) return
                finished = true
            }
            // Stopped off the listener's own thread, which is answering the browser now, and only once that answer has
            // gone (up to 2 s): stopping at once could cut the page short, and the browser then asked again of a
            // listener no longer there ("Unable to connect", though the sign-in had worked).
            Thread { server.stop(2) }.start()
            done(result)
        }
    }

    /**
     * Starts a sign-in and gives the address of Google's page, for the app to open in the browser. [done] is told once:
     * signed in, or why not (turned down, timed out, ended by a newer sign-in or [cancel]).
     *
     * [contactsOf]: an account signed in to already, whose contacts Mail would read too. Google has no way for an installed
     * app to add a permission to those it has ("Incremental authorization is not supported for installed apps",
     * https://developers.google.com/identity/protocols/oauth2/native-app), so both are asked for, and what comes is a
     * sign-in of its own: whole, for the same address and with both permissions, or a failure. Until whoever asked
     * keeps it, the one Mail has is as it was.
     */
    @Synchronized
    fun start(contactsOf: String? = null, done: (Result<SignedIn>) -> Unit): String {
        current?.finish(Result.failure(SignInFailed("A newer sign-in took its place.")))
        val state = token(32)
        val verifier = token(48)
        val challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII)))
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val redirect = "http://127.0.0.1:${server.address.port}/"
        val ask = Ask(contactsOf)
        val attempt = Attempt(server, ask, done)
        server.executor = Executors.newSingleThreadExecutor { Thread(it, "sign-in").apply { isDaemon = true } }
        server.createContext("/") { ex -> answer(ex, attempt, state, verifier, redirect) }
        server.start()
        current = attempt
        Executors.newSingleThreadScheduledExecutor { Thread(it, "sign-in-timeout").apply { isDaemon = true } }
            .schedule({ attempt.finish(Result.failure(SignInFailed("The sign-in took too long. Try again."))) }, timeout.toMillis(), TimeUnit.MILLISECONDS)
        return client.authUri + "?" + form(
            "client_id" to client.clientId,
            "redirect_uri" to redirect,
            "response_type" to "code",
            "scope" to ask.scopes.joinToString(" "),
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            // A refresh token, so Mail stays signed in; and a choice of account each time, for Add Account.
            "access_type" to "offline",
            *if (contactsOf == null) arrayOf("prompt" to "select_account consent") else arrayOf("prompt" to "consent", "login_hint" to contactsOf),
        )
    }

    /** Ends the sign-in under way, if there is one: Google's answer to it, should it still come, is for no one. */
    @Synchronized
    fun cancel() {
        current?.finish(Result.failure(SignInFailed("The sign-in was cancelled.")))
    }

    private fun answer(ex: HttpExchange, attempt: Attempt, state: String, verifier: String, redirect: String) {
        // The page is sent and its exchange closed before the attempt finishes (and its listener starts to stop).
        val outcome: Result<SignedIn> = ex.use {
            val q = query(ex.requestURI.rawQuery)
            // Not this sign-in's answer (a favicon, another page, a forged request): turned away, still waiting.
            if (ex.requestMethod != "GET" || ex.requestURI.path != "/" || q["state"] != state || attempt.finished) {
                return page(ex, 400, "This isn't a sign-in Mail is waiting for.")
            }
            val result = runCatching {
                q["error"]?.let { throw SignInFailed(if (it == "access_denied") attempt.ask.refused else "Google said no ($it).") }
                val code = q["code"] ?: throw SignInFailed("Google's answer had no sign-in code.")
                // Cancelled while Google was asked: the page doesn't say it went through.
                exchange(code, verifier, redirect, attempt.ask).also { if (attempt.finished) throw SignInFailed("The sign-in was cancelled.") }
            }
            result.fold(
                { page(ex, 200, attempt.ask.done(it.email)) },
                { page(ex, 400, (it as? SignInFailed)?.message ?: "Mail couldn't finish signing in. Go back to Mail and try again.") },
            )
            result.recoverCatching { throw if (it is SignInFailed) it else SignInFailed("Mail couldn't finish signing in. Try again in a moment.", it) }
        }
        attempt.finish(outcome)
    }

    private fun exchange(code: String, verifier: String, redirect: String, ask: Ask): SignedIn {
        val res = http.send(
            HttpRequest.newBuilder(URI.create(client.tokenUri))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "code_verifier" to verifier,
                    "redirect_uri" to redirect,
                    "client_id" to client.clientId,
                    "client_secret" to client.clientSecret,
                )))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        // Google's error names the error and holds no secret; what was sent isn't shown.
        if (res.statusCode() != 200) throw SignInFailed("Google didn't accept the sign-in (HTTP ${res.statusCode()} ${errorOf(res.body())}). Try again.")
        val body = json.readTree(res.body())
        val refresh = body.path("refresh_token").asText("").ifEmpty { throw SignInFailed("Google gave no lasting sign-in, so nothing was changed. Try again.") }
        val access = body.path("access_token").asText("")
        val granted = body.path("scope").asText("").split(' ').filter(String::isNotEmpty)
        ask.check(granted)
        val email = profileEmail(access)
        ask.check(email)
        val token = json.createObjectNode()
            .put("token", access)
            .put("refresh_token", refresh)
            .put("token_uri", client.tokenUri)
            .put("client_id", client.clientId)
            .put("client_secret", client.clientSecret)
            .put("expiry", OAuthToken.formatExpiry(clock().plusSeconds(body.path("expires_in").asLong(3600))))
            .put("account", email)
        token.putArray("scopes").apply { granted.forEach(::add) }
        return SignedIn(email, token)
    }

    private fun profileEmail(access: String): String {
        val res = http.send(
            HttpRequest.newBuilder(URI.create(profileUrl)).timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer $access").GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (res.statusCode() != 200) throw SignInFailed("Gmail didn't answer for this account (HTTP ${res.statusCode()}). Is Gmail turned on for it?")
        return json.readTree(res.body()).path("emailAddress").asText("").ifEmpty { throw SignInFailed("Gmail didn't say which account this is.") }
    }

    private fun errorOf(body: String): String = runCatching { json.readTree(body).path("error").asText() }.getOrDefault("")

    private fun page(ex: HttpExchange, status: Int, words: String) {
        val escaped = words.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val html = """<!doctype html><meta charset="utf-8"><title>Liberation Mail</title><meta name="viewport" content="width=device-width"><link rel="icon" href="data:,">""" +
            """<body style="font: 16px system-ui, sans-serif; margin: 48px auto; max-width: 32em; padding: 0 16px"><h1 style="font-size: 20px">Liberation Mail</h1><p>$escaped</p>"""
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        ex.responseHeaders.add("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'")
        ex.responseHeaders.add("Cache-Control", "no-store")
        ex.responseHeaders.add("Referrer-Policy", "no-referrer")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.write(bytes)
    }

    private fun token(bytes: Int) = b64(ByteArray(bytes).also(random::nextBytes))
    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    companion object {
        val SCOPES = listOf("https://www.googleapis.com/auth/gmail.modify")

        fun form(vararg pairs: Pair<String, String>) = pairs.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, StandardCharsets.UTF_8)}" }

        fun query(raw: String?): Map<String, String> = raw.orEmpty().split('&').filter { '=' in it }.associate {
            val (k, v) = it.split('=', limit = 2)
            URLDecoder.decode(k, StandardCharsets.UTF_8) to URLDecoder.decode(v, StandardCharsets.UTF_8)
        }
    }
}

private inline fun <T> HttpExchange.use(block: () -> T): T = try {
    block()
} finally {
    close()
}

/**
 * Reads a client secret file if it is there: the app's sign-in needs one. A file that can't be read leaves the
 * service running without sign-in, and is logged by its error's class alone (a parser's message can quote the file).
 */
fun oauthClientAt(file: Path, then: String = "signing in is off until it's replaced", log: (String) -> Unit = ::println): OAuthClient? =
    if (!Files.isRegularFile(file)) null else try {
        OAuthClient.load(file)
    } catch (e: Exception) {
        log("Can't read Mail's Google client file $file (${e.javaClass.simpleName}): $then")
        null
    }

/**
 * Where Mail's OAuth client may be, in the order they are tried (#40):
 *
 *   MAIL_OAUTH_CLIENT                     when set, that file alone (a test's, or one person's choice)
 *   ~/.config/mail/client_secret.json     a person's own client, as before installers carried one: theirs wins
 *   MAIL_BUNDLED_OAUTH_CLIENT             the client the installer carries (resources/service/oauth-client.json),
 *                                         which the desktop app passes (electron/service.cjs)
 */
fun oauthClientFiles(env: (String) -> String?, home: Path): List<Path> {
    env("MAIL_OAUTH_CLIENT")?.takeIf { it.isNotEmpty() }?.let { return listOf(Path.of(it)) }
    return listOfNotNull(
        home.resolve(".config/mail/client_secret.json"),
        env("MAIL_BUNDLED_OAUTH_CLIENT")?.takeIf { it.isNotEmpty() }?.let(Path::of),
    )
}

/**
 * The first of [files] that holds a desktop client, or null (no sign-in, as without a client file). A file that is there
 * but can't be read is logged (by [oauthClientAt]) as passed over, and when none is left, that signing in is off. Logs
 * which file is used, never what is in it.
 */
fun findOAuthClient(files: List<Path>, log: (String) -> Unit = ::println): OAuthClient? {
    var unreadable = false
    for (file in files) {
        val client = oauthClientAt(file, then = "passed over") { unreadable = true; log(it) } ?: continue
        log("Signing in to Google with the OAuth client in $file")
        return client
    }
    if (unreadable) log("No readable Google client file: signing in is off until one is replaced")
    return null
}
