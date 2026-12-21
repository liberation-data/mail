package org.liberationdata.mail.graph

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.accounts.BrowserSignIn
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A made-up Microsoft on 127.0.0.1: the identity platform's token endpoint (`/common/oauth2/v2.0/token`) and a Graph
 * (`/v1.0`) holding one mailbox, with delta queries as Graph documents them. Nothing here reaches Microsoft.
 */
class FakeMicrosoft(val email: String = "ada@example.org", val name: String? = "Ada Lovelace") : AutoCloseable {
    private val json = jacksonObjectMapper()

    data class Msg(
        val id: String,
        var folder: String,
        val subject: String,
        val received: Instant,
        var isRead: Boolean = false,
        var flagged: Boolean = false,
        val conversation: String = "conv-$id",
        val from: String = "tess@example.com",
        val mime: ByteArray? = null,
        val hasAttachments: Boolean = false,
    )

    /** Well-known names to folder ids; one left out is a folder the account doesn't have (404). */
    val folders = ConcurrentHashMap(mapOf("inbox" to "F-INBOX", "sentitems" to "F-SENT", "drafts" to "F-DRAFTS", "archive" to "F-ARCHIVE", "deleteditems" to "F-TRASH", "junkemail" to "F-JUNK"))
    val messages = ConcurrentHashMap<String, Msg>()

    /** What changed, in order: (sequence, folder, message), the folder the message was in or went to. */
    private val changes = CopyOnWriteArrayList<Triple<Int, String, String>>()
    private val seq = AtomicInteger()
    private val listings = ConcurrentHashMap<String, List<String>>()
    private val listingIds = AtomicInteger()

    /** Delta links Graph no longer knows: 410 Gone for these. */
    @Volatile private var expiredUpTo = -1

    /** Every delta link handed out so far stops working, as Graph's do after a while. */
    fun expireDeltas() {
        expiredUpTo = seq.get()
    }
    /** Every next link handed out so far stops working too, as a listing's do when it is left too long. */
    fun expireNextLinks() {
        expiredListings.addAll(listings.keys)
    }
    private val expiredListings: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** A delta query from the start is answered 410 Gone as well: a Graph that won't list the folder at all. */
    @Volatile var freshGone = false

    /** Asking for one message by its id gets a 429 (with [retryAfter]), as long as this says so. */
    @Volatile var throttleLookups = false

    /** How many next requests get a 429, with [retryAfter] seconds (null: none said). */
    val throttle = AtomicInteger()
    @Volatile var retryAfter: String? = "1"
    val requests = CopyOnWriteArrayList<String>()
    /** Messages a delta listing leaves out, though asking for them by id finds them. */
    val unlisted: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Called as each delta page after the first of a listing is served: a test looks at the store then. */
    @Volatile var onLaterPage: (offset: Int) -> Unit = {}

    // ---- the identity platform -----------------------------------------------------------------------------------

