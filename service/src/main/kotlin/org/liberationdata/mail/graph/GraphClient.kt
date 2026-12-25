package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.sync.RetryWait
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadLocalRandom

/** Graph answered with an error: its status and its error code (`ErrorItemNotFound`, …), never what was sent. */
class GraphException(val status: Int, val code: String, message: String) : IOException(message)

/**
 * A write whose answer was lost after Graph may have had it (the connection dropped once the request was on its way, no
 * answer in time, a 5xx): it may or may not have been made. Never tried again blind: the caller looks first.
 */
class GraphUncertainException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A call that wasn't made, or made again, because its [deadline][GraphClient] came first (a long Retry-After, say). */
class GraphTooSlowException : IOException("Graph was too slow to answer just now")

/** Graph no longer knows a folder's delta link (410 Gone, or `syncStateNotFound` and its kin): the folder is listed again. */
class DeltaExpiredException : IOException("Graph no longer knows that delta link")

/** One of the account's folders Mail syncs, as Graph names it. */
data class GraphFolder(val id: String, val role: FolderRole, val total: Long?)

/** A page of a folder's delta query: its messages (some `@removed`), and where to go on from, [next] or, at the end, [deltaLink]. */
data class DeltaPage(val items: List<JsonNode>, val next: String?, val deltaLink: String?)

/** Who the account is, by `/me`: its address (`mail`, else `userPrincipalName`) and its name. */
data class GraphUser(val email: String, val name: String?)

