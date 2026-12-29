package org.liberationdata.mail.contacts

import com.fasterxml.jackson.annotation.JsonInclude
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/*
 * What every way of reading an account's own contacts has in common: CardDAV ([CardDavContacts]) and Google's People API
 * ([GoogleContacts]). [AddressBooks] reads them in the background and keeps what they give.
 */

/** The contacts kept with an account, at its provider: read, never written. */
interface AccountContacts {
    /** Whose they are, for the log. */
    val name: String

    /**
     * Whether reading them takes a permission of its own, apart from the mail's: refused, it was taken back, and the
     * people read with it go too.
     */
    val ownPermission: Boolean get() = false

    /**
     * The address books as they are now, from [kept], as last read; [kept] itself when they can't be asked for just now. [save] is
     * given what is read so far, where a reading cut off can go on from that. [stop] ends it between requests. Throws
     * [ContactsException]; what was saved stands.
     */
    fun read(kept: Map<String, KeptBook>, stop: () -> Boolean, save: (Map<String, KeptBook>) -> Unit, photos: PhotoKeeper = PhotoKeeper.NONE): Map<String, KeptBook>
}

/**
 * An address book as last read: the server's marks for "nothing changed since", and its cards by their place in it.
 * [asked]: what was asked for its cards ([CardDav.ASKED]); kept from before photos were, its cards are read again once.
 */
data class KeptBook(
    val ctag: String? = null,
    val token: String? = null,
    val cards: Map<String, KeptCard> = emptyMap(),
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT) val asked: Int = 0,
)

/**
 * A card as last read: the server's mark for its version, and what Mail takes from it (null: no person's, or not
 * readable). [photoLater]: its photo couldn't be had this time (no answer, or too many asked for at once), and is tried
 * again at the next reading, though the card hasn't changed.
 */
data class KeptCard(val etag: String? = null, val card: Card? = null, @get:JsonInclude(JsonInclude.Include.NON_DEFAULT) val photoLater: Boolean = false)

/**
 * Why address books couldn't be read. The message says no more than the kind: never an address, a URL (they hold user
 * ids), the server's own words or the password.
 */
open class ContactsException(val kind: Kind, message: String, /** How long the server asked to be left alone, if it did. */ val retryAfterMillis: Long? = null) : IOException(message) {
    enum class Kind {
        /** It turned the sign-in down: not asked again until that changes. */
        REFUSED,
        /** The provider doesn't offer them to this copy of Mail, whoever is signed in. */
        UNAVAILABLE,
        /** No answer: offline, perhaps. */
        UNREACHABLE,
        /** An answer Mail can't use. */
        TROUBLE,
    }
}

/** An answer that came and can't be read, whatever was asked: [tooLarge], or not what it should be. */
internal class BadAnswer(message: String = "an answer that isn't what was asked for", val tooLarge: Boolean = false) : ContactsException(Kind.TROUBLE, message)

/** The wait a server asked for (RFC 9110 §10.2.3), in millis, at most a day: seconds, or a date; 0: neither. */
internal fun retryAfter(said: String?, now: Long): Long {
    val s = said?.trim().orEmpty()
    return (s.toLongOrNull()?.coerceIn(0, 86_400)?.times(1000) ?: runCatching { Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(s)).toEpochMilli() - now }.getOrDefault(0)).coerceIn(0, 86_400_000)
}

/** A request answered whole, within a time and up to [MOST_BYTES] (or [most]); anything else is a [ContactsException]. */
internal object Bounded {
    /** The most an answer may hold: a list of iCloud's 50,000 cards, or [CardDav.BATCH] cards with their photos. */
    private const val MOST_BYTES = 32 * 1024 * 1024

    fun <T> ask(client: HttpClient, request: HttpRequest, within: Duration, most: Int = MOST_BYTES, answer: (HttpResponse<ByteArray>) -> T): T {
        val sent = client.sendAsync(request) { Capped(most) }
        try {
            // The request's own timeout ends with the headers; this is for all of the answer.
            return answer(sent.get(within.toMillis(), TimeUnit.MILLISECONDS))
        } catch (e: ExecutionException) {
            if (generateSequence(e.cause) { it.cause }.any { it is TooLarge }) throw BadAnswer("an answer too large", tooLarge = true)
            throw ContactsException(ContactsException.Kind.UNREACHABLE, "no answer (${e.cause?.javaClass?.simpleName})")
        } catch (_: TimeoutException) {
            throw ContactsException(ContactsException.Kind.UNREACHABLE, "no answer in time")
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
}