    val tokenRequests = CopyOnWriteArrayList<Map<String, String>>()
    /** Refresh tokens it takes; one used is replaced, as Microsoft's are. */
    val refreshTokens: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { add("rt-0") }
    val accessTokens: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val issued = AtomicInteger()
    @Volatile var grantedScope = "openid profile offline_access https://graph.microsoft.com/User.Read https://graph.microsoft.com/Mail.ReadWrite https://graph.microsoft.com/Mail.Send"
    @Volatile var codeError: String? = null
    /** The error a refresh is answered with, instead of a new token: invalid_grant, interaction_required. */
    @Volatile var refreshError: String? = null

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/common/oauth2/v2.0/token") { ex -> token(ex) }
        createContext("/v1.0/") { ex -> graph(ex) }
        start()
    }
    val root = "http://127.0.0.1:${server.address.port}"
    val base = "$root/v1.0"

    override fun close() = server.stop(0)

    private fun token(ex: HttpExchange) {
        val q = BrowserSignIn.query(String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8))
        tokenRequests += q
        if (q.containsKey("client_secret")) return send(ex, 400, mapOf("error" to "invalid_client"))
        val ok = when (q["grant_type"]) {
            "authorization_code" -> codeError == null && q["code"] != null && q["code_verifier"] != null
            "refresh_token" -> refreshError == null && refreshTokens.remove(q["refresh_token"])
            else -> false
        }
        if (!ok) return send(ex, 400, mapOf("error" to (if (q["grant_type"] == "refresh_token") refreshError ?: "invalid_grant" else codeError ?: "invalid_grant")))
        val n = issued.incrementAndGet()
        val access = "at-$n"
        val refresh = "rt-$n"
        accessTokens += access
        refreshTokens += refresh
        send(ex, 200, mapOf("access_token" to access, "refresh_token" to refresh, "expires_in" to 3599, "scope" to grantedScope, "token_type" to "Bearer"))
    }

    /** Every access token handed out stops working: the next call gets a 401 and renews it. */
    fun expireAccess() = accessTokens.clear()

    // ---- Graph ---------------------------------------------------------------------------------------------------

    private fun graph(ex: HttpExchange) {
        val path = ex.requestURI.rawPath.removePrefix("/v1.0")
        val q = query(ex.requestURI.rawQuery)
        requests += "${ex.requestMethod} $path"
        if (ex.requestMethod != "GET") return send(ex, 405, error("ErrorInvalidRequest"))
        val bearer = ex.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")
        if (bearer !in accessTokens) return send(ex, 401, error("InvalidAuthenticationToken"))
        if (path == "/me") return send(ex, 200, mapOf("displayName" to name, "mail" to email, "userPrincipalName" to email))
        if (throttle.get() > 0 && throttle.getAndDecrement() > 0) {
            retryAfter?.let { ex.responseHeaders.add("Retry-After", it) }
            return send(ex, 429, error("ApplicationThrottled"))
        }
        val immutable = ex.requestHeaders.getFirst("Prefer").orEmpty().contains("IdType=\"ImmutableId\"")
        if (!immutable) return send(ex, 400, error("ImmutableIdNotAsked"))
        val parts = path.removePrefix("/").split('/').map { URLDecoder.decode(it, StandardCharsets.UTF_8) }
        when {
            parts.size == 3 && parts[1] == "mailFolders" -> {
                val id = folders[parts[2]] ?: return send(ex, 404, error("ErrorItemNotFound"))
                send(ex, 200, mapOf("id" to id, "displayName" to parts[2], "totalItemCount" to messages.values.count { it.folder == id }))
            }
            parts.size == 5 && parts[1] == "mailFolders" && parts[4] == "delta" -> delta(ex, parts[2], q)
            parts.size == 4 && parts[1] == "mailFolders" && parts[3] == "messages" -> {
                val top = q["\$top"]?.toInt() ?: 10
                send(ex, 200, mapOf("value" to messages.values.filter { it.folder == parts[2] }.sortedByDescending { it.received }.take(top).map(::fields)))
            }
            parts.size == 3 && parts[1] == "messages" && throttleLookups -> {
                retryAfter?.let { ex.responseHeaders.add("Retry-After", it) }
                send(ex, 429, error("ApplicationThrottled"))
            }
            parts.size == 3 && parts[1] == "messages" -> messages[parts[2]]?.let { send(ex, 200, fields(it)) } ?: send(ex, 404, error("ErrorItemNotFound"))
            parts.size == 4 && parts[1] == "messages" && parts[3] == "\$value" -> {
                val m = messages[parts[2]] ?: return send(ex, 404, error("ErrorItemNotFound"))
                val bytes = m.mime ?: "Subject: ${m.subject}\r\nFrom: ${m.from}\r\nContent-Type: text/plain\r\n\r\nHello from ${m.subject}\r\n".toByteArray()
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            else -> send(ex, 404, error("ErrorInvalidUrl"))
        }
    }

    private fun delta(ex: HttpExchange, folder: String, q: Map<String, String>) {
        val pageSize = Regex("odata.maxpagesize=(\\d+)").find(ex.requestHeaders.getFirst("Prefer").orEmpty())?.groupValues?.get(1)?.toInt() ?: 10
        val link = "$base/me/mailFolders/$folder/messages/delta"
        val deltaToken = q["\$deltatoken"]
        if (deltaToken != null && deltaToken.toInt() <= expiredUpTo) {
            ex.responseHeaders.add("Location", "$link?\$deltatoken=")
            return send(ex, 410, error("SyncStateNotFound"))
        }
        val skip = q["\$skiptoken"]
        if ((skip != null && skip.substringBefore(':') in expiredListings) || (skip == null && deltaToken == null && freshGone)) {
            return send(ex, 410, error("SyncStateNotFound"))
        }
        val (listing, offset) = when {
            skip != null -> skip.substringBefore(':') to skip.substringAfter(':').toInt()
            deltaToken != null -> {
                // What changed in this folder since then: each message once, as it is now.
                val since = deltaToken.toInt()
                val touched = changes.filter { it.first > since && it.second == folder }.map { it.third }.distinct()
                newListing(touched.map { "c:$it" }) to 0
            }
            else -> {
                require(q["\$orderby"] == "receivedDateTime desc") { "the delta asks newest first" }
                newListing(messages.values.filter { it.folder == folder && it.id !in unlisted }.sortedByDescending { it.received }.map { "c:${it.id}" }) to 0
            }
        }
        val all = listings.getValue(listing)
        if (offset > 0) onLaterPage(offset)
        val page = all.drop(offset).take(pageSize).map { entry ->
            val id = entry.removePrefix("c:")
            val m = messages[id]
            if (m != null && m.folder == folder) fields(m) else mapOf("id" to id, "@removed" to mapOf("reason" to "deleted"))
        }
        val next = offset + pageSize
        val body = if (next < all.size) mapOf("value" to page, "@odata.nextLink" to "$link?\$skiptoken=$listing:$next")
        else mapOf("value" to page, "@odata.deltaLink" to "$link?\$deltatoken=${seq.get()}")
        send(ex, 200, body)
    }

    private fun newListing(entries: List<String>): String = "L${listingIds.incrementAndGet()}".also { listings[it] = entries }

    private fun fields(m: Msg) = mapOf(
        "id" to m.id,
        "conversationId" to m.conversation,
        "internetMessageId" to "<${m.id}@example.com>",
        "subject" to m.subject,
        "from" to mapOf("emailAddress" to mapOf("name" to "Tess", "address" to m.from)),
        "toRecipients" to listOf(mapOf("emailAddress" to mapOf("name" to name, "address" to email))),
        "ccRecipients" to emptyList<Any>(),
        "receivedDateTime" to m.received.toString(),
        "sentDateTime" to m.received.toString(),
        "isRead" to m.isRead,
        "isDraft" to false,
        "flag" to mapOf("flagStatus" to if (m.flagged) "flagged" else "notFlagged"),
        "hasAttachments" to m.hasAttachments,
        "bodyPreview" to "Hello from ${m.subject}",
        "parentFolderId" to m.folder,
    )

    // ---- the mailbox changing ------------------------------------------------------------------------------------

    fun deliver(m: Msg): Msg {
        messages[m.id] = m
        changes += Triple(seq.incrementAndGet(), m.folder, m.id)
        return m
    }

    fun move(id: String, toFolder: String) {
        val m = messages.getValue(id)
        val from = m.folder
        m.folder = toFolder
        val n = seq.incrementAndGet()
        changes += Triple(n, from, id)
        changes += Triple(n, toFolder, id)
    }

    fun delete(id: String) {
        val m = messages.remove(id) ?: return
        changes += Triple(seq.incrementAndGet(), m.folder, id)
    }

    fun read(id: String, read: Boolean = true) {
        val m = messages.getValue(id)
        m.isRead = read
        changes += Triple(seq.incrementAndGet(), m.folder, id)
    }

    /** A message moved or gone without Graph's delta saying so: as after a delta link has expired. */
    fun quietly(block: () -> Unit) {
        val before = changes.size
        block()
        while (changes.size > before) changes.removeAt(changes.size - 1)
    }

    private fun error(code: String) = mapOf("error" to mapOf("code" to code, "message" to "made up"))

    private fun send(ex: HttpExchange, status: Int, body: Any?) {
        val bytes = json.writeValueAsBytes(body)
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun query(raw: String?): Map<String, String> = BrowserSignIn.query(raw)
}
