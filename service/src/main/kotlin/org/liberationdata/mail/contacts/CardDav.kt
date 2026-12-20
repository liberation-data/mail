package org.liberationdata.mail.contacts

import org.liberationdata.mail.imap.ImapSettings
import org.liberationdata.mail.imap.Presets
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException

/*
 * An account's address books over CardDAV (RFC 6352), read and never written: iCloud's and Zoho's, with the address and
 * app password Mail signs in to their IMAP with. What each provider says, and what it doesn't, is in
 * docs/ARCHITECTURE.md, "People: who to write to".
 */

/**
 * Where a provider keeps its address books: what is asked first, in order, and the hosts the password may go to. A
 * server sends Mail on to others (iCloud: each account is on one of many), so each is checked against [allowed].
 */
class CardDavPlace internal constructor(val name: String, val starts: List<URI>, private val hosts: (String) -> Boolean) {
    /** Whether the password may go to [url]: HTTPS, its usual port, no user name in it, and a contacts host of this provider's. */
    fun allowed(url: URI): Boolean =
        url.scheme.equals("https", ignoreCase = true) && url.rawUserInfo == null && (url.port == -1 || url.port == 443) && url.host != null && hosts(url.host.lowercase())

    companion object {
        /** contacts.icloud.com, the account's own (p42-contacts.icloud.com), and the same in China. */
        private val ICLOUD = Regex("""^(p\d{1,4}-)?contacts\.icloud\.com(\.cn)?$""")
        /** Those Zoho's help lists, one for each of its data centres. */
        private val ZOHO = setOf(
            "contacts.zoho.com", "contacts.zoho.eu", "contacts.zoho.in", "contacts.zoho.com.au", "contacts.zoho.jp", "contacts.zoho.com.cn", "contacts.zohocloud.ca",
        )

        /** Null: an account whose address books Mail doesn't know how to find (Gmail's, another IMAP server's). */
        fun of(settings: ImapSettings?): CardDavPlace? = when (settings?.service) {
            // The root first: iCloud answers at the well-known address, but not with where to go on.
            Presets.ICLOUD -> CardDavPlace("iCloud", listOf("https://contacts.icloud.com/", "https://contacts.icloud.com/.well-known/carddav").map(URI::create), ICLOUD::matches)
            Presets.ZOHO -> "contacts.zoho.${settings.region ?: "com"}".takeIf { it in ZOHO }?.let { host ->
                CardDavPlace("Zoho", listOf("https://$host/carddav", "https://$host/.well-known/carddav").map(URI::create), ZOHO::contains)
            }
            else -> null
        }
    }
}

/**
 * Why address books couldn't be read. The message says no more than the kind: never an address, a URL (they hold user
 * ids), the server's own words or the password.
 */
open class CardDavException(val kind: Kind, message: String, /** How long the server asked to be left alone, if it did. */ val retryAfterMillis: Long? = null) : IOException(message) {
    enum class Kind {
        /** It turned the sign-in down: not asked again until that changes. */
        REFUSED,
        /** No answer: offline, perhaps. */
        UNREACHABLE,
        /** An answer Mail can't use. */
        TROUBLE,
    }
}

/** An answer that came and can't be read, whatever was asked: [tooLarge], or not the XML it should be. */
internal class BadAnswer(message: String, val tooLarge: Boolean = false) : CardDavException(Kind.TROUBLE, message)

/** An address book as last read: the server's marks for "nothing changed since", and its cards by their place in it. */
data class KeptBook(val ctag: String? = null, val token: String? = null, val cards: Map<String, KeptCard> = emptyMap())

/** A card as last read: the server's mark for its version, and what Mail takes from it (null: no person's, or not readable). */
data class KeptCard(val etag: String? = null, val card: Card? = null)

/** HTTP for [CardDav]. [route]: where a request really goes, for the tests' own server; it is asked only for what is allowed. */
class DavHttp(private val within: Duration = Duration.ofSeconds(60), private val route: (URI) -> URI = { it }) {
    /** The only two there are, and both only read: nothing here can change an address book. */
    enum class Method { PROPFIND, REPORT }

