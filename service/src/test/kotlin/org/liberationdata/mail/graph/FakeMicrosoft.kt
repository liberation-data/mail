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
 * (`/v1.0`) holding one mailbox, with delta queries as Graph documents them, and the writes Mail makes: PATCH of a
 * message, move, sendMail (MIME), drafts made in Drafts, permanentDelete. Ids are immutable: a move keeps a message's
 * id, unless [moveGivesNewId]. Nothing here reaches Microsoft.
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
        var isDraft: Boolean = false,
        var changeKey: String = "ck-0",
        val internetMessageId: String = "<$id@example.com>",
        var to: List<Pair<String, String?>> = emptyList(),
        var cc: List<Pair<String, String?>> = emptyList(),
        var bcc: List<Pair<String, String?>> = emptyList(),
        var body: String? = null,
        var subjectNow: String = subject,
        /** Headers as `internetMessageHeaders` gives them (name, value). */
        val headers: List<Pair<String, String>> = emptyList(),
        /** `singleValueExtendedProperties` given when it was made or changed, by id. */
        val extended: MutableMap<String, String> = mutableMapOf(),
        /** A meeting request: Graph calls it an eventMessageRequest. */
        val meeting: Boolean = false,
    )

    /** What sendMail was given as fields: each message's JSON. */
    val sentFields = CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>()

    /** What sendMail was given, each as the MIME Graph took. */
    val sent = CopyOnWriteArrayList<jakarta.mail.internet.MimeMessage>()

    /** A move answers with a new id, as a mailbox without immutable ids would: Mail must cope all the same. */
    @Volatile var moveGivesNewId = false

    /**
     * How the next [failWrites] writes (PATCH or POST) go wrong: [Fail.DROP] makes the write, then closes the connection
     * unanswered; [Fail.SLOW] makes it, then answers after [slowMillis]; [Fail.ERROR] makes it and answers 500;
     * [Fail.THROTTLE] answers 429 with [retryAfter], not making it; [Fail.LOST] closes the connection unanswered without
     * making it (lost on its way in).
     */
    enum class Fail { DROP, SLOW, ERROR, THROTTLE, LOST }
    @Volatile var fail: Fail = Fail.DROP
    val failWrites = AtomicInteger()
    /** Only writes whose path ends so fail: `/move`, `/sendMail`… (null: any). */
    @Volatile var failOnly: String? = null
    @Volatile var slowMillis = 5_000L

    /** sendMail is answered with this error (status to code), not sent. */
    @Volatile var refuseSend: Pair<Int, String>? = null

    /** sendMail gives the message another Message-ID, as a server may: it is then found by its X-Send-ID. */
    @Volatile var rewriteMessageId = false

    /** Graph's most for one request. */
    val requestLimit = 4 * 1024 * 1024
    private val drafts = AtomicInteger()
    private val changeKeys = AtomicInteger()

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

    /**
     * Every delta link handed out so far, and those that follow from it, gives no `changeKey`: they were asked for
     * without it, and Graph keeps the fields a listing began with in its links.
     */
    fun forgetChangeKeys() {
        keylessUpTo = seq.get()
    }
    @Volatile private var keylessUpTo = -1

    /** Messages a listing gives again on each later page, as they are by then: changed, or gone, since the page that gave them. */
    val givenAgain: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The folders listed from the start, one for each time. */
    val listedAfresh = CopyOnWriteArrayList<String>()

    /** A delta query from the start is answered 410 Gone as well: a Graph that won't list the folder at all. */
    @Volatile var freshGone = false

    /** Asking for one message by its id gets a 429 (with [retryAfter]), as long as this says so. */
    @Volatile var throttleLookups = false

    /** Asking for one message whole (as a listing gives it) is answered 409, as long as this says so. */
    @Volatile var refuseWhole = false

    /** Asking for one of these messages by its id is answered with its status here. */
    val refused: MutableMap<String, Int> = ConcurrentHashMap()

    /** A listing of a conversation gives this many messages a page, or is turned down with this status (400: a filter Graph won't take). */
    @Volatile var conversationPage = 100
    @Volatile var refuseConversations: Int? = null

    /** How many next requests get a 429, with [retryAfter] seconds (null: none said). */
    val throttle = AtomicInteger()
    @Volatile var retryAfter: String? = "1"
    /** Each Graph request taken (its method and path): one with no access token of this fake's is in [refusedRequests] instead (#731). */
    val requests = CopyOnWriteArrayList<String>()
    /** Each Graph request turned away for its access token (401): an expired one, or another fake's, as a client left running has. */
    val refusedRequests = CopyOnWriteArrayList<String>()
    /** Messages a delta listing leaves out, though asking for them by id finds them. */
    val unlisted: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /**
     * Messages a listing from the start lags behind on: its later pages give each again, as it was when the listing
     * began, whatever was done to it since (Graph's delta behind a move, #266).
     */
    val lagging: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val snapshots = ConcurrentHashMap<String, Map<String, Map<String, Any?>>>()
    /** Called as each delta page after the first of a listing is served: a test looks at the store then. */
    @Volatile var onLaterPage: (offset: Int) -> Unit = {}
    /** Called as each delta page has been read, before it is answered. */
    @Volatile var beforeAnswer: (offset: Int) -> Unit = {}
    /** Called as each message asked for by itself (its id) has been read, before it is answered. */
    @Volatile var afterRead: (id: String) -> Unit = {}
    /** Called as each write (its method and path) has been made, before it is answered: where a sync can come between. */
    @Volatile var afterWrite: (method: String, path: String) -> Unit = { _, _ -> }

    // ---- the identity platform -----------------------------------------------------------------------------------

    /** Each token request answered with a token; one refused is in [refusedTokenRequests] instead (#731). */
    val tokenRequests = CopyOnWriteArrayList<Map<String, String>>()
    /** Each token request refused (400): a secret sent, a code or refresh token not taken (another fake's, or used). */
    val refusedTokenRequests = CopyOnWriteArrayList<Map<String, String>>()
    /**
     * This fake's own, in every token it hands out: one another fake gave is turned away here, as Microsoft would. A
     * client a test left running, its fake gone, that reaches this one on the same port is refused, and no read of it
     * reaches this test's callbacks or counts (#722).
     */
    private val own = java.util.UUID.randomUUID().toString().substring(0, 8)
    /** The [n]th refresh token this fake hands out. */
    fun refreshToken(n: Int) = "rt-$own-$n"
    /** The refresh token a test's kept token starts with: taken once, as any other is. */
    val firstRefreshToken = refreshToken(0)
    /** Refresh tokens it takes; one used is replaced, as Microsoft's are. */
    val refreshTokens: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { add(firstRefreshToken) }
    val accessTokens: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val issued = AtomicInteger()
    @Volatile var grantedScope = "openid profile offline_access https://graph.microsoft.com/User.Read https://graph.microsoft.com/Mail.ReadWrite https://graph.microsoft.com/Mail.Send"
    @Volatile var codeError: String? = null
    /** The error a refresh is answered with, instead of a new token: invalid_grant, interaction_required. */
    @Volatile var refreshError: String? = null

    private var server = serve(0)
    private val port = server.address.port
    val root = "http://127.0.0.1:$port"
    val base = "$root/v1.0"

    private fun serve(port: Int) = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0).apply {
        createContext("/common/oauth2/v2.0/token") { ex -> token(ex) }
        createContext("/v1.0/") { ex -> graph(ex) }
        // A slow answer mustn't hold up the rest.
        executor = java.util.concurrent.Executors.newCachedThreadPool()
        start()
    }

    /** No Microsoft to reach: nothing listens on its port (connections refused), as when offline. */
    @Synchronized fun offline() = server.stop(0)

    /** Back again, on the same port, with the same mailbox. */
    @Synchronized fun online() {
        server = serve(port)
    }

    override fun close() = server.stop(0)

    private fun token(ex: HttpExchange) {
        val q = BrowserSignIn.query(String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8))
        if (q.containsKey("client_secret")) {
            refusedTokenRequests += q
            return send(ex, 400, mapOf("error" to "invalid_client"))
        }
        val ok = when (q["grant_type"]) {
            "authorization_code" -> codeError == null && q["code"] != null && q["code_verifier"] != null
            "refresh_token" -> refreshError == null && refreshTokens.remove(q["refresh_token"])
            else -> false
        }
        (if (ok) tokenRequests else refusedTokenRequests) += q
        if (!ok) return send(ex, 400, mapOf("error" to (if (q["grant_type"] == "refresh_token") refreshError ?: "invalid_grant" else codeError ?: "invalid_grant")))
        val n = issued.incrementAndGet()
        val access = "at-$own-$n"
        val refresh = refreshToken(n)
        accessTokens += access
        refreshTokens += refresh
        send(ex, 200, mapOf("access_token" to access, "refresh_token" to refresh, "expires_in" to 3599, "scope" to grantedScope, "token_type" to "Bearer"))
    }

    /** What `/me` gives as the account's addresses, each with its kind (SMTP:, its main one; smtp:; SIP:). */
    @Volatile var proxyAddresses: List<String> = emptyList()

    /** Every access token handed out stops working: the next call gets a 401 and renews it. */
    fun expireAccess() = accessTokens.clear()

    // ---- Graph ---------------------------------------------------------------------------------------------------

    private fun graph(ex: HttpExchange) {
        val path = ex.requestURI.rawPath.removePrefix("/v1.0")
        val q = query(ex.requestURI.rawQuery)
        val bearer = ex.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")
        if (bearer !in accessTokens) {
            refusedRequests += "${ex.requestMethod} $path"
            return send(ex, 401, error("InvalidAuthenticationToken"))
        }
        requests += "${ex.requestMethod} $path"
        if (path == "/me" && q["\$select"] == "proxyAddresses") return send(ex, 200, mapOf("proxyAddresses" to proxyAddresses))
        if (path == "/me") return send(ex, 200, mapOf("displayName" to name, "mail" to email, "userPrincipalName" to email))
        if (throttle.get() > 0 && throttle.getAndDecrement() > 0) {
            retryAfter?.let { ex.responseHeaders.add("Retry-After", it) }
            return send(ex, 429, error("ApplicationThrottled"))
        }
        val immutable = ex.requestHeaders.getFirst("Prefer").orEmpty().contains("IdType=\"ImmutableId\"")
        if (!immutable) return send(ex, 400, error("ImmutableIdNotAsked"))
        val parts = path.removePrefix("/").split('/').map { URLDecoder.decode(it, StandardCharsets.UTF_8) }
        if (ex.requestMethod != "GET") return write(ex, parts)
        when {
            parts.size == 3 && parts[1] == "mailFolders" -> {
                val id = folders[parts[2]] ?: return send(ex, 404, error("ErrorItemNotFound"))
                send(ex, 200, mapOf("id" to id, "displayName" to parts[2], "totalItemCount" to messages.values.count { it.folder == id }))
            }
            // A conversation's messages, in every folder, a page at a time.
            parts.size == 2 && parts[1] == "messages" -> {
                val conversation = Regex("^conversationId eq '((?:[^']|'')*)'$").find(q["\$filter"].orEmpty())?.groupValues?.get(1)?.replace("''", "'")
                refuseConversations?.let { return send(ex, it, error(if (it == 400) "InefficientFilter" else "ErrorIrresolvableConflict")) }
                // A quote in it not doubled is no filter.
                if (conversation == null) return send(ex, 400, error("ErrorInvalidUrlQueryFilter"))
                val all = messages.values.filter { it.conversation == conversation }.sortedBy { it.id }
                val from = q["\$skip"]?.toInt() ?: 0
                val select = q["\$select"].orEmpty().split(',').toSet()
                send(ex, 200, buildMap {
                    put("value", all.drop(from).take(conversationPage).map { m -> fields(m).filterKeys { it in select } })
                    if (all.size > from + conversationPage) put("@odata.nextLink", "$base/me/messages?${ex.requestURI.rawQuery.substringBefore("&\$skip")}&\$skip=${from + conversationPage}")
                })
            }
            parts.size == 5 && parts[1] == "mailFolders" && parts[4] == "delta" -> delta(ex, parts[2], q)
            parts.size == 4 && parts[1] == "mailFolders" && parts[3] == "messages" -> {
                val top = q["\$top"]?.toInt() ?: 10
                val folder = folders[parts[2]] ?: parts[2]
                var list = messages.values.filter { it.folder == folder }.sortedByDescending { it.received }
                val filter = q["\$filter"]
                if (filter != null) {
                    val mid = Regex("^internetMessageId eq '(.*)'$").find(filter)?.groupValues?.get(1)?.replace("''", "'")
                    val since = Regex("^sentDateTime ge (\\S+)$").find(filter)?.groupValues?.get(1)?.let(Instant::parse)
                    list = when {
                        mid != null -> list.filter { it.internetMessageId == mid }
                        since != null -> list.filter { !it.received.isBefore(since) }
                        else -> return send(ex, 400, error("ErrorInvalidUrlQueryFilter"))
                    }
                }
                val page = list.take(top)
                send(ex, 200, buildMap {
                    put("value", page.map(::fields))
                    if (list.size > top) put("@odata.nextLink", "$base/me/mailFolders/$folder/messages?\$skip=$top")
                })
            }
            parts.size == 3 && parts[1] == "messages" && throttleLookups -> {
                retryAfter?.let { ex.responseHeaders.add("Retry-After", it) }
                send(ex, 429, error("ApplicationThrottled"))
            }
            parts.size == 3 && parts[1] == "messages" && refuseWhole && "conversationId" in q["\$select"].orEmpty() -> send(ex, 409, error("ErrorIrresolvableConflict"))
            parts.size == 3 && parts[1] == "messages" && ex.requestMethod == "GET" && parts[2] in refused -> send(ex, refused.getValue(parts[2]), error("ErrorRefused"))
            // Only the fields asked for, as Graph gives them: a look that leaves one out doesn't see it.
            parts.size == 3 && parts[1] == "messages" -> messages[parts[2]]?.let { m ->
                val select = q["\$select"]?.split(',')?.toSet()
                val read = fields(m).let { all -> if (select == null) all else all.filterKeys { it == "id" || it in select } }.toMutableMap()
                if (select != null && "body" in select) {
                    val c = org.liberationdata.mail.gmail.MimeParts.walk(mimeOf(m))
                    // Graph takes scripts out of it unless told not to.
                    val whole = "outlook.allow-unsafe-html" in ex.requestHeaders.getFirst("Prefer").orEmpty()
                    read["body"] = mapOf("contentType" to if (c.html != null) "html" else "text", "content" to (c.html?.let { if (whole) it else it.replace(Regex("<script.*?</script>"), "") } ?: c.text.orEmpty()))
                    if (m.meeting) read["@odata.type"] = "#microsoft.graph.eventMessageRequest"
                }
                afterRead(m.id)
                send(ex, 200, read)
            } ?: send(ex, 404, error("ErrorItemNotFound"))
            parts.size == 4 && parts[1] == "messages" && parts[3] == "\$value" -> {
                val m = messages[parts[2]] ?: return send(ex, 404, error("ErrorItemNotFound"))
                served.addAndGet((m.mime?.size ?: 0).toLong())
                val bytes = m.mime ?: "Subject: ${m.subject}\r\nFrom: ${m.from}\r\nContent-Type: text/plain\r\n\r\nHello from ${m.subject}\r\n".toByteArray()
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            parts.size == 4 && parts[1] == "messages" && parts[3] == "attachments" -> {
                val m = messages[parts[2]] ?: return send(ex, 404, error("ErrorItemNotFound"))
                if (refuseAttachments != 0) return send(ex, refuseAttachments, error("RequestBroker--ParseUri"))
                val select = q["\$select"].orEmpty().split(',').map { it.substringAfterLast('/') }.toSet()
                val all = attached(m)
                val from = q["\$skip"]?.toInt() ?: 0
                send(ex, 200, buildMap {
                    put("value", all.drop(from).take(attachmentPage).map { a -> a.filterKeys { it in select || it == "@odata.type" } })
                    if (all.size > from + attachmentPage) put("@odata.nextLink", "$base/me/messages/${m.id}/attachments?${ex.requestURI.rawQuery.substringBefore("&\$skip")}&\$skip=${from + attachmentPage}")
                })
            }
            parts.size == 6 && parts[1] == "messages" && parts[3] == "attachments" && parts[5] == "\$value" -> {
                if (refuseFiles != 0) return send(ex, refuseFiles, error("ErrorAccessDenied"))
                val part = messages[parts[2]]?.let { m -> attached(m).firstOrNull { it["id"] == parts[4] }?.let { org.liberationdata.mail.gmail.MimeParts.find(mimeOf(m), parts[4].removePrefix("att/")) } }
                    ?: return send(ex, 404, error("ErrorItemNotFound"))
                val bytes = org.liberationdata.mail.gmail.MimeParts.bytes(part)
                served.addAndGet(bytes.size.toLong())
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            else -> send(ex, 404, error("ErrorInvalidUrl"))
        }
    }

    /** The status the list of a message's attachments is refused with; 0: it isn't. */
    @Volatile var refuseAttachments = 0
    /** The status a file asked for by its id is refused with; 0: it isn't. */
    @Volatile var refuseFiles = 0
    @Volatile var attachmentPage = 10
    /** Bytes given of messages' MIME and of files. */
    val served = java.util.concurrent.atomic.AtomicLong()

    private fun mimeOf(m: Msg) = jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(java.util.Properties()), (m.mime ?: ByteArray(0)).inputStream())

    /** What is attached to [m], from its MIME, as Graph lists it: a calendar part of its body isn't there; its id has a slash in it. */
    private fun attached(m: Msg): List<Map<String, Any?>> = if (m.mime == null) emptyList() else org.liberationdata.mail.gmail.MimeParts.walk(mimeOf(m)).attachments
        .filter { it.mimeType != "text/calendar" || it.name != "invite.ics" }.map { a ->
            mapOf(
                "@odata.type" to if (a.mimeType == "message/rfc822") "#microsoft.graph.itemAttachment" else "#microsoft.graph.fileAttachment",
                "id" to "att/${a.partId}", "name" to a.name, "contentType" to a.mimeType, "size" to a.size, "isInline" to (a.contentId != null), "contentId" to a.contentId.takeIf { !hideContentIds },
            )
        }
    /** Files are listed without their Content-ID. */
    @Volatile var hideContentIds = false

    private fun delta(ex: HttpExchange, folder: String, q: Map<String, String>) {
        val pageSize = Regex("odata.maxpagesize=(\\d+)").find(ex.requestHeaders.getFirst("Prefer").orEmpty())?.groupValues?.get(1)?.toInt() ?: 10
        val link = "$base/me/mailFolders/$folder/messages/delta"
        val given = q["\$deltatoken"]
        val deltaToken = given?.removeSuffix(KEYLESS)
        val keyless = given != null && (given != deltaToken || given.toInt() <= keylessUpTo)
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
                listedAfresh += folder
                require(q["\$orderby"] == "receivedDateTime desc") { "the delta asks newest first" }
                val listed = messages.values.filter { it.folder == folder && it.id !in unlisted }.sortedByDescending { it.received }
                newListing(listed.map { "c:${it.id}" }).also { l -> snapshots[l] = listed.associate { it.id to fields(it) } } to 0
            }
        }
        val all = listings.getValue(listing)
        if (offset > 0) onLaterPage(offset)
        val late = if (offset == 0) emptyList() else all.take(offset).map { it.removePrefix("c:") }.filter { it in lagging }.mapNotNull { snapshots[listing]?.get(it) }
        val again = all.take(offset).filter { it.removePrefix("c:") in givenAgain }
        val page = late + (again + all.drop(offset).take(pageSize)).map { entry ->
            val id = entry.removePrefix("c:")
            val m = messages[id]
            if (m != null && m.folder == folder) fields(m).filterKeys { !keyless || it != "changeKey" } else mapOf("id" to id, "@removed" to mapOf("reason" to "deleted"))
        }
        beforeAnswer(offset)
        val next = offset + pageSize
        val body = if (next < all.size) mapOf("value" to page, "@odata.nextLink" to "$link?\$skiptoken=$listing:$next")
        else mapOf("value" to page, "@odata.deltaLink" to "$link?\$deltatoken=${seq.get()}${if (keyless) KEYLESS else ""}")
        send(ex, 200, body)
    }

    private fun newListing(entries: List<String>): String = "L${listingIds.incrementAndGet()}".also { listings[it] = entries }

    private fun people(list: List<Pair<String, String?>>) = list.map { (a, n) -> mapOf("emailAddress" to mapOf("name" to n, "address" to a)) }

    fun fields(m: Msg) = mapOf(
        "id" to m.id,
        "conversationId" to m.conversation,
        "internetMessageId" to m.internetMessageId,
        "subject" to m.subjectNow,
        "from" to mapOf("emailAddress" to mapOf("name" to "Tess", "address" to m.from)),
        "toRecipients" to if (m.to.isEmpty() && !m.isDraft) listOf(mapOf("emailAddress" to mapOf("name" to name, "address" to email))) else people(m.to),
        "ccRecipients" to people(m.cc),
        "bccRecipients" to people(m.bcc),
        "receivedDateTime" to m.received.toString(),
        "sentDateTime" to m.received.toString(),
        "isRead" to m.isRead,
        "isDraft" to m.isDraft,
        "flag" to mapOf("flagStatus" to if (m.flagged) "flagged" else "notFlagged"),
        "hasAttachments" to m.hasAttachments,
        "bodyPreview" to "Hello from ${m.subjectNow}",
        "parentFolderId" to m.folder,
        "changeKey" to m.changeKey,
        "internetMessageHeaders" to m.headers.map { (n, v) -> mapOf("name" to n, "value" to v) },
    )

    // ---- writes ---------------------------------------------------------------------------------------------------

    private fun write(ex: HttpExchange, parts: List<String>) {
        val body = ex.requestBody.readAllBytes()
        if (body.size > requestLimit) return send(ex, 413, error("RequestEntityTooLarge"))
        // Graph reads sendMail's body as its Content-Type says: fields as JSON, MIME as text/plain (base64 has no brace).
        if (parts.last() == "sendMail" && ex.requestHeaders.getFirst("Content-Type") != (if (body.firstOrNull() == '{'.code.toByte()) "application/json" else "text/plain")) {
            return send(ex, 400, error("RequestBodyRead"))
        }
        val failing = (failOnly == null || ex.requestURI.rawPath.endsWith(failOnly!!)) && failWrites.get() > 0 && failWrites.getAndDecrement() > 0
        if (failing && fail == Fail.THROTTLE) {
            retryAfter?.let { ex.responseHeaders.add("Retry-After", it) }
            return send(ex, 429, error("ApplicationThrottled"))
        }
        if (failing && fail == Fail.LOST) return ex.close()
        val (status, answer) = synchronized(this) { made(ex.requestMethod, parts, body) }
        afterWrite(ex.requestMethod, ex.requestURI.rawPath.removePrefix("/v1.0"))
        if (failing) when (fail) {
            Fail.DROP -> return ex.close()
            Fail.SLOW -> Thread.sleep(slowMillis)
            Fail.ERROR -> return send(ex, 500, error("ErrorInternalServerError"))
            Fail.THROTTLE, Fail.LOST -> {}
        }
        if (answer == null) {
            ex.sendResponseHeaders(status, -1)
            ex.close()
        } else send(ex, status, answer)
    }

    /** Makes the write: its status and its answer (null: none). */
    private fun made(method: String, parts: List<String>, body: ByteArray): Pair<Int, Any?> {
        fun tree() = json.readTree(body)
        return when {
            method == "PATCH" && parts.size == 3 && parts[1] == "messages" -> {
                val m = messages[parts[2]] ?: return 404 to error("ErrorItemNotFound")
                val n = tree()
                n.path("isRead").takeIf { it.isBoolean }?.let { m.isRead = it.asBoolean() }
                n.path("flag").path("flagStatus").takeIf { it.isTextual }?.let { m.flagged = it.asText() == "flagged" }
                if (m.isDraft) {
                    n.path("subject").takeIf { it.isTextual }?.let { m.subjectNow = it.asText() }
                    n.path("body").path("content").takeIf { it.isTextual }?.let { m.body = it.asText() }
                    if (n.has("toRecipients")) m.to = recipients(n.path("toRecipients"))
                    if (n.has("ccRecipients")) m.cc = recipients(n.path("ccRecipients"))
                    if (n.has("bccRecipients")) m.bcc = recipients(n.path("bccRecipients"))
                    n.path("singleValueExtendedProperties").forEach { m.extended[it.path("id").asText()] = it.path("value").asText() }
                }
                m.changeKey = "ck-${changeKeys.incrementAndGet()}"
                changes += Triple(seq.incrementAndGet(), m.folder, m.id)
                200 to fields(m)
            }
            method == "POST" && parts.size == 4 && parts[1] == "messages" && parts[3] == "move" -> {
                val m = messages[parts[2]] ?: return 404 to error("ErrorItemNotFound")
                val dest = tree().path("destinationId").asText().let { folders[it] ?: it }
                if (dest !in folders.values) return 400 to error("ErrorInvalidIdMalformed")
                move(m.id, dest)
                val now = if (moveGivesNewId) {
                    val moved = messages.remove(m.id)!!.copy(id = "${m.id}-moved")
                    messages[moved.id] = moved
                    changes += Triple(seq.incrementAndGet(), dest, moved.id)
                    moved
                } else m
                201 to fields(now)
            }
            method == "POST" && parts.size == 4 && parts[1] == "messages" && parts[3] == "permanentDelete" -> {
                messages[parts[2]] ?: return 404 to error("ErrorItemNotFound")
                delete(parts[2])
                204 to null
            }
            method == "POST" && parts == listOf("me", "mailFolders", "drafts", "messages") -> {
                val n = tree()
                val m = Msg(
                    id = "d${drafts.incrementAndGet()}", folder = folders.getValue("drafts"), subject = n.path("subject").asText(""),
                    received = Instant.now(), isRead = true, from = email, isDraft = true, changeKey = "ck-${changeKeys.incrementAndGet()}",
                    internetMessageId = n.path("internetMessageId").asText("").ifEmpty { "<d${drafts.get()}@example.com>" },
                    to = recipients(n.path("toRecipients")), cc = recipients(n.path("ccRecipients")), bcc = recipients(n.path("bccRecipients")),
                    body = n.path("body").path("content").asText(null),
                )
                n.path("singleValueExtendedProperties").forEach { m.extended[it.path("id").asText()] = it.path("value").asText() }
                deliver(m)
                201 to fields(m)
            }
            method == "POST" && parts == listOf("me", "sendMail") -> {
                refuseSend?.let { (status, code) -> return status to error(code) }
                // JSON: base64 has no brace.
                if (body.firstOrNull() == '{'.code.toByte()) {
                    val m = tree().path("message")
                    // Graph takes no header of an app's that isn't named x-….
                    if (m.path("internetMessageHeaders").any { !it.path("name").asText().startsWith("x-", ignoreCase = true) }) return 400 to error("InvalidInternetMessageHeader")
                    sentFields.add(m)
                    val given = m.path("internetMessageId").asText("").ifEmpty { "<made-${sentFields.size}@outlook.example>" }
                    val inReplyTo = m.path("singleValueExtendedProperties").firstOrNull { it.path("id").asText() == "String 0x1042" }?.path("value")?.asText()
                    deliver(
                        Msg(
                            id = "sentf${sentFields.size}", folder = folders.getValue("sentitems"), subject = m.path("subject").asText(), received = Instant.now(), isRead = true,
                            conversation = messages.values.firstOrNull { inReplyTo != null && it.internetMessageId == inReplyTo }?.conversation ?: "conv-sentf${sentFields.size}", from = email,
                            internetMessageId = if (rewriteMessageId) "<rewritten-f${sentFields.size}@outlook.example>" else given,
                            headers = m.path("internetMessageHeaders").map { it.path("name").asText() to it.path("value").asText() },
                            hasAttachments = !m.path("attachments").isEmpty,
                            to = recipients(m.path("toRecipients")), cc = recipients(m.path("ccRecipients")), bcc = recipients(m.path("bccRecipients")),
                        ),
                    )
                    return 202 to null
                }
                val raw = java.util.Base64.getMimeDecoder().decode(body)
                val mime = jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(java.util.Properties()), raw.inputStream())
                sent += mime
                val given = mime.getHeader("Message-ID", null)!!
                val inReplyTo = mime.getHeader("In-Reply-To", null)
                val conversation = messages.values.firstOrNull { inReplyTo != null && it.internetMessageId == inReplyTo }?.conversation
                val n = sent.size
                val headers = listOf("Message-ID", "In-Reply-To", "References", "X-Send-ID").mapNotNull { h -> mime.getHeader(h, " ")?.let { h to it } }
                deliver(
                    Msg(
                        id = "sent$n", folder = folders.getValue("sentitems"), subject = mime.subject.orEmpty(), received = Instant.now(), isRead = true,
                        conversation = conversation ?: "conv-sent$n", from = email,
                        internetMessageId = if (rewriteMessageId) "<rewritten-$n@outlook.example>" else given, headers = headers,
                        // Its MIME as sent, for `/$value`: Graph's copy keeps its parts (a calendar part, invite.ics).
                        mime = raw, hasAttachments = mime.isMimeType("multipart/mixed"),
                        to = mime.getRecipients(jakarta.mail.Message.RecipientType.TO).orEmpty().map { (it as jakarta.mail.internet.InternetAddress).address to null },
                    ),
                )
                202 to null
            }
            else -> 404 to error("ErrorInvalidUrl")
        }
    }

    private fun recipients(n: com.fasterxml.jackson.databind.JsonNode) = n.map { it.path("emailAddress").path("address").asText() to it.path("emailAddress").path("name").asText(null) }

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

    /** Flagged or not elsewhere (in Outlook). */
    fun flag(id: String, flagged: Boolean = true) {
        val m = messages.getValue(id)
        m.flagged = flagged
        changes += Triple(seq.incrementAndGet(), m.folder, id)
    }

    /** A draft edited elsewhere (in Outlook): a new `changeKey`. */
    fun edit(id: String, subject: String) {
        val m = messages.getValue(id)
        m.subjectNow = subject
        m.changeKey = "ck-${changeKeys.incrementAndGet()}"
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

    private companion object {
        /** Ends a delta link's token whose listing began without `changeKey`. */
        const val KEYLESS = "-keyless"
    }
}
