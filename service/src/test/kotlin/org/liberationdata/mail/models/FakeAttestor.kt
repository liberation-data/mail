package org.liberationdata.mail.models

import com.sun.net.httpserver.Headers
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Fornax4j's side of the attestation, for the tests' made-up server, written from the contract (as fornax-server's
 * Attestation.answer is), so fornax-api's challenge is answered as a real server answers it: a well-formed challenge whose mac is
 * HMAC-SHA256(SHA-256(token), "fornax-challenge.v1." + nonce) gets base64url(HMAC-SHA256(K, "fornax-attest.v1." +
 * nonce)); anything else gets null (no answer, as the server sends none).
 */
class FakeAttestor(token: String) {
    private val k = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    private fun mac(text: String): String = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(k, "HmacSHA256"))
        b64.encodeToString(doFinal(text.toByteArray(Charsets.US_ASCII)))
    }

    fun answer(request: Headers): String? {
        val all = request["X-Desk-Challenge"] ?: return null
        if (all.size != 1) return null
        val m = Regex("([A-Za-z0-9_-]{22})\\.([A-Za-z0-9_-]{43})").matchEntire(all[0]) ?: return null
        val (nonce, mac) = m.destructured
        if (Base64.getUrlDecoder().decode(nonce).size != 16) return null
        if (!MessageDigest.isEqual(mac(CHALLENGE + nonce).toByteArray(), mac.toByteArray())) return null
        return mac(ANSWER + nonce)
    }

    companion object {
        const val CHALLENGE = "fornax-challenge.v1."
        const val ANSWER = "fornax-attest.v1."
    }
}