    class Answer(val status: Int, val location: String?, val retryAfter: String?, val body: ByteArray)

    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(15)).build()

    fun ask(method: Method, url: URI, depth: Int, authorization: String, body: String): Answer {
        val request = HttpRequest.newBuilder(route(url)).timeout(within)
            .header("Authorization", authorization).header("Depth", "$depth").header("Content-Type", "application/xml; charset=utf-8")
            .header("Accept", "application/xml, text/xml").header("User-Agent", "Liberation Mail")
            .method(method.name, HttpRequest.BodyPublishers.ofString(body)).build()
        val sent = client.sendAsync(request) { Capped(MOST_BYTES) }
        try {
            // The request's own timeout ends with the headers; this is for all of the answer.
            val r = sent.get(within.toMillis(), TimeUnit.MILLISECONDS)
            return Answer(r.statusCode(), r.headers().firstValue("Location").orElse(null), r.headers().firstValue("Retry-After").orElse(null), r.body())
        } catch (e: ExecutionException) {
            if (generateSequence(e.cause) { it.cause }.any { it is TooLarge }) throw BadAnswer("an answer too large", tooLarge = true)
            throw CardDavException(CardDavException.Kind.UNREACHABLE, "no answer (${e.cause?.javaClass?.simpleName})")
        } catch (_: TimeoutException) {
            throw CardDavException(CardDavException.Kind.UNREACHABLE, "no answer in time")
        } finally {
            sent.cancel(true)
        }
    }

    private class TooLarge : IOException()

    /** The whole body in memory, up to [most] bytes; past that the connection is dropped. */
    private class Capped(private val most: Int) : HttpResponse.BodySubscriber<ByteArray> {
        private val bytes = ByteArrayOutputStream()
        private val done = CompletableFuture<ByteArray>()
        private lateinit var from: Flow.Subscription
        override fun getBody(): CompletionStage<ByteArray> = done
        override fun onSubscribe(s: Flow.Subscription) {
            from = s
            s.request(Long.MAX_VALUE)
        }
        override fun onNext(item: List<ByteBuffer>) {
            if (done.isDone) return
            for (b in item) {
                if (bytes.size() + b.remaining() > most) {
                    from.cancel()
                    done.completeExceptionally(TooLarge())
                    return
                }
                val part = ByteArray(b.remaining()).also(b::get)
                bytes.write(part)
            }
        }
        override fun onError(t: Throwable) {
            done.completeExceptionally(t)
        }
        override fun onComplete() {
            done.complete(bytes.toByteArray())
        }
    }

    private companion object {
        /** The most an answer may hold: a list of iCloud's 50,000 cards, or [CardDav.BATCH] cards with their photos. */
        const val MOST_BYTES = 32 * 1024 * 1024
    }
}

/** An element of an answer: its name as `namespace local`, its text, and what is in it. */
internal class Element(val name: String) {
    val text = StringBuilder()
    val children = ArrayList<Element>()
    fun child(name: String) = children.firstOrNull { it.name == name }
    fun all(name: String) = children.filter { it.name == name }
}

/** XML from a server that isn't trusted: no DTD, so no entities of its own and nothing fetched; only so deep and so many. */
internal object DavXml {
    private const val DEEPEST = 32
    private const val MOST_ELEMENTS = 1_500_000
    /** Each element keeps its name with its namespace: none asked for is near this long. */
    private const val LONGEST_NAME = 200
    private val factory = XMLInputFactory.newDefaultFactory().apply {
        setProperty(XMLInputFactory.SUPPORT_DTD, false)
        setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        setXMLResolver { _, _, _, _ -> throw XMLStreamException("nothing is fetched") }
    }

