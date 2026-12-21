package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.sync.RetryWait
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadLocalRandom

/** Graph answered with an error: its status and its error code (`ErrorItemNotFound`, …), never what was sent. */
class GraphException(val status: Int, val code: String, message: String) : IOException(message)

/** Graph no longer knows a folder's delta link (410 Gone, or `syncStateNotFound` and its kin): the folder is listed again. */
class DeltaExpiredException : IOException("Graph no longer knows that delta link")

/** One of the account's folders Mail syncs, as Graph names it. */
data class GraphFolder(val id: String, val role: FolderRole, val total: Long?)

/** A page of a folder's delta query: its messages (some `@removed`), and where to go on from, [next] or, at the end, [deltaLink]. */
data class DeltaPage(val items: List<JsonNode>, val next: String?, val deltaLink: String?)

/** Who the account is, by `/me`: its address (`mail`, else `userPrincipalName`) and its name. */
data class GraphUser(val email: String, val name: String?)

/**
 * Microsoft Graph's mail API, for one account, read-only: every call is a GET, and [request] refuses any other.
 *
 * - **Ids** are immutable (`Prefer: IdType="ImmutableId"` on every request): a message keeps its id when it moves
 *   between folders, so a move is seen as a move ([outlook-immutable-id](https://learn.microsoft.com/en-us/graph/outlook-immutable-id)).
 * - **Where it goes**: only to [base]. A `@odata.nextLink` or `@odata.deltaLink` that names anything else isn't followed,
 *   so the token never goes elsewhere.
 * - **Pace**: Outlook allows an app 10,000 requests in 10 minutes and four at once for each mailbox
 *   ([throttling-limits](https://learn.microsoft.com/en-us/graph/throttling-limits), "Outlook service limits"). Every
 *   request takes one unit of [limiter], 15 a second, and at most four are made at once. A 429 or 503 is waited out as
 *   its Retry-After says ([throttling](https://learn.microsoft.com/en-us/graph/throttling)), the whole pool paused,
 *   else with exponential backoff; a 401 renews the token once.
 */
