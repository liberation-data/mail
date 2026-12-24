package org.liberationdata.mail.contacts

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.store.Thumbnailer
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration

/*
 * A Google account's contacts, read and never written, through the People API's people.connections.list alone
 * (https://developers.google.com/people/api/rest/v1/people.connections/list). What Google says of it, and what it
 * doesn't, is in docs/ARCHITECTURE.md, "Google's contacts".
 */

/**
 * The one place the token goes, and the one thing asked there; and the photos the answers name, from Google's own host
 * for them alone ([photo]), without the token. [route]: where a request really goes, for the tests' own server.
 */
class PeopleHttp(private val within: Duration = Duration.ofSeconds(60), private val route: (URI) -> URI = { it }) {
    class Answer(val status: Int, val retryAfter: String?, val body: ByteArray)

    // A redirect isn't followed: the token stays with this host, and a photo comes from Google's or not at all.
    private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(15)).build()

    /**
     * A contact's photo, [Thumbnailer.PHOTO_BYTES] at most (else [BadAnswer]): only from Google's own photo hosts
     * ([photoHost]), over HTTPS, with nothing of the account sent; null for anywhere else, which is never asked.
     */
    fun photo(url: URI): Answer? {
        if (!GoogleContacts.photoHost(url)) return null
        val request = HttpRequest.newBuilder(route(url)).timeout(within).header("Accept", "image/*").header("User-Agent", "Liberation Mail").GET().build()
        return Bounded.ask(client, request, within, most = Thumbnailer.PHOTO_BYTES) { Answer(it.statusCode(), it.headers().firstValue("Retry-After").orElse(null), it.body()) }
    }

    fun connections(query: String, access: String): Answer {
        val request = HttpRequest.newBuilder(route(URI.create("https://people.googleapis.com/v1/people/me/connections?$query"))).timeout(within)
            .header("Authorization", "Bearer $access").header("Accept", "application/json").header("User-Agent", "Liberation Mail").GET().build()
        return Bounded.ask(client, request, within) { Answer(it.statusCode(), it.headers().firstValue("Retry-After").orElse(null), it.body()) }
    }
}

/** The contacts of the Google account that [token] signs in to, for [AddressBooks]. Refused where the token wasn't given their permission ([SCOPE]). */
class GoogleContacts(private val token: OAuthToken, private val http: PeopleHttp = PeopleHttp(), private val clock: () -> Long = System::currentTimeMillis) : AccountContacts {
    override val name get() = "Google"
    override val ownPermission get() = true

    /** The sync token is no longer good. */
    private class TokenGone : IOException()

    override fun read(kept: Map<String, KeptBook>, stop: () -> Boolean, save: (Map<String, KeptBook>) -> Unit, photos: PhotoKeeper): Map<String, KeptBook> {
        if (SCOPE !in token.scopes) throw ContactsException(ContactsException.Kind.REFUSED, "no permission")
        val reading = Photos(photos, stop)
        val before = kept[ASKED]
        if (before?.token != null) try {
            return mapOf(ASKED to reading.again(pages(before.token, before.cards, before.cards, reading, stop)))
        } catch (_: TokenGone) {
            // Everyone kept stays until all are read again, and the token isn't offered again if that fails.
            save(mapOf(ASKED to before.copy(token = null)))
        }
        val all = pages(null, emptyMap(), before?.cards.orEmpty(), reading, stop)
        // An answer with no one in it and no token says nothing: no reason to forget the people kept.
        if (all.token == null && all.cards.isEmpty() && before?.cards?.isNotEmpty() == true) throw BadAnswer()
        return mapOf(ASKED to reading.again(all))
    }

    /**
     * [from] with every page of changes since [sync]; or everyone, with neither. Only the last page brings the next token, so all are read or none count.
     * [old]: the cards as last read, whose photos are used again where they are the same.
     */
    private fun pages(sync: String?, from: Map<String, KeptCard>, old: Map<String, KeptCard>, photos: Photos, stop: () -> Boolean): KeptBook {
        val cards = LinkedHashMap(from)
        var page: String? = null
        repeat(MOST_PAGES) {
            if (stop()) throw InterruptedException()
            val a = ask(ASKED + (sync?.let { "&syncToken=${enc(it)}" } ?: "") + (page?.let { "&pageToken=${enc(it)}" } ?: ""), syncing = sync != null)
            val people = a.path("connections")
            if (!a.isObject || !(people.isMissingNode || people.isArray)) throw BadAnswer()
            people.forEach { apply(it, cards, old, photos) }
            val next = mark(a, "nextPageToken")
            // One that can't be asked for: there are more, so this isn't everyone.
            if (next == null && a.path("nextPageToken").asText("").isNotEmpty()) throw BadAnswer()
            // With no new token the old one still stands for the changes since it.
            if (next == null) return KeptBook(token = mark(a, "nextSyncToken") ?: sync, cards = cards)
            if (next == page) throw trouble("the same page again")
            page = next
        }
        throw trouble("too many pages")
    }

