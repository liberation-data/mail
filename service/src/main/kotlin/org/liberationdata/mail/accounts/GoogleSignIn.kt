package org.liberationdata.mail.accounts

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.contacts.GoogleContacts
import org.liberationdata.mail.gmail.OAuthToken
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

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
 * Signs in to Google the way it asks desktop apps to ([BrowserSignIn]: the browser, a listener on 127.0.0.1, PKCE and a
 * state check).
 *
 * Mail asks for `gmail.modify`: read, send, label and move to Trash, but not delete for good or change settings. Seeing
 * the account's contacts too is asked for only when someone turns that on for it ([start]'s contactsOf).
 */
class GoogleSignIn(
    private val client: OAuthClient,
    private val http: HttpClient = HttpClient.newHttpClient(),
    private val profileUrl: String = "https://gmail.googleapis.com/gmail/v1/users/me/profile",
    timeout: Duration = Duration.ofMinutes(10),
    private val clock: () -> Instant = Instant::now,
) : BrowserSignIn<GoogleSignIn.Ask>(timeout) {
    private val json = jacksonObjectMapper()

    /** What is asked of Google: [contactsOf] null, a sign-in; else that this account's contacts may be read as well as its mail. [email]: whose sign-in Google's page starts at; another may still be chosen there. */
    class Ask(val contactsOf: String?, val email: String? = null) : BrowserSignIn.Ask {
        val scopes = if (contactsOf == null) SCOPES else SCOPES + GoogleContacts.SCOPE
        override val refused = if (contactsOf == null) "Google wasn't given permission, so Mail isn't signed in." else "Google wasn't given permission, so this account's contacts stay off. Its mail works as before."

        override fun saidNo(error: String) = "Google said no ($error)."

        /** Google lets a person untick permissions: without the mail's, Mail can't read or send, so its sign-in isn't taken. */
        fun check(granted: List<String>) {
            if (contactsOf == null) {
                if (SCOPES.any { it !in granted }) throw SignInFailed("Mail needs permission to read and send your Gmail. Sign in again and leave that box ticked.")
            } else if (scopes.any { it !in granted }) {
                throw SignInFailed("Google wasn't given both permissions, so this account's contacts stay off. Its mail works as before. To suggest its people, turn this on again and tick both boxes.")
            }
        }

        fun check(email: String) {
            if (contactsOf != null && !email.equals(contactsOf, ignoreCase = true)) throw SignInFailed("That was another Google account, so nothing was changed. Turn this on again and choose $contactsOf.")
        }

        /** Not that Mail is signed in: the keyring has yet to keep it, and Mail says how that goes. */
        override fun done(email: String) = "Google has given its permission for $email. You can close this tab and go back to Mail."
    }

    /**
     * Starts a sign-in and gives the address of Google's page, for the app to open in the browser. [done] is told once:
     * signed in, or why not (turned down, timed out, ended by a newer sign-in or [cancel]).
     *
     * [contactsOf]: an account signed in to already, whose contacts Mail would read too. Google has no way for an installed
     * app to add a permission to those it has ("Incremental authorization is not supported for installed apps",
     * https://developers.google.com/identity/protocols/oauth2/native-app), so both are asked for, and what comes is a
     * sign-in of its own: whole, for the same address and with both permissions, or a failure. Until whoever asked
     * keeps it, the one Mail has is as it was. [email]: for a sign-in, the address it is for, if that is known.
     */
    fun start(contactsOf: String? = null, email: String? = null, done: (Result<SignedIn>) -> Unit): String = begin(Ask(contactsOf, email), done)

    override fun page(ask: Ask, redirect: String, state: String, challenge: String): String = client.authUri + "?" + form(
        "client_id" to client.clientId,
        "redirect_uri" to redirect,
        "response_type" to "code",
        "scope" to ask.scopes.joinToString(" "),
        "state" to state,
        "code_challenge" to challenge,
        "code_challenge_method" to "S256",
        // A refresh token, so Mail stays signed in; and a choice of account each time, for Add Account.
        "access_type" to "offline",
        *(ask.contactsOf ?: ask.email).let { if (it == null) arrayOf("prompt" to "select_account consent") else arrayOf("prompt" to "consent", "login_hint" to it) },
    )

    override fun exchange(code: String, verifier: String, redirect: String, ask: Ask): SignedIn {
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

    companion object {
        val SCOPES = listOf("https://www.googleapis.com/auth/gmail.modify")

        fun form(vararg pairs: Pair<String, String>) = BrowserSignIn.form(*pairs)

        fun query(raw: String?): Map<String, String> = BrowserSignIn.query(raw)
    }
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
 *   ~/.config/mail/client_secret.json     a person's own client, as before installers carried one: theirs wins; then the one
 *                                         in the account's own home folder ([account]), where the app gives Mail another (#646)
 *   MAIL_BUNDLED_OAUTH_CLIENT             the client the installer carries (resources/service/oauth-client.json),
 *                                         which the desktop app passes (electron/service.cjs)
 */
fun oauthClientFiles(env: (String) -> String?, home: Path, account: Path = home): List<Path> {
    env("MAIL_OAUTH_CLIENT")?.takeIf { it.isNotEmpty() }?.let { return listOf(Path.of(it)) }
    return listOfNotNull(
        *ownFiles("client_secret.json", home, account),
        env("MAIL_BUNDLED_OAUTH_CLIENT")?.takeIf { it.isNotEmpty() }?.let(Path::of),
    )
}

/** A person's own [name] in Mail's settings folder: in [home], then in the [account]'s own home where that is another. */
internal fun ownFiles(name: String, home: Path, account: Path): Array<Path> =
    listOf(home, account).map { it.resolve(".config/mail").resolve(name) }.distinct().toTypedArray()

/**
 * The first of [files] that holds a desktop client, or null (no sign-in, as without a client file). A file that is there
 * but can't be read is logged (by [oauthClientAt]) as passed over, and when none is left, that signing in is off. Logs
 * which file is used, never what is in it.
 */
fun findOAuthClient(files: List<Path>, log: (String) -> Unit = ::println): OAuthClient? = findClient(files, "Google", OAuthClient::load, log)
