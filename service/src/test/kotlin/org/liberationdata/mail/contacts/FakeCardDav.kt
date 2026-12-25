package org.liberationdata.mail.contacts

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * A small CardDAV server on this computer, standing in for iCloud's hosts or Zoho's: [http] sends what is meant for
 * `https://<host>/<path>` here, as `/<host>/<path>`. It knows PROPFIND and REPORT, and GET for the [photos] its cards
 * name, and fails the test's [other] for anything else. [answer] says what is asked first, for a test's own nonsense.
 */
class FakeCardDav(private val icloud: Boolean) : AutoCloseable {
    class Asked(val method: String, val host: String, val path: String, val depth: String?, val authorization: String?, val body: String)

    val asked = CopyOnWriteArrayList<Asked>()
    val user = "ada@example.org"
    @Volatile var password = "made-up-app-password"
    /** The cards: their place's last part, and their text. */
    val cards = java.util.concurrent.ConcurrentSkipListMap<String, String>()
    private val versions = HashMap<String, Int>()
    private val changes = ArrayList<String>()
    /** How it marks change: tokens (RFC 6578), or a ctag alone. */
    @Volatile var tokens = true
    /** Tokens before this one are no longer good. */
    @Volatile var forgottenBefore = 0
    /** Gives cards for address-data with lines chosen; false: an empty one, as a server that doesn't know them might. */
    @Volatile var lines = true
    /** Sync's answers hold this many at most, then say there is more. */
    @Volatile var page = Int.MAX_VALUE
    @Volatile var answer: ((Asked) -> Reply?)? = null
    /** Photos at the account's own host, by path: what a card's `PHOTO;VALUE=uri` may name. */
    val photos = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    class Reply(val status: Int, val body: String = "", val headers: Map<String, String> = emptyMap(), val delay: Long = 0)

    /** iCloud's: the account is on a host of its own, its address book called card. Zoho's: all on one, by the address. */
    private val first = if (icloud) "contacts.icloud.com" else "contacts.zoho.eu"
    val home = if (icloud) "p42-contacts.icloud.com" else first
    val principal = if (icloud) "/1234567/principal/" else "/carddav/ada%40example.org/"
    val homePath = if (icloud) "/1234567/carddavhome/" else "/carddav/ada%40example.org/default/"
    val book = homePath + if (icloud) "card/" else "contacts/"

