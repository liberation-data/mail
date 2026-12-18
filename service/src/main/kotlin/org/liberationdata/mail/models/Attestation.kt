package org.liberationdata.mail.models

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * How Mail tells the Fornax4j server a discovery file names from any other process at its port (a crashed server's
 * port taken by another program, another user's even) before it sends that server its key: fornax#939's stale check,
 * as fornax-server's own `Attestation` answers it.
 *
 *   GET <url>/health, with no Authorization, and `X-Desk-Challenge: <nonce>.<mac>`, where
 *     K     = SHA-256(the key's UTF-8 bytes)
 *     nonce = 16 fresh SecureRandom bytes, as unpadded base64url text (22 characters)
 *     mac   = base64url(HMAC-SHA256(K, ASCII("fornax-challenge.v1." + nonce))), unpadded
 *   The server is the file's only if, within 2 s, the reply (any status) carries exactly one `X-Desk-Attestation`
 *   equal to base64url(HMAC-SHA256(K, ASCII("fornax-attest.v1." + nonce))), unpadded, compared in constant time.
 *
 * What is MACed is the label and the nonce's base64url text, not its raw bytes: fornax-server's
 * `Attestation.mac(hmac, key, label, nonce)` MACs `(label + nonce).getBytes(US_ASCII)` with the nonce as the 22
 * characters it was sent as, and fornax-api's `ServerDiscovery.answers` builds the challenge the same way.
 */
internal object Attestation {
    const val CHALLENGE_HEADER = "X-Desk-Challenge"
    const val ANSWER_HEADER = "X-Desk-Attestation"
    const val CHALLENGE_LABEL = "fornax-challenge.v1."
    const val ANSWER_LABEL = "fornax-attest.v1."
    val WITHIN: Duration = Duration.ofSeconds(2)

    private val random = SecureRandom()
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    // Never through a proxy: the JVM's default selector may name one for loopback too (an http.nonProxyHosts without it).
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(WITHIN).proxy(HttpClient.Builder.NO_PROXY)
        .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build()

    /** A fresh nonce: 16 random bytes, as unpadded base64url. */
    fun nonce(): String = ByteArray(16).also(random::nextBytes).let(b64::encodeToString)

    /** base64url(HMAC-SHA256(k, label + nonce)), unpadded, as ASCII bytes. */
    fun mac(k: ByteArray, label: String, nonce: String): ByteArray {
        val hmac = Mac.getInstance("HmacSHA256")
        hmac.init(SecretKeySpec(k, "HmacSHA256"))
        return b64.encode(hmac.doFinal((label + nonce).toByteArray(StandardCharsets.US_ASCII)))
    }

    /** The `X-Desk-Challenge` value for [nonce] under [k]. */
    fun challenge(k: ByteArray, nonce: String): String = nonce + "." + String(mac(k, CHALLENGE_LABEL, nonce), StandardCharsets.US_ASCII)

    /** Whether [answers], all the reply's `X-Desk-Attestation` values, are exactly one, the right one for [nonce] under [k]. */
    fun answered(k: ByteArray, nonce: String, answers: List<String>): Boolean =
        answers.size == 1 && MessageDigest.isEqual(mac(k, ANSWER_LABEL, nonce), answers[0].stripWhitespace().toByteArray(StandardCharsets.US_ASCII))

    /**
     * Whether the process at [url] proves, within [within] all told, that it holds [key]: the challenge above, sent with
     * no Authorization, so a process that doesn't is never given the key.
     */
    fun attests(url: URI, key: FornaxKey, within: Duration = WITHIN): Boolean {
        val k = key.attestationKey()
        val nonce = nonce()
        val req = HttpRequest.newBuilder(url.resolve("/health")).timeout(within)
            .header(CHALLENGE_HEADER, challenge(k, nonce)).GET().build()
        val res = http.sendAsync(req, HttpResponse.BodyHandlers.discarding())
        val headers = try {
            res.get(within.toMillis(), TimeUnit.MILLISECONDS).headers()
        } catch (e: InterruptedException) {
            res.cancel(true)
            Thread.currentThread().interrupt()
            return false
        } catch (_: Exception) {
            res.cancel(true)
            return false
        }
        return answered(k, nonce, headers.allValues(ANSWER_HEADER))
    }
}
