package org.liberationdata.mail.contacts

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.OAuthToken
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/*
 * A Google account's contacts, read and never written, through the People API's people.connections.list alone
 * (https://developers.google.com/people/api/rest/v1/people.connections/list). What Google says of it, and what it
 * doesn't, is in docs/ARCHITECTURE.md, "Google's contacts".
 */

/** The one place the token goes, and the one thing asked there. [route]: where a request really goes, for the tests' own server. */
class PeopleHttp(private val within: Duration = Duration.ofSeconds(60), private val route: (URI) -> URI = { it }) {
    class Answer(val status: Int, val retryAfter: String?, val body: ByteArray)

    // A redirect isn't followed: the token stays with this host.
    private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(15)).build()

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

    override fun read(kept: Map<String, KeptBook>, stop: () -> Boolean, save: (Map<String, KeptBook>) -> Unit): Map<String, KeptBook> {
        if (SCOPE !in token.scopes) throw ContactsException(ContactsException.Kind.REFUSED, "no permission")
        val before = kept[ASKED]
        if (before?.token != null) try {
            return mapOf(ASKED to pages(before.token, before.cards, stop))
        } catch (_: TokenGone) {
            // Everyone kept stays until all are read again, and the token isn't offered again if that fails.
            save(mapOf(ASKED to before.copy(token = null)))
        }
        val all = pages(null, emptyMap(), stop)
        // An answer with no one in it and no token says nothing: no reason to forget the people kept.
        if (all.token == null && all.cards.isEmpty() && before?.cards?.isNotEmpty() == true) throw BadAnswer()
        return mapOf(ASKED to all)
    }

    /** [from] with every page of changes since [sync]; or everyone, with neither. Only the last page brings the next token, so all are read or none count. */
    private fun pages(sync: String?, from: Map<String, KeptCard>, stop: () -> Boolean): KeptBook {
        val cards = LinkedHashMap(from)
        var page: String? = null
        repeat(MOST_PAGES) {
            if (stop()) throw InterruptedException()
            val a = ask(ASKED + (sync?.let { "&syncToken=${enc(it)}" } ?: "") + (page?.let { "&pageToken=${enc(it)}" } ?: ""), syncing = sync != null)
            val people = a.path("connections")
            if (!a.isObject || !(people.isMissingNode || people.isArray)) throw BadAnswer()
            people.forEach { apply(it, cards) }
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

    private fun apply(person: JsonNode, cards: MutableMap<String, KeptCard>) {
        val place = mark(person, "resourceName") ?: return
        val about = person.path("metadata")
        about.path("previousResourceNames").forEach { cards.remove(it.asText()) }
        cards.remove(place)
        if (about.path("deleted").asBoolean() || cards.size >= CardDav.MOST_CARDS) return
        fun all(field: String, value: String) = person.path(field).sortedByDescending { it.path("metadata").path("primary").asBoolean() }.map { it.path(value).asText("") }
        val card = VCards.card(names = all("names", "displayName"), organisations = all("organizations", "name"), emails = all("emailAddresses", "value"))
        // Someone with no address is no one to write to: not kept.
        if (card.emails.isNotEmpty()) cards[place] = KeptCard(card = card)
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

    /**
     * An access token; what went wrong getting one, without Google's words. On a thread of its own, as this one is
     * interrupted when contacts are turned off: a new token is kept in the keyring, which is the mail's sign-in, and
     * java-keyring interrupted there can leave two entries for it, after which it gives neither.
     */
    private fun access(new: Boolean): String = try {
        val got = FutureTask { token.accessToken(force = new) }
        Thread.ofPlatform().daemon().name("contacts token").start(got)
        try {
            got.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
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
        internal const val ASKED = "personFields=metadata,names,emailAddresses,organizations&sources=READ_SOURCE_TYPE_CONTACT&pageSize=1000&requestSyncToken=true"
        private const val EXPIRED = "EXPIRED_SYNC_TOKEN"
        /** The sign-in is without the permission, in Google's words now and before. */
        private val NO_PERMISSION = setOf("ACCESS_TOKEN_SCOPE_INSUFFICIENT", "insufficientPermissions")
        /** The Google project's doing, not the person's: the API never switched on, or the project turned away. */
        private val OFF = setOf("SERVICE_DISABLED", "accessNotConfigured", "CONSUMER_INVALID", "CONSUMER_SUSPENDED")
        private const val MOST_PAGES = 200
        private const val LONGEST_MARK = 8_000
        private val json = jacksonObjectMapper()
    }
}
