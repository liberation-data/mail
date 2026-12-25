package org.liberationdata.mail.contacts

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.accounts.GoogleSignIn
import org.liberationdata.mail.accounts.OAuthClient
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A small Google on this computer: signing in (codes, tokens, revoking), an empty Gmail, and contacts as the People API's
 * page says they are given: pages, sync tokens that hold only for the question that gave them, deletions. [answer] says
 * what a People request gets first, for a test's own trouble.
 */
class FakeGoogle : AutoCloseable {
    class Asked(val token: String?, val params: Map<String, String>)
    class Reply(val status: Int, val body: String = "{}", val headers: Map<String, String> = emptyMap())

    /** What someone allows on Google's page. */
    class Grant(val email: String, val scopes: List<String>, val refresh: Boolean = true)

    private val json = jacksonObjectMapper()
    val asked = CopyOnWriteArrayList<Asked>()
    val revoked = CopyOnWriteArrayList<String>()
    @Volatile var answer: ((Asked) -> Reply?)? = null
    /** What a code is exchanged for is answered with this instead, when set. */
    @Volatile var exchange: (() -> Reply?)? = null
    @Volatile var page = 1000
    /** Sync tokens before this one have expired. */
    @Volatile var expiredBefore = 0

    private val codes = ConcurrentHashMap<String, Grant>()
    private val grants = ConcurrentHashMap<String, Grant>()
    private val made = AtomicInteger()
    /** By address: each change there was, the person as it left them (null: deleted), by resource name. */
    private val changes = ConcurrentHashMap<String, CopyOnWriteArrayList<Pair<String, ObjectNode?>>>()

    init { System.setProperty("sun.net.httpserver.nodelay", "true") }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newVirtualThreadPerTaskExecutor()
        createContext("/token") { ex -> reply(ex, token(GoogleSignIn.query(String(ex.requestBody.readAllBytes())))) }
        createContext("/revoke") { ex -> reply(ex, Reply(200).also { revoked += GoogleSignIn.query(String(ex.requestBody.readAllBytes())).getValue("token") }) }
        createContext("/profile") { ex -> reply(ex, grants[bearer(ex)]?.let { Reply(200, """{"emailAddress":"${it.email}","historyId":"1"}""") } ?: Reply(401)) }
        createContext("/gmail") { ex -> reply(ex, gmail(ex)) }
        createContext("/people.googleapis.com") { ex -> reply(ex, people(ex)) }
        createContext("/lh3.googleusercontent.com") { ex -> photo(ex) }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    val client = OAuthClient("client-1", "secret-1", authUri = "$base/auth", tokenUri = "$base/token")
    val profileUrl = "$base/profile"
    val revokeUrl = "$base/revoke"
    val gmailUrl = "$base/gmail"

    /** Every host asked for, which is to be the one. */
    val hosts = CopyOnWriteArrayList<String>()
    fun http() = PeopleHttp { url -> hosts += "${url.scheme}://${url.host}:${url.port}"; URI.create("$base/${url.host}${url.rawPath}?${url.rawQuery}") }

    override fun close() = server.stop(0)

    /** Someone saying yes on Google's page: a code for it. */
    fun allow(grant: Grant): String = "code-${made.incrementAndGet()}".also { codes[it] = grant }

    /** A sign-in as Mail keeps it. */
    fun signIn(email: String, vararg scopes: String): ObjectNode {
        val n = made.incrementAndGet()
        val grant = Grant(email, scopes.toList())
        grants["at-$n"] = grant
        grants["rt-$n"] = grant
        return json.createObjectNode().put("token", "at-$n").put("refresh_token", "rt-$n").put("token_uri", client.tokenUri)
            .put("client_id", client.clientId).put("client_secret", client.clientSecret).put("expiry", "2999-01-01T00:00:00Z").put("account", email)
            .also { t -> t.putArray("scopes").apply { scopes.forEach(::add) } }
    }

    /** Whether [refresh] is still a sign-in for [email]'s mail. */
    fun good(refresh: String, email: String) = grants[refresh].let { it != null && it.email == email && GoogleSignIn.SCOPES.all(it.scopes::contains) }

    /** An access token ended early. */
    fun end(access: String) { grants.remove(access) }

    /** Contacts' photos on Google's photo host, by path; and each asked for, with its query and whether anything of the account came with it. */
    val photos = ConcurrentHashMap<String, ByteArray>()
    val photosAsked = CopyOnWriteArrayList<String>()
    @Volatile var photoStatus = 200

    private fun photo(ex: HttpExchange) {
        val path = ex.requestURI.rawPath.removePrefix("/lh3.googleusercontent.com")
        photosAsked += "$path?${ex.requestURI.rawQuery}" + if (ex.requestHeaders.containsKey("Authorization") || ex.requestHeaders.containsKey("Cookie")) " with the account's" else ""
        val bytes = photos[path]
        try {
            if (bytes == null || photoStatus != 200) ex.sendResponseHeaders(if (bytes == null) 404 else photoStatus, -1)
            else {
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.write(bytes)
            }
        } finally {
            ex.close()
        }
    }