    /** The `multistatus` in [bytes], each of its children given to [each] as it is read; throws [CardDavException] for anything else. */
    fun multistatus(bytes: ByteArray, each: (Element) -> Unit) {
        try {
            val r = synchronized(factory) { factory.createXMLStreamReader(bytes.inputStream()) }
            val open = ArrayList<Element>()
            var elements = 0
            var whole = false
            while (r.hasNext()) {
                when (r.next()) {
                    XMLStreamConstants.DTD, XMLStreamConstants.ENTITY_REFERENCE, XMLStreamConstants.ENTITY_DECLARATION -> throw nonsense()
                    XMLStreamConstants.START_ELEMENT -> {
                        val e = Element("${r.namespaceURI.orEmpty()} ${r.localName}")
                        if (open.isEmpty() && e.name != Dav.MULTISTATUS || e.name.length > LONGEST_NAME || open.size >= DEEPEST || ++elements > MOST_ELEMENTS) throw nonsense()
                        open += e
                    }
                    XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> open.lastOrNull()?.takeIf { open.size > 1 }?.text?.append(r.textCharacters, r.textStart, r.textLength)
                    XMLStreamConstants.END_ELEMENT -> {
                        val e = open.removeLast()
                        when (open.size) {
                            0 -> whole = true
                            1 -> each(e)
                            else -> open.last().children += e
                        }
                    }
                }
            }
            if (!whole) throw nonsense()
        } catch (_: XMLStreamException) {
            throw nonsense()
        }
    }

    fun nonsense(): CardDavException = BadAnswer("an answer that isn't what was asked for")
}

private object Dav {
    const val MULTISTATUS = "DAV: multistatus"
    const val RESPONSE = "DAV: response"
    const val HREF = "DAV: href"
    const val STATUS = "DAV: status"
    const val TOKEN = "DAV: sync-token"
    const val ETAG = "DAV: getetag"
    const val TYPE = "DAV: resourcetype"
    const val COLLECTION = "DAV: collection"
    const val PRINCIPAL = "DAV: current-user-principal"
    const val HOME = "urn:ietf:params:xml:ns:carddav addressbook-home-set"
    const val BOOK = "urn:ietf:params:xml:ns:carddav addressbook"
    const val DATA = "urn:ietf:params:xml:ns:carddav address-data"
    const val CTAG = "http://calendarserver.org/ns/ getctag"
    const val NS = """xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:carddav" xmlns:S="http://calendarserver.org/ns/""""
}

/**
 * One reading of an account's address books: [read] finds them (RFC 6764's way: who is signed in, then their address
 * books' home) and brings what was kept up to date. [place] says where the password may go; a redirect or an address
 * anywhere else is refused and nothing sent there. [stop] ends it between requests.
 */
class CardDav(private val place: CardDavPlace, user: String, password: String, private val http: DavHttp, private val stop: () -> Boolean = { false }, private val clock: () -> Long = System::currentTimeMillis) {
    private val authorization = "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())
    private val until = clock() + LONGEST.toMillis()
    /** Whole cards are asked for, as the server gives nothing for only the lines Mail reads. */
    private var whole = false
    /** Batches of cards read so far. */
    private var batches = 0

    /** A `response`: the resource, how it went, and the properties it has. */
    private class Item(val url: URI, val status: Int?, val props: Map<String, Element>)
    private class Answer(val url: URI, val items: List<Item>, val token: String?, /** The server left some out (507). */ val more: Boolean)

    /**
     * The address books as they are now, by place, from [kept]. [save] is given what is read so far, so a long first
     * reading cut off goes on where it was. Throws [CardDavException]; what was saved stands.
     */
    fun read(kept: Map<String, KeptBook>, save: (Map<String, KeptBook>) -> Unit): Map<String, KeptBook> {
        val books = books()
        val now = LinkedHashMap<String, KeptBook>()
        // Those gone from the server go; those still to read stay as they were meanwhile.
        for (b in books) now[key(b.url)] = kept[key(b.url)] ?: KeptBook()
        for (b in books) {
            val place = key(b.url)
            val before = now.getValue(place)
            val room = MOST_CARDS - now.filterKeys { it != place }.values.sumOf { it.cards.size }
            now[place] = book(b, before, room) { now[place] = it; save(LinkedHashMap(now)) }
            save(LinkedHashMap(now))
        }
        return now
    }

    /** Every address book in the account's home. */
    private fun books(): List<Item> {
        val home = home()
        val found = ask(DavHttp.Method.PROPFIND, home, 1, """<D:propfind ${Dav.NS}><D:prop><D:resourcetype/><S:getctag/><D:sync-token/></D:prop></D:propfind>""", signingIn = true)
            .items.filter { it.props[Dav.TYPE]?.child(Dav.BOOK) != null }.distinctBy { key(it.url) }.take(MOST_BOOKS)
        // Every account has one, so this is no reason to forget the people kept.
        if (found.isEmpty()) throw trouble("no address book")
        return found
    }