class GraphClient(
    val token: OAuthToken,
    val limiter: RateLimiter = newLimiter(),
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build(),
    private val base: String = BASE,
    private val log: (String) -> Unit = {},
    /** How many messages a delta page holds at most (`Prefer: odata.maxpagesize`). */
    private val pageSize: Int = 200,
    /** How many times a request is tried before its error is given up to the round. */
    private val maxAttempts: Int = MAX_ATTEMPTS,
) {
    private val json = jacksonObjectMapper()
    private val atOnce = Semaphore(AT_ONCE, true)
    private val waits = RetryWait()

    /** When Graph stopped answering (no network, say), while calls try again; null once it answers, whatever it says. */
    @Volatile var silentSince: Long? = null
        private set

    /** Calls waiting to try again because Graph couldn't be reached do so now. Those Graph turned away wait their time out. */
    fun retryNow() {
        silentSince = null
        waits.nudge()
    }

    /** The account's folder for [role] by its well-known name; null when the account has none (an Archive, often). */
    fun folder(role: FolderRole): GraphFolder? {
        val n = get("$base/me/mailFolders/${role.graph}?\$select=id,displayName,totalItemCount", URGENT, missing = true) ?: return null
        return GraphFolder(n.path("id").asText().ifEmpty { return null }, role, n.path("totalItemCount").takeIf { it.isNumber }?.asLong())
    }

    /**
     * A page of [folderId]'s messages by delta query: from [link] (the last page's next or delta link), else from the
     * start, newest first (`$orderby=receivedDateTime desc`, the one order the delta query takes). Throws
     * [DeltaExpiredException] when Graph no longer knows [link].
     */
    fun delta(folderId: String, link: String?): DeltaPage {
        val url = link ?: "$base/me/mailFolders/${enc(folderId)}/messages/delta?\$select=$SELECT&\$orderby=receivedDateTime%20desc"
        val n = get(url, BACKGROUND, delta = true)!!
        return DeltaPage(n.path("value").toList(), n.path("@odata.nextLink").asText(null), n.path("@odata.deltaLink").asText(null))
    }

    /** The newest [top] messages in [folderId], newest first: a look for new mail while the folders are still listed. */
    fun newest(folderId: String, top: Int): List<JsonNode> =
        get("$base/me/mailFolders/${enc(folderId)}/messages?\$select=$SELECT&\$orderby=receivedDateTime%20desc&\$top=$top", URGENT)!!.path("value").toList()

    /** One message's fields as a delta page gives them; null when the mailbox no longer has it. */
    fun message(id: String): JsonNode? = get("$base/me/messages/${enc(id)}?\$select=$SELECT", BACKGROUND, missing = true)

    /**
     * A message whole, as MIME (`/$value`, [outlook-get-mime-message](https://learn.microsoft.com/en-us/graph/outlook-get-mime-message)):
     * its body and its files. Null when it is gone. Behind the sync's own calls ([RateLimiter]'s `later`), unless
     * [urgent]: someone waits for it.
     */
    fun mime(id: String, urgent: () -> Boolean = BACKGROUND): ByteArray? =
        request("$base/me/messages/${enc(id)}/\$value", urgent, later = true, missing = true, putsOff = true)?.body()

    private fun get(url: String, urgent: () -> Boolean, missing: Boolean = false, delta: Boolean = false): JsonNode? =
        request(url, urgent, missing = missing, delta = delta)?.let { json.readTree(it.body()) }

    /**
     * A GET of [url], tried again after a dropped connection, a 429 or a 5xx. [missing]: a 404 is null, not an error.
     * [putsOff]: one nobody waits for gives up after a few tries, for its caller to put off.
     */
    private fun request(
        url: String, urgent: () -> Boolean, later: Boolean = false, missing: Boolean = false, delta: Boolean = false, putsOff: Boolean = false,
    ): HttpResponse<ByteArray>? {
        require(url.startsWith("$base/")) { "not an address of Graph's" }
        var attempt = 0
        var failures = 0
        var refreshed = false
        fun givesUp() = attempt >= maxAttempts || (putsOff && failures > PUT_OFF_RETRIES && !urgent())
        while (true) {
            val nudge = waits.nudges
            limiter.acquire(1, null, later, urgent)
            val bearer = token.accessToken()
            val prefer = if (delta) "IdType=\"ImmutableId\", odata.maxpagesize=$pageSize" else "IdType=\"ImmutableId\""
            val req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer $bearer")
                .header("Accept", "application/json")
                .header("Prefer", prefer)
                .GET()
                .build()
            atOnce.acquire()
            val res = try {
                http.send(req, HttpResponse.BodyHandlers.ofByteArray())
            } catch (e: IOException) {
                if (silentSince == null) silentSince = System.currentTimeMillis()
                attempt++
                failures++
                if (givesUp()) throw e
                backoff(attempt, "network: ${e.javaClass.simpleName}", nudge, urgent, putsOff)
                continue
            } finally {
                atOnce.release()
            }
            silentSince = null
            val status = res.statusCode()
            val code = if (status >= 400) codeOf(res.body()) else ""
            when {
                status == 200 -> {
                    limiter.speedUp()
                    return res
                }
                status == 401 && !refreshed -> { refreshed = true; token.accessToken(force = true) }
                status == 404 && missing && code != SYNC_STATE_NOT_FOUND -> return null
                delta && (status == 410 || code in EXPIRED) -> throw DeltaExpiredException()
                status == 429 || status >= 500 -> {
                    attempt++
                    if (status >= 500) failures++
                    if (givesUp()) throw GraphException(status, code, "Graph HTTP $status $code after $attempt attempts")
                    val asked = retryAfter(res)
                    if (status == 429) limiter.slowDown()
                    if (asked != null) {
                        // As long as Graph asks, for every call: none goes before.
                        if (attempt >= 2) log("Graph HTTP $status: waiting ${asked / 1000}s as asked (attempt $attempt)")
                        limiter.pause(asked)
                        waits.await(asked, null, BACKGROUND)
                    } else backoff(attempt, "HTTP $status $code", nudge, urgent, putsOff)
                }
                else -> throw GraphException(status, code, "Graph HTTP $status: $code")
            }
        }
    }

    /** Exponential backoff with jitter (1 s, 2 s … 64 s), the pool paused a moment; Get new mail or someone waiting ends it. */
    private fun backoff(attempt: Int, why: String, nudge: Int, urgent: () -> Boolean, putsOff: Boolean) {
        val millis = minOf(64_000L, 1000L shl (attempt - 1)) + ThreadLocalRandom.current().nextLong(1000)
        if (attempt >= 3) log("Graph $why: retrying in ${millis / 1000}s (attempt $attempt)")
        limiter.pause(1000)
        waits.await(millis, nudge, if (putsOff && !urgent()) urgent else BACKGROUND)
    }

    /** Retry-After as seconds or as an HTTP date, in milliseconds; null when there is none, or it is no time to wait. */
    private fun retryAfter(res: HttpResponse<*>): Long? {
        val v = res.headers().firstValue("Retry-After").orElse(null)?.trim() ?: return null
        val millis = v.toLongOrNull()?.let { it * 1000 }
            ?: runCatching { ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis() }.getOrNull()
        return millis?.takeIf { it > 0 }?.coerceAtMost(MAX_RETRY_AFTER)
    }

    private fun codeOf(body: ByteArray): String = runCatching { json.readTree(body).path("error").path("code").asText("") }.getOrDefault("")

    companion object {
        const val BASE = "https://graph.microsoft.com/v1.0"

        /** What Mail reads of each message as it is listed: enough for the list, its conversation and its place. */
        const val SELECT = "id,conversationId,internetMessageId,subject,from,toRecipients,ccRecipients,receivedDateTime,sentDateTime," +
            "isRead,isDraft,flag,hasAttachments,bodyPreview,parentFolderId"

        /** Outlook's limit of requests at once for a mailbox. */
        const val AT_ONCE = 4

        const val MAX_ATTEMPTS = 8
        const val PUT_OFF_RETRIES = 2

        /** The longest Retry-After waited for at once: a longer one is waited out again on the next try. */
        const val MAX_RETRY_AFTER = 10 * 60_000L

        private const val SYNC_STATE_NOT_FOUND = "syncStateNotFound"

        /** The error codes Graph gives a delta link it no longer knows ([delta-query-overview](https://learn.microsoft.com/en-us/graph/delta-query-overview), "Token duration"). */
        private val EXPIRED = setOf(SYNC_STATE_NOT_FOUND, "SyncStateNotFound", "syncStateInvalid", "SyncStateInvalid", "resyncRequired")

        private val URGENT = { true }
        private val BACKGROUND = { false }

        /**
         * One account's pace: 15 requests a second, under Outlook's 10,000 in 10 minutes (16.7 a second) with room for
         * the bucket, of which 10 are kept for someone waiting.
         */
        fun newLimiter(nanoTime: () -> Long = System::nanoTime) = RateLimiter(15.0, minimum = 2.0, burst = 25.0, kept = 10.0, nanoTime = nanoTime)

        private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20")

        /** Who the access token is for: `/me`'s address and name, for a sign-in. */
        fun me(http: HttpClient, access: String, base: String = BASE): GraphUser? {
            val res = http.send(
                HttpRequest.newBuilder(URI.create("$base/me?\$select=displayName,mail,userPrincipalName"))
                    .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer $access").header("Accept", "application/json").GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            if (res.statusCode() != 200) return null
            val n = jacksonObjectMapper().readTree(res.body())
            val email = n.path("mail").asText("").ifEmpty { n.path("userPrincipalName").asText("") }.trim()
            return if ('@' in email) GraphUser(email.lowercase(), n.path("displayName").asText("").trim().ifEmpty { null }) else null
        }
    }
}