    /** [photo]: the URL of the photo they saved; [initials]: of the picture Google makes of their initials when there is none (`default`). */
    fun put(email: String, id: String, name: String?, vararg emails: String, organization: String? = null, before: String? = null, photo: String? = null, initials: String? = null) {
        val p = json.createObjectNode().put("resourceName", "people/$id").put("etag", "e$id")
        p.putObject("metadata").apply { if (before != null) putArray("previousResourceNames").add("people/$before") }
        if (name != null) p.putArray("names").apply { addObject().put("displayName", "Not $name"); addObject().put("displayName", name).putObject("metadata").put("primary", true) }
        if (emails.isNotEmpty()) p.putArray("emailAddresses").apply { emails.forEach { addObject().put("value", it) } }
        if (organization != null) p.putArray("organizations").addObject().put("name", organization)
        if (photo != null || initials != null) p.putArray("photos").apply {
            initials?.let { addObject().put("url", it).put("default", true).putObject("metadata").put("primary", true) }
            photo?.let { addObject().put("url", it) }
        }
        of(email) += "people/$id" to p
    }

    fun remove(email: String, id: String) { of(email) += "people/$id" to null }

    private fun of(email: String) = changes.computeIfAbsent(email) { CopyOnWriteArrayList() }
    private fun bearer(ex: HttpExchange) = ex.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ").orEmpty()

    private fun token(q: Map<String, String>): Reply {
        if (q["grant_type"] == "refresh_token") {
            val grant = grants[q["refresh_token"]] ?: return Reply(400, """{"error":"invalid_grant"}""")
            return given(grant, null)
        }
        exchange?.invoke()?.let { return it }
        val grant = codes.remove(q["code"]) ?: return Reply(400, """{"error":"invalid_grant"}""")
        return given(grant, "rt-${made.incrementAndGet()}".takeIf { grant.refresh })
    }

    private fun given(grant: Grant, refresh: String?): Reply {
        val access = "at-${made.incrementAndGet()}"
        grants[access] = grant
        if (refresh != null) grants[refresh] = grant
        return Reply(200, json.writeValueAsString(mapOf("access_token" to access, "expires_in" to 3599, "scope" to grant.scopes.joinToString(" ")) + (refresh?.let { mapOf("refresh_token" to it) } ?: emptyMap())))
    }

    private fun gmail(ex: HttpExchange): Reply {
        val grant = grants[bearer(ex)] ?: return Reply(401)
        return if (ex.requestURI.path.endsWith("/profile")) Reply(200, """{"emailAddress":"${grant.email}","messagesTotal":0,"threadsTotal":0,"historyId":"1"}""") else Reply(200)
    }

    private fun people(ex: HttpExchange): Reply {
        val a = Asked(bearer(ex), GoogleSignIn.query(ex.requestURI.rawQuery))
        asked += a
        check(ex.requestMethod == "GET" && ex.requestURI.path == "/people.googleapis.com/v1/people/me/connections") { "Mail only lists connections" }
        answer?.invoke(a)?.let { return it }
        val grant = grants[a.token] ?: return error(401, "UNAUTHENTICATED", "ACCESS_TOKEN_EXPIRED")
        if (GoogleContacts.SCOPE !in grant.scopes) return error(403, "PERMISSION_DENIED", "ACCESS_TOKEN_SCOPE_INSUFFICIENT")
        val all = of(grant.email).toList()
        val rest = (a.params - "pageToken" - "syncToken").toSortedMap().toString().hashCode()
        fun at(token: String): Int? = token.split(':').takeIf { it[1] == "$rest" }?.get(2)?.toInt()
        val since = a.params["syncToken"]?.let { at(it) ?: return error(400, "INVALID_ARGUMENT", "") } ?: 0
        if (since < expiredBefore) if ("syncToken" in a.params) return error(400, "FAILED_PRECONDITION", "EXPIRED_SYNC_TOKEN")
        val from = a.params["pageToken"]?.let { at(it) ?: return error(400, "INVALID_ARGUMENT", "") } ?: 0
        val now = LinkedHashMap<String, ObjectNode?>().apply { for ((id, p) in all.drop(since)) { remove(id); put(id, p) } }
        val listed = if ("syncToken" in a.params) now.map { (id, p) -> p ?: json.createObjectNode().put("resourceName", id).apply { putObject("metadata").put("deleted", true) } } else now.values.filterNotNull()
        val most = minOf(page, a.params.getValue("pageSize").toInt())
        val body = json.createObjectNode()
        listed.drop(from).take(most).takeIf { it.isNotEmpty() }?.let { some -> body.putArray("connections").addAll(some as List<JsonNode>) }
        if (from + most < listed.size) body.put("nextPageToken", "page:$rest:${from + most}")
        else if (a.params["requestSyncToken"] == "true") body.put("nextSyncToken", "sync:$rest:${all.size}")
        return Reply(200, body.toString())
    }

    companion object {
        const val MAIL = "https://www.googleapis.com/auth/gmail.modify"

        fun error(status: Int, code: String, reason: String, words: String = "Ada ada@home.example") =
            Reply(status, """{"error":{"code":$status,"message":"$words","status":"$code","details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"$reason","domain":"googleapis.com"}]}}""")
    }

    private fun reply(ex: HttpExchange, r: Reply) {
        try {
            r.headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            val bytes = r.body.toByteArray()
            ex.sendResponseHeaders(r.status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) ex.responseBody.write(bytes)
        } finally {
            ex.close()
        }
    }
}
