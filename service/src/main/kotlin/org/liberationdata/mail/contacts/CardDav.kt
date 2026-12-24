package org.liberationdata.mail.contacts

import org.liberationdata.mail.imap.ImapSettings
import org.liberationdata.mail.imap.Presets
import org.liberationdata.mail.store.Thumbnailer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration
import java.util.Base64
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
        /** One for each of Zoho Mail's data centres. */
        private val ZOHO = Presets.ZOHO_REGIONS.mapValues { (_, domain) -> "contacts.$domain" }

        /** Null: an account whose address books Mail doesn't know how to find (Gmail's, another IMAP server's). */
        fun of(settings: ImapSettings?): CardDavPlace? = when (settings?.service) {
            // The root first: iCloud answers at the well-known address, but not with where to go on.
            Presets.ICLOUD -> CardDavPlace("iCloud", listOf("https://contacts.icloud.com/", "https://contacts.icloud.com/.well-known/carddav").map(URI::create), ICLOUD::matches)
            Presets.ZOHO -> ZOHO[settings.region ?: "com"]?.let { host ->
                CardDavPlace("Zoho", listOf("https://$host/carddav", "https://$host/.well-known/carddav").map(URI::create), ZOHO::containsValue)
            }
            else -> null
        }
    }
}

/** There is nothing at the place asked. */
internal class NotThere(status: Int) : ContactsException(Kind.TROUBLE, "HTTP $status")

/** HTTP for [CardDav]. [route]: where a request really goes, for the tests' own server; it is asked only for what is allowed. */
class DavHttp(private val within: Duration = Duration.ofSeconds(60), private val route: (URI) -> URI = { it }) {
    /** The only two there are, and both only read: nothing here can change an address book. A photo's GET ([photo]) is the one other request. */
    enum class Method { PROPFIND, REPORT }

