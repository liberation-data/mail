package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.graph.GraphClient
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration

/**
 * Mail's app with the Microsoft identity platform: a public client ("Mobile and desktop applications"), so its id alone,
 * no secret. [tenant] is `common` (work, school and personal accounts), `organizations` or `consumers`.
 */
data class MicrosoftClient(
    val clientId: String,
    val tenant: String = "common",
    val authority: String = "https://login.microsoftonline.com",
) {
    val authUri get() = "$authority/$tenant/oauth2/v2.0/authorize"
    val tokenUri get() = "$authority/$tenant/oauth2/v2.0/token"

    companion object {
        /** From a file like `{"client_id": "…", "tenant": "common"}`: the Application (client) ID the app's registration shows. */
        fun load(file: Path): MicrosoftClient {
            val node = jacksonObjectMapper().readTree(file.toFile())
            val id = node.path("client_id").asText("").trim()
            require(Regex("^[0-9a-fA-F-]{36}$").matches(id)) { "$file has no client_id (the Application (client) ID, a GUID)" }
            val tenant = node.path("tenant").asText("common").trim().ifEmpty { "common" }
            require(Regex("^[\\w.-]+$").matches(tenant)) { "$file's tenant isn't a tenant's name or id" }
            return MicrosoftClient(id, tenant)
        }
    }
}

/**
 * Signs in to a Microsoft account (Outlook.com, Hotmail, Microsoft 365) as the Microsoft identity platform asks desktop
 * apps to ([BrowserSignIn]): the authorization code flow with PKCE, back to `http://localhost:<port>/`, whose port the
 * platform ignores for localhost (https://learn.microsoft.com/en-us/entra/identity-platform/reply-url), so the
 * registration names `http://localhost` alone.
 *
 * Asked for: offline_access (a refresh token), Mail.ReadWrite and Mail.Send (reading now; changing and sending are to
 * come, asked for at once so a later Mail needn't ask again) and User.Read (the account's address and name, by `/me`).
 * A public client sends no secret. The refresh token alone is kept; Microsoft replaces it at every use ([OAuthToken]).
 */
class MicrosoftSignIn(
    private val client: MicrosoftClient,
    private val http: HttpClient = HttpClient.newHttpClient(),
    private val graph: String = GraphClient.BASE,
    timeout: Duration = Duration.ofMinutes(10),
) : BrowserSignIn<MicrosoftSignIn.Ask>(timeout, redirectHost = "localhost") {
    private val json = jacksonObjectMapper()

    /** One sign-in: [again], an account signed in to before, whose address it must be. */
    class Ask(val again: String?) : BrowserSignIn.Ask {
        override val refused = "Microsoft wasn't given permission, so Mail isn't signed in."

        override fun saidNo(error: String) = "Microsoft said no ($error)."

        override fun done(email: String) = "Microsoft has given its permission for $email. You can close this tab and go back to Mail."
    }

    /** Starts a sign-in and gives the address of Microsoft's page, for the app to open in the browser ([BrowserSignIn.begin]). */
    fun start(again: String? = null, done: (Result<SignedIn>) -> Unit): String = begin(Ask(again), done)

    override fun page(ask: Ask, redirect: String, state: String, challenge: String): String = client.authUri + "?" + form(
        "client_id" to client.clientId,
        "response_type" to "code",
        "redirect_uri" to redirect,
        "response_mode" to "query",
        "scope" to SCOPES.joinToString(" "),
        "state" to state,
        "code_challenge" to challenge,
        "code_challenge_method" to "S256",
        // A choice of account each time, for Add Account; the one to sign in to again otherwise.
        *if (ask.again == null) arrayOf("prompt" to "select_account") else arrayOf("login_hint" to ask.again),
    )

    override fun exchange(code: String, verifier: String, redirect: String, ask: Ask): SignedIn {
        val res = http.send(
            HttpRequest.newBuilder(URI.create(client.tokenUri))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(
                    "client_id" to client.clientId,
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to redirect,
                    "code_verifier" to verifier,
                    "scope" to SCOPES.joinToString(" "),
                ), StandardCharsets.UTF_8))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        // The error names the error (invalid_grant, …) and holds no secret; what was sent isn't shown.
        if (res.statusCode() != 200) throw SignInFailed("Microsoft didn't accept the sign-in (HTTP ${res.statusCode()} ${errorOf(res.body())}). Try again.")
        val body = json.readTree(res.body())
        val refresh = body.path("refresh_token").asText("").ifEmpty { throw SignInFailed("Microsoft gave no lasting sign-in, so nothing was changed. Try again.") }
        val access = body.path("access_token").asText("")
        val granted = body.path("scope").asText("").split(' ').filter(String::isNotEmpty).map { it.removePrefix("https://graph.microsoft.com/") }
        if (READS.any { want -> granted.none { it.equals(want, ignoreCase = true) } }) {
            throw SignInFailed("Mail needs permission to read your mail. Sign in again and accept what Mail asks for.")
        }
        val me = runCatching { GraphClient.me(http, access, graph) }.getOrNull()
            ?: throw SignInFailed("Microsoft didn't say which account this is. Is it an Outlook.com or Microsoft 365 account with a mailbox?")
        if (ask.again != null && !me.email.equals(ask.again, ignoreCase = true)) {
            throw SignInFailed("That was another Microsoft account, so nothing was changed. Sign in again and choose ${ask.again}.")
        }
        // The refresh token, and what renewing it needs: never the access token, which lives in memory alone.
        val token = json.createObjectNode()
            .put("refresh_token", refresh)
            .put("token_uri", client.tokenUri)
            .put("client_id", client.clientId)
            .put("account", me.email)
        me.name?.let { token.put("name", it) }
        token.putArray("scopes").apply { granted.forEach(::add) }
        return SignedIn(me.email, token)
    }

    private fun errorOf(body: String): String = runCatching { json.readTree(body).path("error").asText() }.getOrDefault("")

    companion object {
        val SCOPES = listOf(
            "offline_access",
            "https://graph.microsoft.com/User.Read",
            "https://graph.microsoft.com/Mail.ReadWrite",
            "https://graph.microsoft.com/Mail.Send",
        )

        /** Without these Mail can't read the mail, so a sign-in without them isn't taken. */
        private val READS = listOf("Mail.ReadWrite", "User.Read")
    }
}

/**
 * Where Mail's Microsoft client may be, in the order they are tried, as Google's ([oauthClientFiles]):
 *
 *   MAIL_MICROSOFT_CLIENT                   when set, that file alone (a test's, or one person's choice)
 *   ~/.config/mail/microsoft-client.json    a person's own registration: theirs wins; then the one in the [account]'s own home
 *   MAIL_BUNDLED_MICROSOFT_CLIENT           the client the installer carries (resources/service/microsoft-client.json),
 *                                           which the desktop app passes (electron/service.cjs)
 *
 * None there: Microsoft accounts can't be added.
 */
fun microsoftClientFiles(env: (String) -> String?, home: Path, account: Path = home): List<Path> {
    env("MAIL_MICROSOFT_CLIENT")?.takeIf { it.isNotEmpty() }?.let { return listOf(Path.of(it)) }
    return listOfNotNull(
        *ownFiles("microsoft-client.json", home, account),
        env("MAIL_BUNDLED_MICROSOFT_CLIENT")?.takeIf { it.isNotEmpty() }?.let(Path::of),
    )
}

fun findMicrosoftClient(files: List<Path>, log: (String) -> Unit = ::println): MicrosoftClient? = findClient(files, "Microsoft", MicrosoftClient::load, log)