/**
 * Microsoft Graph's mail API, for one account: the sync's and the bodies' GETs, and the writes Mail makes (#217).
 *
 * - **Writes** are of two kinds. Those safe to repeat ([Write.SAFE]: a PATCH of fields, a permanent delete) are tried
 *   again after anything, as reads are. Those that aren't ([Write.ONCE]: a move, a draft made, `sendMail`) are tried again
 *   only where Graph surely didn't have them: a connection that was never made, a 401 (renewed once), a 429 (Graph
 *   throttled it before doing anything). A dropped connection after the request left, a timeout or a 5xx throws
 *   [GraphUncertainException], and the caller looks before it asks again. A [deadline] (System.nanoTime) stops any try
 *   from starting after it, and any wait from going past it ([GraphTooSlowException]).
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

    /** When Mail last changed each message here (System.nanoTime), by its id: what the sync doesn't take a page's word for. */
    private val changed = ConcurrentHashMap<String, Long>()

    /** Message [id] was just changed by Mail, at Graph and in the store. */
    fun changedNow(id: String) {
        changed[id] = System.nanoTime()
        if (changed.size > 1000) changed.values.removeIf { System.nanoTime() - it > CHANGES_KEPT_NANOS }
    }

    /**
     * Whether Mail changed message [id] lately ([CHANGES_KEPT_NANOS]): a sync page may be behind that change, asked for
     * before it or lagging after it (#266), so the sync asks for the message by itself where its page says otherwise.
     */
    fun changedLately(id: String): Boolean = changed[id]?.let { System.nanoTime() - it <= CHANGES_KEPT_NANOS } == true

    /** Calls waiting to try again because Graph couldn't be reached do so now. Those Graph turned away wait their time out. */
    fun retryNow() {
        silentSince = null
        waits.nudge()
    }

    /**
     * Every address the account gets mail at (#275), lower case: `/me`'s `proxyAddresses`, where only those marked smtp:
     * (SMTP:, its main one) are mail's. A personal account has none there.
     */
    fun aliases(): List<String> =
        get("$base/me?\$select=proxyAddresses", BACKGROUND)!!.path("proxyAddresses").map { it.asText("").trim().lowercase() }
            .filter { it.startsWith("smtp:") }.map { it.removePrefix("smtp:") }.filter { '@' in it }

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

    /** Whom message [id] went to, To and Cc only; null when it is gone. Behind the sync's own calls, and given up after a few tries, for its caller to put off. */
    fun recipients(id: String): JsonNode? =
        request("$base/me/messages/${enc(id)}?\$select=toRecipients,ccRecipients", BACKGROUND, later = true, missing = true, putsOff = true)?.let { json.readTree(it.body()) }

    /**
     * A message whole, as MIME (`/$value`, [outlook-get-mime-message](https://learn.microsoft.com/en-us/graph/outlook-get-mime-message)):
     * its body and its files. Null when it is gone. Behind the sync's own calls ([RateLimiter]'s `later`), unless
     * [urgent]: someone waits for it.
     */
    fun mime(id: String, urgent: () -> Boolean = BACKGROUND): ByteArray? =
        request("$base/me/messages/${enc(id)}/\$value", urgent, later = true, missing = true, putsOff = true)?.body()

    /**
     * What is attached to message [id], without its data: each one's id, name, contentType, size and, for a file, contentId
     * ([message-list-attachments](https://learn.microsoft.com/en-us/graph/api/message-list-attachments)). Null when the message is gone.
     */
    fun attachments(id: String, urgent: () -> Boolean = BACKGROUND): List<JsonNode>? = buildList {
        var url: String? = "$base/me/messages/${enc(id)}/attachments?\$select=id,name,contentType,size,microsoft.graph.fileAttachment/contentId"
        while (url != null) {
            val n = json.readTree((request(url, urgent, later = true, missing = true, putsOff = true) ?: return null).body())
            addAll(n.path("value"))
            url = n.path("@odata.nextLink").asText(null)
        }
    }

    /** The bytes of [attachment] (a file's id, from [attachments]) on message [id]; null when either is gone. */
    fun attachment(id: String, attachment: String, urgent: () -> Boolean = BACKGROUND): ByteArray? =
        request("$base/me/messages/${enc(id)}/attachments/${enc(attachment)}/\$value", urgent, later = true, missing = true, putsOff = true)?.body()

    /** Message [id]'s `body` alone, its HTML as it was sent (Graph takes some of it out unless asked not to; of one sent as text it may make HTML), and `isDraft`; null when it is gone. */
    fun body(id: String, urgent: () -> Boolean = BACKGROUND): JsonNode? =
        request("$base/me/messages/${enc(id)}?\$select=body,isDraft", urgent, later = true, missing = true, putsOff = true, prefer = "outlook.allow-unsafe-html")?.let { json.readTree(it.body()) }

    // ---- writes (#217, part 2) ----------------------------------------------------------------------------------

    /** How a write may be tried again: see the class's words. */
    enum class Write { NONE, SAFE, ONCE }

    /**
     * Sets [fields] of message [id] (`isRead`, `flag`; a draft's subject, body and recipients): a PATCH, safe to repeat.
     * Gives the message as Graph holds it after ([CHANGED] fields); null when the mailbox no longer has it.
     */
    fun update(id: String, fields: Map<String, Any?>, deadline: Long? = null): JsonNode? =
        write("PATCH", "$base/me/messages/${enc(id)}?\$select=$CHANGED", json.writeValueAsBytes(fields), Write.SAFE, deadline, missing = true)

    /**
     * Moves message [id] to [destination] (a folder's id, or its well-known name): `POST /me/messages/{id}/move`, which
     * Graph gives the moved message back for, its id the same with immutable ids. Not safe to repeat blind: on a lost
     * answer [GraphUncertainException], and the caller looks where the message is. Null when it is gone.
     */
    fun move(id: String, destination: String, deadline: Long? = null): JsonNode? =
        write("POST", "$base/me/messages/${enc(id)}/move", json.writeValueAsBytes(mapOf("destinationId" to destination)), Write.ONCE, deadline, missing = true)

    /**
     * Sends [mime] (a whole RFC 5322 message) as the account: `POST /me/sendMail`, the MIME base64 as text/plain, which
     * Graph takes as it is (its Message-ID, In-Reply-To, References and other headers kept) and files in Sent Items
     * itself. Answered 202, with no id. Never tried again once it may have reached Graph ([GraphUncertainException]).
     */
    fun sendMime(mime: ByteArray, deadline: Long? = null) {
        write("POST", "$base/me/sendMail", Base64.getEncoder().encode(mime), Write.ONCE, deadline, contentType = "text/plain")
    }

    /**
     * Sends a message given by its fields ([body], the JSON of [sendMail](https://learn.microsoft.com/en-us/graph/api/user-sendmail)),
     * filed in Sent Items as [sendMime]'s is, and as it is, never tried again once it may have reached Graph.
     */
    fun sendFields(body: ByteArray, deadline: Long? = null) {
        write("POST", "$base/me/sendMail", body, Write.ONCE, deadline)
    }

    /** Makes a message in the account's Drafts from [fields] (JSON, as Graph's message resource): not safe to repeat blind. */
    fun createDraft(fields: Map<String, Any?>, deadline: Long? = null): JsonNode =
        write("POST", "$base/me/mailFolders/drafts/messages", json.writeValueAsBytes(fields), Write.ONCE, deadline)!!

    /** Deletes message [id] for good (`permanentDelete`, not to Deleted Items): safe to repeat; one gone already is done. */
    fun deleteForGood(id: String, deadline: Long? = null) {
        write("POST", "$base/me/messages/${enc(id)}/permanentDelete", null, Write.SAFE, deadline, missing = true)
    }

    /** Message [id]'s [select]ed fields; null when the mailbox no longer has it. Someone waits for it. */
    fun fields(id: String, select: String, deadline: Long? = null): JsonNode? =
        request("$base/me/messages/${enc(id)}?\$select=$select", URGENT, missing = true, deadline = deadline)?.let { json.readTree(it.body()) }

    /** Every message of [conversation] the mailbox has, in whatever folder: its [select]ed fields. Someone waits for it. */
    fun conversation(conversation: String, select: String, deadline: Long? = null): List<JsonNode> = buildList {
        var url: String? = "$base/me/messages?\$filter=${enc("conversationId eq '${conversation.replace("'", "''")}'")}&\$select=$select&\$top=100"
        while (url != null) {
            val n = json.readTree(request(url, URGENT, deadline = deadline)!!.body())
            addAll(n.path("value"))
            url = n.path("@odata.nextLink").asText(null)
        }
    }

    /** The messages in [folder] (an id or a well-known name) whose `internetMessageId` is [messageId], newest first. */
    fun withMessageId(folder: String, messageId: String, select: String = SELECT, deadline: Long? = null): List<JsonNode> {
        val filter = enc("internetMessageId eq '${messageId.replace("'", "''")}'")
        return request("$base/me/mailFolders/${enc(folder)}/messages?\$filter=$filter&\$select=$select&\$top=10", URGENT, deadline = deadline)!!
            .let { json.readTree(it.body()) }.path("value").toList()
    }

    /**
     * Sent Items' messages sent at [since] or after, newest first, [top] at most, with their headers: what an earlier
     * try is looked for in when its Message-ID wasn't found. [DeltaPage.next] non-null: there were more.
     */
    fun sentSince(since: Instant, top: Int, deadline: Long? = null): DeltaPage {
        val filter = enc("sentDateTime ge ${DateTimeFormatter.ISO_INSTANT.format(since)}")
        val n = request(
            "$base/me/mailFolders/sentitems/messages?\$filter=$filter&\$orderby=sentDateTime%20desc&\$top=$top&\$select=id,internetMessageId,sentDateTime,internetMessageHeaders",
            URGENT, deadline = deadline,
        )!!.let { json.readTree(it.body()) }
        return DeltaPage(n.path("value").toList(), n.path("@odata.nextLink").asText(null), null)
    }

    private fun write(
        method: String, url: String, body: ByteArray?, write: Write, deadline: Long?, missing: Boolean = false, contentType: String = "application/json",
    ): JsonNode? {
        val res = request(url, URGENT, missing = missing, method = method, body = body, contentType = contentType, write = write, deadline = deadline) ?: return null
        val bytes = res.body()
        return if (bytes.isEmpty()) json.createObjectNode() else runCatching { json.readTree(bytes) }.getOrElse { json.createObjectNode() }
    }

    private fun get(url: String, urgent: () -> Boolean, missing: Boolean = false, delta: Boolean = false): JsonNode? =
        request(url, urgent, missing = missing, delta = delta)?.let { json.readTree(it.body()) }

    /**
     * A call to [url], tried again after a dropped connection, a 429 or a 5xx, as [write] allows. [missing]: a 404 is
     * null, not an error. [putsOff]: one nobody waits for gives up after a few tries, for its caller to put off.
     */
    private fun request(
        url: String, urgent: () -> Boolean, later: Boolean = false, missing: Boolean = false, delta: Boolean = false, putsOff: Boolean = false,
        method: String = "GET", body: ByteArray? = null, contentType: String = "application/json", write: Write = Write.NONE, deadline: Long? = null,
        prefer: String? = null,
    ): HttpResponse<ByteArray>? {
        require(url.startsWith("$base/")) { "not an address of Graph's" }
        require((method == "GET") == (write == Write.NONE)) { "a write says how it may be tried again" }
        var attempt = 0
        var failures = 0
        var refreshed = false
        fun givesUp() = attempt >= maxAttempts || (putsOff && failures > PUT_OFF_RETRIES && !urgent())
        while (true) {
            val nudge = waits.nudges
            if (deadline != null && System.nanoTime() >= deadline) throw GraphTooSlowException()
            if (!limiter.acquire(1, deadline, later, urgent)) throw GraphTooSlowException()
            val bearer = token.accessToken()
            val prefers = listOfNotNull("IdType=\"ImmutableId\"", "odata.maxpagesize=$pageSize".takeIf { delta }, prefer).joinToString(", ")
            val timeout = deadline?.let { Duration.ofNanos(maxOf(1_000_000L, minOf(it - System.nanoTime(), REQUEST_TIMEOUT.toNanos()))) } ?: REQUEST_TIMEOUT
            val req = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Authorization", "Bearer $bearer")
                .header("Accept", "application/json")
                .header("Prefer", prefers)
                .apply {
                    if (body == null) method(method, HttpRequest.BodyPublishers.noBody())
                    else header("Content-Type", contentType).method(method, HttpRequest.BodyPublishers.ofByteArray(body))
                }
                .build()
            atOnce.acquire()
            val res = try {
                http.send(req, HttpResponse.BodyHandlers.ofByteArray())
            } catch (e: IOException) {
                if (silentSince == null) silentSince = System.currentTimeMillis()
                // Never connected: Graph had none of it. Anything after that may have reached it.
                if (write == Write.ONCE && e !is ConnectException && e !is HttpConnectTimeoutException) {
                    throw GraphUncertainException("the connection to Graph was lost during a write (${e.javaClass.simpleName})", e)
                }
                attempt++
                failures++
                if (givesUp()) throw e
                backoff(attempt, "network: ${e.javaClass.simpleName}", nudge, urgent, putsOff, deadline)
                continue
            } finally {
                atOnce.release()
            }
            silentSince = null
            val status = res.statusCode()
            val code = if (status >= 400) codeOf(res.body()) else ""
            when {
                status in 200..299 -> {
                    limiter.speedUp()
                    return res
                }
                status == 401 && !refreshed -> { refreshed = true; token.accessToken(force = true) }
                status == 404 && missing && code != SYNC_STATE_NOT_FOUND -> return null
                delta && (status == 410 || code in EXPIRED) -> throw DeltaExpiredException()
                // A write Graph answered with a 5xx may have been made, all or in part.
                status >= 500 && write == Write.ONCE -> throw GraphUncertainException("Graph HTTP $status $code during a write")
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
                        if (deadline != null && System.nanoTime() + asked * 1_000_000 >= deadline) throw GraphTooSlowException()
                        waits.await(asked, null, BACKGROUND)
                    } else backoff(attempt, "HTTP $status $code", nudge, urgent, putsOff, deadline)
                }
                else -> throw GraphException(status, code, "Graph HTTP $status: $code")
            }
        }
    }

    /** Exponential backoff with jitter (1 s, 2 s … 64 s), the pool paused a moment; Get new mail or someone waiting ends it. */
    private fun backoff(attempt: Int, why: String, nudge: Int, urgent: () -> Boolean, putsOff: Boolean, deadline: Long? = null) {
        val millis = minOf(64_000L, 1000L shl (attempt - 1)) + ThreadLocalRandom.current().nextLong(1000)
        if (deadline != null && System.nanoTime() + millis * 1_000_000 >= deadline) throw GraphTooSlowException()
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

        /** What Mail reads of each message as it is listed: enough for the list, its conversation and its place, and which version it is. */
        const val SELECT = "id,conversationId,internetMessageId,subject,from,toRecipients,ccRecipients,replyTo,receivedDateTime,sentDateTime," +
            "isRead,isDraft,flag,hasAttachments,bodyPreview,parentFolderId,changeKey"

        /** What a write's answer is read for: where the message is now, and its state. */
        const val CHANGED = "id,parentFolderId,isRead,flag,isDraft,changeKey,internetMessageId"

        /**
         * How long a change Mail made is remembered for [changedLately]: many pages of a long first listing. Remembered
         * longer, it only costs a lookup when a page says otherwise; shorter, a page lagging that long is believed.
         */
        const val CHANGES_KEPT_NANOS = 10 * 60_000_000_000L

        /** How long one call may take, when no deadline is sooner. */
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(60)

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