    private fun home(): URI {
        var last = trouble("no address books' home")
        for (start in place.starts) {
            try {
                val here = whoAt(start)
                here.first?.let { return it }
                here.second?.let { principal -> whoAt(principal).first?.let { return it } }
            } catch (e: CardDavException) {
                // A server that can't be reached, or turns the sign-in down, isn't asked the next way.
                if (e.kind != CardDavException.Kind.TROUBLE || e.retryAfterMillis != null) throw e
                last = e
            }
        }
        throw last
    }

    /** What [url] says of who is signed in: their address books' home, and their own place, where that is said. */
    private fun whoAt(url: URI): Pair<URI?, URI?> {
        val a = ask(DavHttp.Method.PROPFIND, url, 0, """<D:propfind ${Dav.NS}><D:prop><D:current-user-principal/><C:addressbook-home-set/></D:prop></D:propfind>""", signingIn = true)
        fun at(name: String) = a.items.firstNotNullOfOrNull { it.props[name]?.child(Dav.HREF) }?.let { resolve(a.url, it.text.toString()) }
        return at(Dav.HOME) to at(Dav.PRINCIPAL)
    }

    private fun book(b: Item, before: KeptBook, room: Int, save: (KeptBook) -> Unit): KeptBook {
        val ctag = mark(b.props[Dav.CTAG])
        val token = mark(b.props[Dav.TOKEN])
        if (token != null && token == before.token || token == null && ctag != null && ctag == before.ctag) return before
        if (before.token != null) {
            try {
                return since(b.url, before, room, save).copy(ctag = ctag)
            } catch (e: CardDavException) {
                // The token is no longer good (RFC 6578), or the server doesn't do this after all: everything is listed instead.
                if (e.kind != CardDavException.Kind.TROUBLE || e.retryAfterMillis != null) throw e
            }
        }
        val listed = ask(DavHttp.Method.PROPFIND, b.url, 1, """<D:propfind ${Dav.NS}><D:prop><D:getetag/><D:resourcetype/></D:prop></D:propfind>""").items
        val cards = listed.filter { inside(it, b.url) }.take(room)
        // The book itself is to be among them, but Zoho's lists hold only its cards (seen on a real account). With neither,
        // it is asked for alone: an answer that says nothing isn't taken for an empty book.
        if (cards.isEmpty() && listed.none { key(it.url) == key(b.url) } && !isBook(b.url)) throw trouble("a list without its address book")
        val there = cards.mapTo(HashSet()) { key(it.url) }
        val changed = cards.filter { c -> before.cards[key(c.url)].let { it == null || it.etag == null || it.etag != etag(c) } }
        // The marks from before the list was made: a change meanwhile is seen next time.
        return fetched(b.url, KeptBook(cards = before.cards.filterKeys { it in there }), changed, save).copy(ctag = ctag, token = token)
    }

    private fun isBook(url: URI): Boolean =
        ask(DavHttp.Method.PROPFIND, url, 0, """<D:propfind ${Dav.NS}><D:prop><D:resourcetype/></D:prop></D:propfind>""").items.any { key(it.url) == key(url) && it.props[Dav.TYPE]?.child(Dav.BOOK) != null }

    /** What changed since [before]'s token (RFC 6578), page after page. */
    private fun since(url: URI, before: KeptBook, room: Int, save: (KeptBook) -> Unit): KeptBook {
        var now = before
        repeat(MOST_PAGES) {
            val asked = now.token!!
            val a = ask(DavHttp.Method.REPORT, url, 0, """<D:sync-collection ${Dav.NS}><D:sync-token>${escaped(asked)}</D:sync-token><D:sync-level>1</D:sync-level><D:prop><D:getetag/></D:prop></D:sync-collection>""")
            val next = a.token ?: throw trouble("no sync token")
            val gone = a.items.filter { it.status == 404 }.mapTo(HashSet()) { key(it.url) }
            val changed = a.items.filter { inside(it, url) && it.status != 404 && now.cards[key(it.url)].let { k -> k?.etag == null || k.etag != etag(it) } }
            val left = now.copy(cards = now.cards.filterKeys { it !in gone })
            val new = changed.filter { key(it.url) !in left.cards }.take(maxOf(0, room - left.cards.size)).mapTo(HashSet()) { key(it.url) }
            now = fetched(url, left, changed.filter { key(it.url) in left.cards || key(it.url) in new }, save).copy(token = next)
            if (!a.more) return now
            if (next == asked) throw trouble("the same sync token again")
            save(now)
        }
        throw trouble("too many changes")
    }