    class Answer(val status: Int, val location: String?, val retryAfter: String?, val body: ByteArray)

    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(15)).build()

    fun ask(method: Method, url: URI, depth: Int, authorization: String, body: String): Answer {
        val request = HttpRequest.newBuilder(route(url)).timeout(within)
            .header("Authorization", authorization).header("Depth", "$depth").header("Content-Type", "application/xml; charset=utf-8")
            .header("Accept", "application/xml, text/xml").header("User-Agent", "Liberation Mail")
            .method(method.name, HttpRequest.BodyPublishers.ofString(body)).build()
        return Bounded.ask(client, request, within) { Answer(it.statusCode(), it.headers().firstValue("Location").orElse(null), it.headers().firstValue("Retry-After").orElse(null), it.body()) }
    }

    /** A photo a card says is at [url], on the account's own server: [Thumbnailer.PHOTO_BYTES] at most, else [BadAnswer]. */
    fun photo(url: URI, authorization: String): Answer {
        val request = HttpRequest.newBuilder(route(url)).timeout(within)
            .header("Authorization", authorization).header("Accept", "image/*").header("User-Agent", "Liberation Mail").GET().build()
        return Bounded.ask(client, request, within, most = Thumbnailer.PHOTO_BYTES) { Answer(it.statusCode(), it.headers().firstValue("Location").orElse(null), it.headers().firstValue("Retry-After").orElse(null), it.body()) }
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

    /** The `multistatus` in [bytes], each of its children given to [each] as it is read; throws [ContactsException] for anything else. */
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

    fun nonsense(): ContactsException = BadAnswer()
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

/** An account's address books over CardDAV, for [AddressBooks]. [password] is asked at each reading; null: none now. */
class CardDavContacts(private val place: CardDavPlace, private val user: String, private val password: () -> String?, private val http: DavHttp) : AccountContacts {
    override val name get() = place.name

    override fun read(kept: Map<String, KeptBook>, stop: () -> Boolean, save: (Map<String, KeptBook>) -> Unit, photos: PhotoKeeper): Map<String, KeptBook> =
        password()?.let { CardDav(place, user, it, http, stop, photos = photos).read(kept, save) } ?: kept
}

/**
 * One reading of an account's address books: [read] finds them (RFC 6764's way: who is signed in, then their address
 * books' home) and brings what was kept up to date. [place] says where the password may go; a redirect or an address
 * anywhere else is refused and nothing sent there. [stop] ends it between requests. Each card's photo goes to [photos]
 * ([withPhoto]): one in the card itself, or one fetched from the address book's own server.
 */
class CardDav(
    private val place: CardDavPlace,
    user: String,
    password: String,
    private val http: DavHttp,
    private val stop: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val photos: PhotoKeeper = PhotoKeeper.NONE,
) {
    private val authorization = "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())
    private val until = clock() + LONGEST.toMillis()
    /** Whole cards are asked for, as the server gives nothing for only the lines Mail reads. */
    private var whole = false
    /** Batches of cards read so far, and those whose answer couldn't be. */
    private var batches = 0
    private var bad = 0
    /** Requests made so far. */
    private var asked = 0
    /** Photos that may still be fetched in this reading ([MOST_PHOTOS]): the rest are fetched at the next ([KeptCard.photoLater]). */
    private var photosLeft = MOST_PHOTOS
    /** The cards whose photos were tried in this reading: not again in it ([photosAgain]). */
    private val photosTried = HashSet<String>()

    /** A `response`: the resource, how it went, and the properties it has. */
    private class Item(val url: URI, val status: Int?, val props: Map<String, Element>)
    /**
     * What was said of a card asked for. [given]: false when it wasn't given, so what was kept of it stands. Its [card]:
     * null when it is no more. [photo]: the photo it gives, not yet kept ([withPhoto]).
     */
    private class Got(val item: Item, val card: KeptCard?, val given: Boolean = true, val photo: CardPhoto? = null)
    /** [missing]: not every card asked for was given, so it isn't yet the address book its marks stand for. */
    private class Fetched(val book: KeptBook, val missing: Boolean)
    private class Answer(val url: URI, val items: List<Item>, val token: String?, /** The server left some out (507). */ val more: Boolean)

    /**
     * The address books as they are now, by place, from [kept]. [save] is given what is read so far, so a long first
     * reading cut off goes on where it was. Throws [ContactsException]; what was saved stands.
     */
    fun read(kept: Map<String, KeptBook>, save: (Map<String, KeptBook>) -> Unit): Map<String, KeptBook> {
        val home = home()
        val books = books(home)
        val now = LinkedHashMap<String, KeptBook>()
        // Those still to read stay as they were meanwhile.
        for (b in books) now[key(b.url)] = kept[key(b.url)] ?: KeptBook()
        // Those gone from the server go: not for being left out of one answer, but once asked for themselves.
        for ((place, book) in kept) if (place !in now && now.size < MOST_BOOKS) try {
            bookAt(at(home, place) ?: continue)?.let {
                now[place] = book
                books += it
            }
        } catch (_: NotThere) {
        } catch (e: ContactsException) {
            if (e.kind != ContactsException.Kind.TROUBLE || e.retryAfterMillis != null) throw e
            now[place] = book
        }
        for (b in books) {
            val place = key(b.url)
            val before = now.getValue(place)
            val room = MOST_CARDS - now.filterKeys { it != place }.values.sumOf { it.cards.size }
            now[place] = book(b, before, room) { now[place] = it; save(LinkedHashMap(now)) }
            save(LinkedHashMap(now))
        }
        return now
    }

    /** Every address book in the account's [home]. */
    private fun books(home: URI): MutableList<Item> {
        val found = ask(DavHttp.Method.PROPFIND, home, 1, ABOUT_BOOK, signingIn = true)
            .items.filter { it.props[Dav.TYPE]?.child(Dav.BOOK) != null }.distinctBy { key(it.url) }.take(MOST_BOOKS).toMutableList()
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
            } catch (e: ContactsException) {
                // A server that can't be reached, or turns the sign-in down, isn't asked the next way.
                if (e.kind != ContactsException.Kind.TROUBLE || e.retryAfterMillis != null) throw e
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

    private fun book(b: Item, kept: KeptBook, room: Int, save: (KeptBook) -> Unit): KeptBook {
        // Kept from before photos were asked for: every card is read again, once, and who was read stays meanwhile.
        val before = if (kept.asked >= ASKED) kept else kept.copy(ctag = null, token = null, cards = kept.cards.mapValues { it.value.copy(etag = null) }, asked = ASKED)
        return photosAgain(b.url, changes(b, before, room, save), save)
    }

    /**
     * The cards whose photos couldn't be had last time ([KeptCard.photoLater]) read again, as many as may be fetched now:
     * they haven't changed, so nothing else would read them. One that can't be read now waits for the next reading.
     */
    private fun photosAgain(url: URI, book: KeptBook, save: (KeptBook) -> Unit): KeptBook {
        val later = book.cards.filter { (place, card) -> card.photoLater && place !in photosTried }.keys.take(maxOf(0, photosLeft)).mapNotNull { p -> at(url, p)?.let { Item(it, null, emptyMap()) } }
        if (later.isEmpty()) return book
        return try {
            fetched(url, book, later, save).book
        } catch (e: ContactsException) {
            if (e.kind != ContactsException.Kind.TROUBLE || e.retryAfterMillis != null) throw e
            book
        }
    }

    /** [before], with what changed on the server since it was read. */
    private fun changes(b: Item, before: KeptBook, room: Int, save: (KeptBook) -> Unit): KeptBook {
        val ctag = mark(b.props[Dav.CTAG])
        val token = mark(b.props[Dav.TOKEN])
        if (token != null && token == before.token || token == null && ctag != null && ctag == before.ctag) return before
        if (before.token != null) {
            try {
                return since(b.url, before, room, save).copy(ctag = ctag)
            } catch (e: ContactsException) {
                // The token is no longer good (RFC 6578), or the server doesn't do this after all: everything is listed
                // instead, now, or next time when it isn't answering; never asked the same way again and again.
                save(before.copy(ctag = null, token = null))
                if (e.kind == ContactsException.Kind.UNREACHABLE || e.retryAfterMillis != null) throw e
            }
        }
        val list = ask(DavHttp.Method.PROPFIND, b.url, 1, """<D:propfind ${Dav.NS}><D:prop><D:getetag/><D:resourcetype/></D:prop></D:propfind>""")
        val listed = list.items.filter { inside(it, b.url) }
        // The book itself is to be among them, but Zoho's lists hold only its cards (seen on a real account). With nothing
        // at all, it is asked for alone: an answer that says nothing isn't taken for an empty book, nor another's cards.
        if (listed.isEmpty() && list.items.none { key(it.url) == key(b.url) && (it.status == null || it.status in 200..299) } && (list.items.isNotEmpty() || bookAt(b.url) == null)) throw trouble("a list without its address book")
        val cards = listed.take(room)
        val changed = cards.filter { c -> before.cards[key(c.url)].let { it == null || it.etag == null || it.etag != etag(c) } }
        val places = listed.mapTo(HashSet()) { key(it.url) }
        // Cards kept and not listed are gone, or the list was cut short: they are asked for, to know which.
        val unlisted = before.cards.keys.filter { it !in places }.mapNotNull { p -> at(b.url, p)?.let { Item(it, null, emptyMap()) } }
        val there = (cards + unlisted).mapTo(HashSet()) { key(it.url) }
        val read = fetched(b.url, KeptBook(cards = before.cards.filterKeys { it in there }, asked = before.asked), changed, save)
        val all = fetched(b.url, read.book, unlisted, save, listed = false)
        if (read.missing && all.book.cards.values.none { it.etag != null || it.card != null }) throw trouble("none of its cards")
        // The marks from before the list was made: a change meanwhile is seen next time. Not all there: none, so it is listed
        // again then, and sync that failed isn't asked again.
        return if (list.more || read.missing || all.missing) all.book else all.book.copy(ctag = ctag, token = token)
    }

    /** The address book at [url], with its marks; null: something else is there. */
    private fun bookAt(url: URI): Item? = ask(DavHttp.Method.PROPFIND, url, 0, ABOUT_BOOK).items.firstOrNull { key(it.url) == key(url) && it.props[Dav.TYPE]?.child(Dav.BOOK) != null }

    /**
     * What changed since [before]'s token (RFC 6578), page after page; nothing, where the answer holds no cards and the
     * same token (seen at both providers). Throws for an answer that can't be the changes there were: no cards at all,
     * though its token is another; a card as it was (everyone, then, and not who went); one it doesn't give.
     */
    private fun since(url: URI, before: KeptBook, room: Int, save: (KeptBook) -> Unit): KeptBook {
        var now = before
        var any = false
        repeat(MOST_PAGES) {
            val asked = now.token!!
            val a = ask(DavHttp.Method.REPORT, url, 0, """<D:sync-collection ${Dav.NS}><D:sync-token>${escaped(asked)}</D:sync-token><D:sync-level>1</D:sync-level><D:prop><D:getetag/></D:prop></D:sync-collection>""")
            val next = a.token ?: throw trouble("no sync token")
            val (went, here) = a.items.filter { inside(it, url) }.partition { it.status == 404 }
            if (here.any { i -> etag(i).let { it != null && it == before.cards[key(i.url)]?.etag } }) throw trouble("a change that isn't one")
            any = any || went.isNotEmpty() || here.isNotEmpty()
            val gone = went.mapTo(HashSet()) { key(it.url) }
            val changed = here.filter { now.cards[key(it.url)].let { k -> k?.etag == null || k.etag != etag(it) } }
            val left = now.copy(cards = now.cards.filterKeys { it !in gone })
            val new = changed.filter { key(it.url) !in left.cards }.take(maxOf(0, room - left.cards.size)).mapTo(HashSet()) { key(it.url) }
            val read = fetched(url, left, changed.filter { key(it.url) in left.cards || key(it.url) in new }, save)
            if (read.missing) throw trouble("a changed card it didn't give")
            now = read.book.copy(token = next)
            if (!a.more) return if (any || next == asked) now else throw trouble("no changes")
            if (next == asked) throw trouble("the same sync token again")
            save(now)
        }
        throw trouble("too many changes")
    }

    private fun inside(i: Item, book: URI) = key(i.url).let { it.startsWith(key(book)) && it != key(book) && it.length <= LONGEST_MARK } && i.props[Dav.TYPE]?.child(Dav.COLLECTION) == null
    private fun etag(i: Item) = mark(i.props[Dav.ETAG])
    /** One of the server's marks; one too long to keep is as none, and what it marks is read each time. */
    private fun mark(e: Element?): String? = e?.text?.trim()?.toString()?.takeIf { it.length in 1..LONGEST_MARK }

    /** [from], with the cards [of] read, a batch at a time, each batch saved. [listed]: false for those the server's list left out: gone, when it has nothing to say of them here either. */
    private fun fetched(book: URI, from: KeptBook, of: List<Item>, save: (KeptBook) -> Unit, listed: Boolean = true): Fetched {
        val cards = LinkedHashMap(from.cards)
        var missing = false
        for (batch in of.chunked(BATCH)) {
            val before = batches
            val all = try {
                readable(book, batch)
            } catch (e: ContactsException) {
                // Asking for what is gone may be an error to a server: it holds up none of the rest.
                if (listed || e.kind != ContactsException.Kind.TROUBLE || e.retryAfterMillis != null) throw e
                if (e is NotThere) emptyList() else batch.map { Got(it, KeptCard(), given = false) }
            }
            // None of several: that is the server's doing, not a card's.
            if (listed && batches == before && batch.size > 1) throw DavXml.nonsense()
            val said = HashSet<String>()
            for (got in all) {
                val place = key(got.item.url)
                said += place
                if (got.card == null) cards.remove(place)
                else {
                    cards[place] = if (got.given) got.card else got.card.copy(card = cards[place]?.card)
                    if (!listed || !got.given && got.card.etag == null) missing = true
                }
            }
            for (i in batch) if (key(i.url) !in said) if (listed) missing = true else cards.remove(key(i.url))
            save(from.copy(cards = LinkedHashMap(cards)))
        }
        return Fetched(from.copy(cards = cards), missing)
    }

    /**
     * [batch], in halves when its answer can't be read, down to the card that makes it so (a vast one, or one whose text
     * breaks the XML around it), which stays as it was until it changes. So often and no more: at worst a batch takes
     * twice as many answers as it has cards, so one always gets through.
     */
    private fun readable(book: URI, of: List<Item>): List<Got> = try {
        batch(book, of).also { batches++ }
    } catch (e: BadAnswer) {
        if (++bad > MOST_BAD) throw trouble("too many answers that can't be read")
        if (of.size == 1) listOf(Got(of.single(), KeptCard(etag(of.single())), given = false))
        else of.chunked((of.size + 1) / 2).flatMap { readable(book, it) }
    }

    private fun batch(book: URI, of: List<Item>): List<Got> {
        val some = { found: List<Got> -> found.any { it.card?.card?.emails?.isNotEmpty() == true } }
        if (!whole) {
            val asked = try {
                cards(book, of, LINES)
            } catch (e: ContactsException) {
                if (e.kind != ContactsException.Kind.TROUBLE || e.retryAfterMillis != null || (e as? BadAnswer)?.tooLarge == true) throw e
                null
            }
            if (asked != null && (some(asked) || asked.size == of.size && asked.all { it.card == null })) return asked.map(::withPhoto)
        }
        // A server may not know how to give some of a card's lines (RFC 6352 §10.4 has them all): asked for whole, then,
        // from here on if that is what it takes.
        return cards(book, of, "<C:address-data/>").also { if (some(it)) whole = true }.map(::withPhoto)
    }

    /**
     * [got] with its photo kept ([photos]): one in the card as it is, one elsewhere fetched only from the very server the
     * card is on, with the account's password, as the card itself was (a photo anywhere else is passed over: nothing is
     * fetched from a place a card names). One that can't be had now is tried again at the next reading.
     */
    private fun withPhoto(got: Got): Got {
        val kept = got.card ?: return got
        val card = kept.card ?: return got
        val photo = got.photo ?: return got
        photosTried += key(got.item.url)
        val kind = when (photo) {
            is CardPhoto.Inline -> photos.keep(photo.bytes)
            is CardPhoto.At -> fetchPhoto(got.item.url, photo.uri)
        }
        return when (kind) {
            is PhotoKept.As -> Got(got.item, kept.copy(card = card.copy(photo = kind.hash)), got.given)
            PhotoKept.None -> got
            PhotoKept.Later -> Got(got.item, kept.copy(photoLater = true), got.given)
        }
    }

    /** The photo a card on [card] says is at [uri]: only from that server. */
    private fun fetchPhoto(card: URI, uri: String): PhotoKept {
        var at = runCatching { card.resolve(uri.trim()) }.getOrNull() ?: return PhotoKept.None
        val own = card.host?.lowercase() ?: return PhotoKept.None
        repeat(MOST_REDIRECTS + 1) {
            if (stop()) throw InterruptedException()
            if (!place.allowed(at) || at.host.lowercase() != own) return PhotoKept.None
            if (photosLeft <= 0 || clock() > until) return PhotoKept.Later
            photosLeft--
            val a = try {
                http.photo(at, authorization)
            } catch (e: BadAnswer) {
                return if (e.tooLarge) PhotoKept.None else PhotoKept.Later
            } catch (_: ContactsException) {
                return PhotoKept.Later
            }
            // Told to wait: none more in this reading, as each would be told the same.
            if (a.status == 429 || a.retryAfter != null) photosLeft = 0
            when (a.status) {
                200 -> return photos.keep(a.body)
                301, 302, 303, 307, 308 -> at = runCatching { resolve(at, a.location ?: return PhotoKept.None) }.getOrNull() ?: return PhotoKept.None
                // The server's own trouble, or asked to wait: next time.
                408, 429, in 500..599 -> return PhotoKept.Later
                // Not there, or not for Mail: no photo, until the card changes.
                else -> return PhotoKept.None
            }
        }
        return PhotoKept.None
    }

    /** What the server says of each of [of]; those it says nothing of aren't among them. */
    private fun cards(book: URI, of: List<Item>, data: String): List<Got> {
        val hrefs = of.joinToString("") { "<D:href>${escaped(it.url.rawPath)}</D:href>" }
        val found = ask(DavHttp.Method.REPORT, book, 0, """<C:addressbook-multiget ${Dav.NS}><D:prop><D:getetag/>$data</D:prop>$hrefs</C:addressbook-multiget>""").items.associateBy { key(it.url) }
        return of.mapNotNull { i ->
            val got = found[key(i.url)] ?: return@mapNotNull null
            val text = got.props[Dav.DATA]?.text
            val read = text?.let { VCards.withPhoto(it.toString()) }
            val card = read?.first
            when {
                got.status == 404 -> Got(i, null)
                // Whole, but no person's: a group.
                card != null || text != null && text.contains("END:VCARD", ignoreCase = true) -> Got(i, KeptCard(etag(got) ?: etag(i), card), photo = read?.second)
                got.status == null && got.props.isEmpty() -> null
                // Refused for this one alone, or cut off: looked at again when it changes; a server's own failure, next time.
                else -> Got(i, KeptCard(etag(i).takeIf { got.status == null || got.status < 500 }), given = false)
            }
        }
    }

    private fun ask(method: DavHttp.Method, url: URI, depth: Int, body: String, signingIn: Boolean = false): Answer {
        var at = url
        repeat(MOST_REDIRECTS + 1) {
            if (stop()) throw InterruptedException()
            if (clock() > until) throw trouble("taking too long")
            if (!place.allowed(at)) throw trouble("a host that isn't the provider's")
            if (++asked > MOST_ASKED) throw trouble("too many questions")
            val a = http.ask(method, at, depth, authorization, """<?xml version="1.0" encoding="utf-8"?>$body""")
            when (a.status) {
                207 -> return answer(at, a.body)
                301, 302, 303, 307, 308 -> at = resolve(at, a.location ?: throw trouble("a redirect to nowhere"))
                401 -> throw ContactsException(ContactsException.Kind.REFUSED, "HTTP 401")
                // Finding the way in, this is an answer to who asks; later, to what is asked (a token no longer good).
                403 -> throw ContactsException(if (signingIn) ContactsException.Kind.REFUSED else ContactsException.Kind.TROUBLE, "HTTP 403")
                404, 410 -> throw NotThere(a.status)
                429, 503 -> throw ContactsException(ContactsException.Kind.TROUBLE, "HTTP ${a.status}", retryAfter(a.retryAfter, clock()))
                else -> throw trouble("HTTP ${a.status}")
            }
        }
        throw trouble("too many redirects")
    }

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
        /** What is asked for a card's lines now: its photo too (#481). An address book kept from before is read again once. */
        const val ASKED = 1
        /** Photos fetched in one reading, apart from the cards: the rest wait for the next, an hour later. */
        internal const val MOST_PHOTOS = 500
        /** iCloud's own most. */
        const val MOST_CARDS = 50_000
        /** Places in one answer: every card there can be, and as many gone. */
        private const val MOST_ITEMS = 2 * MOST_CARDS
        /** A place, an etag, a ctag or a token: each is kept. */
        private const val LONGEST_MARK = 2_000
        private const val MOST_BOOKS = 20
        private const val MOST_REDIRECTS = 5
        private const val MOST_PAGES = 1_000
        /** Requests in one reading, redirects too: a first one of [MOST_CARDS] takes half as many. What was read stands, and the next goes on. */
        internal const val MOST_ASKED = 2_500
        /** Answers with cards that can't be read, in one reading: more than one batch can take ([readable]), so each reading gets further. */
        private const val MOST_BAD = 4 * BATCH
        private const val ABOUT_BOOK = """<D:propfind ${Dav.NS}><D:prop><D:resourcetype/><S:getctag/><D:sync-token/></D:prop></D:propfind>"""
        private val LONGEST = Duration.ofMinutes(30)
        private val LINES = listOf("VERSION", "KIND", "X-ADDRESSBOOKSERVER-KIND", "FN", "N", "NICKNAME", "ORG", "EMAIL", "PHOTO").joinToString("", "<C:address-data>", "</C:address-data>") { """<C:prop name="$it"/>""" }

        private fun trouble(what: String) = ContactsException(ContactsException.Kind.TROUBLE, what)
        /** A place on the server, however it was written: one server writes `%40` where another, or itself next time, writes `@`. */
        private fun key(url: URI): String = (url.path ?: "/").ifEmpty { "/" }
        /** The address of a [key], [place], in [from], whose own part is written as the server wrote it; null: not one that can be asked for. */
        private fun at(from: URI, place: String): URI? = runCatching {
            val (start, rest) = if (place.startsWith(key(from))) from.rawPath.ifEmpty { "/" } to place.removePrefix(key(from)) else "" to place
            from.resolve(start + URI("https", "place", "/$rest", null).rawPath.drop(1))
        }.getOrNull()
        private fun escaped(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