    private fun apply(person: JsonNode, cards: MutableMap<String, KeptCard>, old: Map<String, KeptCard>, photos: Photos) {
        val place = mark(person, "resourceName") ?: return
        val about = person.path("metadata")
        about.path("previousResourceNames").forEach { cards.remove(it.asText()) }
        val was = cards.remove(place) ?: old[place]
        if (about.path("deleted").asBoolean() || cards.size >= CardDav.MOST_CARDS) return
        fun all(field: String, value: String) = person.path(field).sortedByDescending { it.path("metadata").path("primary").asBoolean() }.map { it.path(value).asText("") }
        val card = VCards.card(names = all("names", "displayName"), organisations = all("organizations", "name"), emails = all("emailAddresses", "value"))
        // Someone with no address is no one to write to: not kept.
        if (card.emails.isNotEmpty()) cards[place] = photos.of(card, photoUrl(person), was)
    }

    /**
     * The photo the person saved for them: Google gives a picture of their initials when there is none, marked `default`,
     * which isn't theirs. The primary first.
     */
    private fun photoUrl(person: JsonNode): String? =
        person.path("photos").filter { !it.path("default").asBoolean() }.sortedByDescending { it.path("metadata").path("primary").asBoolean() }
            .firstNotNullOfOrNull { p -> p.path("url").takeIf { it.isTextual }?.asText()?.takeIf { it.length <= LONGEST_MARK } }

    /** One reading's photos: fetched from Google's photo host as the people come, [MOST_PHOTOS] at most, the rest at the next reading. */
    private inner class Photos(private val keeper: PhotoKeeper, private val stop: () -> Boolean) {
        private var left = MOST_PHOTOS
        /** Those asked for in this reading: not again in it. */
        private val tried = HashSet<String>()

        /** [card] with its photo at [url]: the one kept before when it is from there still, else fetched now, or later. */
        fun of(card: Card, url: String?, was: KeptCard?): KeptCard {
            if (url == null) return KeptCard(card = card)
            val before = was?.card?.takeIf { it.photoFrom == url && was.photoLater == false }
            if (before != null && (before.photo == null || keeper.has(before.photo))) return KeptCard(card = card.copy(photo = before.photo, photoFrom = url))
            return when (val got = fetch(url)) {
                is PhotoKept.As -> KeptCard(card = card.copy(photo = got.hash, photoFrom = url))
                PhotoKept.None -> KeptCard(card = card.copy(photoFrom = url))
                PhotoKept.Later -> KeptCard(card = card.copy(photoFrom = url), photoLater = true)
            }
        }

        /** [book] with the photos that couldn't be had last time fetched now, as many as may be: their people haven't changed, so they don't come again. */
        fun again(book: KeptBook): KeptBook {
            if (book.cards.values.none { it.photoLater }) return book
            return book.copy(cards = book.cards.mapValues { (_, k) -> if (k.photoLater && k.card != null && k.card.photoFrom !in tried && left > 0) of(k.card.copy(photo = null), k.card.photoFrom, null) else k })
        }

        /**
         * At Google's size for a person's circle (`sz`, as the People API's reference says), so no more than is drawn is
         * fetched. A host or an answer that isn't Google's photo is no photo.
         */
        private fun fetch(url: String): PhotoKept {
            if (stop()) throw InterruptedException()
            if (left <= 0) return PhotoKept.Later
            tried += url
            val at = runCatching { URI.create(url + (if ('?' in url) "&" else "?") + "sz=${Thumbnailer.PHOTO_SIZE}") }.getOrNull() ?: return PhotoKept.None
            left--
            val a = try {
                http.photo(at) ?: return PhotoKept.None
            } catch (e: BadAnswer) {
                return if (e.tooLarge) PhotoKept.None else PhotoKept.Later
            } catch (_: ContactsException) {
                return PhotoKept.Later
            }
            // Told to wait: none more in this reading, as each would be told the same.
            if (a.status == 429 || a.retryAfter != null) left = 0
            return when (a.status) {
                200 -> keeper.keep(a.body)
                408, 429, in 500..599 -> PhotoKept.Later
                else -> PhotoKept.None
            }
        }
    }