    // Else each answer waits 40 ms for its headers to be acknowledged.
    init { System.setProperty("sun.net.httpserver.nodelay", "true") }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newVirtualThreadPerTaskExecutor()
        createContext("/") { ex -> ex.use(::handle) }
        start()
    }

    fun http(within: java.time.Duration = java.time.Duration.ofSeconds(10)) =
        DavHttp(within) { url -> URI.create("http://127.0.0.1:${server.address.port}/${url.host}${url.rawPath}") }

    override fun close() = server.stop(0)

    @Synchronized
    fun put(name: String, card: String) {
        cards[name] = card
        versions.merge(name, 1, Int::plus)
        changes += name
    }

    fun put(name: String, called: String, vararg emails: String) =
        put(name, "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:$called\r\n${emails.withIndex().joinToString("") { (i, e) -> "item$i.EMAIL;type=INTERNET:$e\r\n" }}END:VCARD\r\n")

    @Synchronized
    fun remove(name: String) {
        cards.remove(name)
        changes += name
    }

    private fun HttpExchange.use(block: (HttpExchange) -> Unit) = try { block(this) } finally { close() }

    private fun handle(ex: HttpExchange) {
        val (host, path) = ex.requestURI.rawPath.drop(1).let { it.substringBefore('/') to "/" + it.substringAfter('/', "") }
        val a = Asked(ex.requestMethod, host, path, ex.requestHeaders.getFirst("Depth"), ex.requestHeaders.getFirst("Authorization"), ex.requestBody.readAllBytes().decodeToString())
        asked += a
        val photo = photos[path]
        if (a.method == "GET" && answer?.invoke(a) == null && photo != null && host == home && a.authorization == "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())) {
            runCatching {
                ex.sendResponseHeaders(200, photo.size.toLong())
                ex.responseBody.write(photo)
            }
            return
        }
        val r = answer?.invoke(a) ?: if (a.method == "GET") Reply(404) else reply(a)
        if (r.delay > 0) Thread.sleep(r.delay)
        r.headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
        val bytes = r.body.toByteArray()
        runCatching {
            ex.sendResponseHeaders(r.status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            ex.responseBody.write(bytes)
        }
    }

    @Synchronized
    private fun reply(a: Asked): Reply {
        if (a.method != "PROPFIND" && a.method != "REPORT") return Reply(405)
        if (a.authorization != "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())) return Reply(401)
        return when {
            a.host == first && a.path == "/.well-known/carddav" ->
                // iCloud's answer there says nothing (Thunderbird's bug 1854779); Zoho's sends one on.
                if (icloud) multi("<D:response><D:href>/.well-known/carddav</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>") else Reply(301, headers = mapOf("Location" to "/carddav"))
            a.host == first && a.path == (if (icloud) "/" else "/carddav") -> multi(item(a.path, "<D:current-user-principal><D:href>$principal</D:href></D:current-user-principal>"))
            a.host == first && a.path == principal -> multi(item(principal, "<C:addressbook-home-set><D:href>${if (icloud) "https://$home:443" else ""}$homePath</D:href></C:addressbook-home-set>"))
            a.host != home -> Reply(404)
            a.path == homePath -> multi(
                item(homePath, "<D:resourcetype><D:collection/></D:resourcetype>") +
                    item(book, "<D:resourcetype><D:collection/><C:addressbook/></D:resourcetype>" + marks()),
            )
            a.path != book -> Reply(404)
            a.method == "PROPFIND" && a.depth == "0" -> multi(item(book, "<D:resourcetype><D:collection/><C:addressbook/></D:resourcetype>"))
            // Zoho's lists leave the address book itself out.
            a.method == "PROPFIND" -> multi((if (icloud) item(book, "<D:resourcetype><D:collection/></D:resourcetype>") else "") + cards.keys.joinToString("") { item(book + it, "<D:getetag>${etag(it)}</D:getetag><D:resourcetype/>") })
            "sync-collection" in a.body -> sync(a)
            else -> Regex("<D:href>([^<]*)</D:href>").findAll(a.body).map { it.groupValues[1].substringAfterLast('/') }.joinToString("") { name ->
                val card = cards[name]
                if (card == null) "<D:response><D:href>$book$name</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>"
                else item(book + name, "<D:getetag>${etag(name)}</D:getetag><C:address-data>${escaped(if (lines || "<C:prop" !in a.body) card else "")}</C:address-data>")
            }.let(::multi)
        }
    }

    private fun marks() = "<S:getctag>c${changes.size}</S:getctag>" + if (tokens) "<D:sync-token>t${changes.size}</D:sync-token>" else ""
    private fun etag(name: String) = "&quot;$name-${versions[name]}&quot;"

    private fun sync(a: Asked): Reply {
        if (!tokens) return Reply(400)
        val from = Regex("<D:sync-token>t(\\d+)</D:sync-token>").find(a.body)!!.groupValues[1].toInt()
        if (from < forgottenBefore) return Reply(403, "<D:error xmlns:D=\"DAV:\"><D:valid-sync-token/></D:error>")
        val to = minOf(changes.size.toLong(), from.toLong() + page).toInt()
        val some = changes.subList(from, to).distinct().joinToString("") { n ->
            if (n in cards) item(book + n, "<D:getetag>${etag(n)}</D:getetag>") else "<D:response><D:href>$book$n</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>"
        }
        val more = if (to < changes.size) "<D:response><D:href>$book</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response>" else ""
        return multi("$some$more<D:sync-token>t$to</D:sync-token>")
    }

    companion object {
        fun multi(inside: String) = Reply(207, """<?xml version="1.0" encoding="UTF-8"?><D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:carddav" xmlns:S="http://calendarserver.org/ns/">$inside</D:multistatus>""")
        fun item(href: String, props: String) =
            "<D:response><D:href>$href</D:href><D:propstat><D:prop>$props</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat><D:propstat><D:prop><D:displayname/></D:prop><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat></D:response>"
        private fun escaped(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace("\r", "&#13;")
    }
}