    private fun inside(i: Item, book: URI) = key(i.url).let { it.startsWith(key(book)) && it != key(book) && it.length <= LONGEST_MARK } && i.props[Dav.TYPE]?.child(Dav.COLLECTION) == null
    private fun etag(i: Item) = mark(i.props[Dav.ETAG])
    /** One of the server's marks; one too long to keep is as none, and what it marks is read each time. */
    private fun mark(e: Element?): String? = e?.text?.trim()?.toString()?.takeIf { it.length in 1..LONGEST_MARK }

    /** [from], with the cards [of] read, a batch at a time, each batch saved. */
    private fun fetched(book: URI, from: KeptBook, of: List<Item>, save: (KeptBook) -> Unit): KeptBook {
        val cards = LinkedHashMap(from.cards)
        for (batch in of.chunked(BATCH)) {
            for ((i, kept) in readable(book, batch)) if (kept == null) cards.remove(key(i.url)) else cards[key(i.url)] = kept
            save(from.copy(cards = LinkedHashMap(cards)))
        }
        return from.copy(cards = cards)
    }

    /**
     * [batch], in halves when its answer can't be read, down to the card that makes it so (a vast one, or one whose text
     * breaks the XML around it), which is left out until it changes. Throws when none of several can be read: that is the
     * server's doing, not a card's.
     */
    private fun readable(book: URI, of: List<Item>): List<Pair<Item, KeptCard?>> = try {
        batch(book, of).also { batches++ }
    } catch (e: BadAnswer) {
        val before = batches
        if (of.size == 1) listOf(of.single() to KeptCard(etag(of.single())))
        else of.chunked((of.size + 1) / 2).flatMap { readable(book, it) }.also { if (batches == before) throw e }
    }

    private fun batch(book: URI, of: List<Item>): List<Pair<Item, KeptCard?>> {
        val some = { found: List<Pair<Item, KeptCard?>> -> found.any { it.second?.card?.emails?.isNotEmpty() == true } }
        if (!whole) {
            val asked = try {
                cards(book, of, LINES)
            } catch (e: CardDavException) {
                if (e.kind != CardDavException.Kind.TROUBLE || e.retryAfterMillis != null || (e as? BadAnswer)?.tooLarge == true) throw e
                null
            }
            if (asked != null && some(asked)) return asked
        }
        // A server may not know how to give some of a card's lines (RFC 6352 §10.4 has them all): asked for whole, then,
        // from here on if that is what it takes.
        return cards(book, of, "<C:address-data/>").also { if (some(it)) whole = true }
    }

    private fun cards(book: URI, of: List<Item>, data: String): List<Pair<Item, KeptCard?>> {
        val hrefs = of.joinToString("") { "<D:href>${escaped(it.url.rawPath)}</D:href>" }
        val found = ask(DavHttp.Method.REPORT, book, 0, """<C:addressbook-multiget ${Dav.NS}><D:prop><D:getetag/>$data</D:prop>$hrefs</C:addressbook-multiget>""").items.associateBy { key(it.url) }
        return of.mapNotNull { i ->
            val got = found[key(i.url)] ?: return@mapNotNull null
            val text = got.props[Dav.DATA]?.text
            when {
                got.status == 404 -> i to null
                text != null -> i to KeptCard(etag(got) ?: etag(i), VCards.parse(text.toString()))
                // Refused for this one alone: looked at again when it changes.
                else -> i to KeptCard(etag(i), null)
            }
        }
    }