    private fun ask(query: String, syncing: Boolean): JsonNode {
        var a = http.connections(query, access(false))
        // Ended early (Google may end one at any time): a new one, once.
        if (a.status == 401) a = http.connections(query, access(true))
        if (a.status == 200) return parsed(a.body) ?: throw BadAnswer()
        val reasons = reasons(a.body)
        throw when {
            // Google's reference names the reason, its guide the status 410; a token it can't read is a 400. All mean: everyone again.
            syncing && (EXPIRED in reasons || a.status == 400 || a.status == 410) -> TokenGone()
            a.status == 403 && reasons.any { it in OFF } -> ContactsException(ContactsException.Kind.UNAVAILABLE, "the People API isn't on in the Google project Mail signs in with")
            // That one reason alone: an administrator, a policy or a limit says PERMISSION_DENIED too, and the people read go with a refusal.
            a.status == 403 && reasons.any { it in NO_PERMISSION } -> ContactsException(ContactsException.Kind.REFUSED, "HTTP 403")
            a.status == 403 || a.status == 429 || a.status == 503 -> ContactsException(ContactsException.Kind.TROUBLE, "HTTP ${a.status}", retryAfter(a.retryAfter, clock()))
            else -> trouble("HTTP ${a.status}")
        }
    }

    /** An access token; what went wrong getting one, without Google's words. */
    private fun access(new: Boolean): String = try {
        token.accessToken(force = new)
    } catch (e: IOException) {
        throw ContactsException(ContactsException.Kind.UNREACHABLE, "no access token (${e.javaClass.simpleName})")
    } catch (e: IllegalStateException) {
        // The sign-in itself ended, or Google is down: the mail's own sync finds the same, and says so.
        throw trouble("no access token (${e.javaClass.simpleName})")
    }

    private fun parsed(body: ByteArray): JsonNode? = try {
        json.readTree(body)
    } catch (_: JacksonException) {
        null
    }

    /** Why Google said no, in its own codes: the error's status, and each reason under it. */
    private fun reasons(body: ByteArray): Set<String> {
        val e = parsed(body)?.path("error") ?: return emptySet()
        return ((e.path("details") + e.path("errors")).map { it.path("reason").asText("") } + e.path("status").asText("")).filterTo(HashSet()) { it.isNotEmpty() }
    }

    private fun mark(of: JsonNode, field: String): String? = of.path(field).takeIf { it.isTextual }?.asText()?.takeIf { it.length in 1..LONGEST_MARK }
    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
    private fun trouble(what: String) = ContactsException(ContactsException.Kind.TROUBLE, what)

    companion object {
        /** Seeing contacts, and no more: asked for only when someone turns this on ([org.liberationdata.mail.accounts.GoogleSignIn]). */
        const val SCOPE = "https://www.googleapis.com/auth/contacts.readonly"

        /**
         * What every call asks. Google has page and sync tokens hold only for the question that gave them, so what was read is
         * kept under this: changed, everyone is read again. `metadata` is what says someone was deleted. CONTACT: what the
         * person wrote themselves, not what others' Google profiles say.
         */
        internal const val ASKED = "personFields=metadata,names,emailAddresses,organizations,photos&sources=READ_SOURCE_TYPE_CONTACT&pageSize=1000&requestSyncToken=true"
        private const val EXPIRED = "EXPIRED_SYNC_TOKEN"
        /** The sign-in is without the permission, in Google's words now and before. */
        private val NO_PERMISSION = setOf("ACCESS_TOKEN_SCOPE_INSUFFICIENT", "insufficientPermissions")
        /** The Google project's doing, not the person's: the API never switched on, or the project turned away. */
        private val OFF = setOf("SERVICE_DISABLED", "accessNotConfigured", "CONSUMER_INVALID", "CONSUMER_SUSPENDED")
        private const val MOST_PAGES = 200
        /** Photos fetched in one reading: the rest wait for the next, an hour later. */
        internal const val MOST_PHOTOS = 500
        /** Where the People API's photos are: `lh3.googleusercontent.com` and its numbered siblings. */
        private val PHOTO_HOSTS = Regex("""^lh\d{1,2}\.googleusercontent\.com$""")

        /** One of Google's photo hosts, over HTTPS on its usual port, with no user name: nowhere else is a photo fetched from. */
        internal fun photoHost(url: URI): Boolean =
            url.scheme.equals("https", ignoreCase = true) && url.rawUserInfo == null && (url.port == -1 || url.port == 443) && url.host?.lowercase()?.let(PHOTO_HOSTS::matches) == true
        private const val LONGEST_MARK = 8_000
        private val json = jacksonObjectMapper()
    }
}