    private fun ask(method: DavHttp.Method, url: URI, depth: Int, body: String, signingIn: Boolean = false): Answer {
        var at = url
        repeat(MOST_REDIRECTS + 1) {
            if (stop()) throw InterruptedException()
            if (clock() > until) throw trouble("taking too long")
            if (!place.allowed(at)) throw trouble("a host that isn't the provider's")
            val a = http.ask(method, at, depth, authorization, """<?xml version="1.0" encoding="utf-8"?>$body""")
            when (a.status) {
                207 -> return answer(at, a.body)
                301, 302, 303, 307, 308 -> at = resolve(at, a.location ?: throw trouble("a redirect to nowhere"))
                401 -> throw CardDavException(CardDavException.Kind.REFUSED, "HTTP 401")
                // Finding the way in, this is an answer to who asks; later, to what is asked (a token no longer good).
                403 -> throw CardDavException(if (signingIn) CardDavException.Kind.REFUSED else CardDavException.Kind.TROUBLE, "HTTP 403")
                429, 503 -> throw CardDavException(CardDavException.Kind.TROUBLE, "HTTP ${a.status}", retryAfter(a.retryAfter?.trim().orEmpty()))
                else -> throw trouble("HTTP ${a.status}")
            }
        }
        throw trouble("too many redirects")
    }

    /** In millis, at most a day: seconds, or a date (RFC 9110 §10.2.3); 0: neither. */
    private fun retryAfter(said: String): Long =
        (said.toLongOrNull()?.coerceIn(0, 86_400)?.times(1000) ?: runCatching { Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(said)).toEpochMilli() - clock() }.getOrDefault(0)).coerceIn(0, 86_400_000)

    private fun answer(url: URI, body: ByteArray): Answer {
        val items = ArrayList<Item>()
        var token: String? = null
        var more = false
        DavXml.multistatus(body) { e ->
            if (e.name == Dav.TOKEN) token = mark(e)
            if (e.name != Dav.RESPONSE) return@multistatus
            val status = e.child(Dav.STATUS)?.let(::status)
            val props = HashMap<String, Element>()
            for (p in e.all("DAV: propstat")) if (p.child(Dav.STATUS)?.let(::status).let { it == null || it in 200..299 }) p.child("DAV: prop")?.children?.forEach { props[it.name] = it }
            // Sync says a page ended early on the address book itself, with 507.
            if (status == 507) more = true
            else for (h in e.all(Dav.HREF)) runCatching { resolve(url, h.text.toString()) }.getOrNull()?.let {
                if (items.size >= MOST_ITEMS) throw DavXml.nonsense()
                items += Item(it, status, props)
            }
        }
        return Answer(url, items, token, more)
    }

    private fun status(e: Element): Int? = Regex("""^\s*HTTP/\S+\s+(\d{3})""").find(e.text)?.groupValues?.get(1)?.toInt()

    private fun resolve(from: URI, href: String): URI = try {
        from.resolve(href.trim())
    } catch (_: IllegalArgumentException) {
        throw trouble("an address that isn't one")
    }

    companion object {
        /** Cards asked for at once: with a photo in each (iCloud's most: 256 KB a card), they fit an answer. */
        const val BATCH = 50
        /** iCloud's own most. */
        const val MOST_CARDS = 50_000
        /** Places in one answer: every card there can be, and as many gone. */
        private const val MOST_ITEMS = 2 * MOST_CARDS
        /** A place, an etag, a ctag or a token: each is kept. */
        private const val LONGEST_MARK = 2_000
        private const val MOST_BOOKS = 20
        private const val MOST_REDIRECTS = 5
        private const val MOST_PAGES = 1_000
        private val LONGEST = Duration.ofMinutes(30)
        private val LINES = listOf("VERSION", "KIND", "X-ADDRESSBOOKSERVER-KIND", "FN", "N", "NICKNAME", "ORG", "EMAIL").joinToString("", "<C:address-data>", "</C:address-data>") { """<C:prop name="$it"/>""" }

        private fun trouble(what: String) = CardDavException(CardDavException.Kind.TROUBLE, what)
        /** A place on the server, however it was written: one server writes `%40` where another, or itself next time, writes `@`. */
        private fun key(url: URI): String = (url.path ?: "/").ifEmpty { "/" }
        private fun escaped(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
