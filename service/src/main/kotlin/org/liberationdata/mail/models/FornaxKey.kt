package org.liberationdata.mail.models

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * A key Mail holds for a Fornax4j server: sent as `Authorization: Bearer <key>`, and only to a server that has first
 * proved it holds the same key ([Attestation]). A secret: [toString] hides it, and nothing logs it or puts it in a URL.
 */
class FornaxKey(private val secret: String) {
    init {
        require(secret.isNotEmpty()) { "an empty key" }
        // Visible ASCII only, as a Bearer token is: the JDK's exception for a header value it refuses quotes the value.
        require(secret.all { it in '!'..'~' }) { "a key with a character a header can't carry" }
    }

    /** The Authorization header's value. Only [FornaxModels] sends it, after the server attested. */
    internal fun bearer(): String = "Bearer $secret"

    /** K, the attestation key: SHA-256 of the key's UTF-8 bytes, as the server keeps it (fornax#939). */
    internal fun attestationKey(): ByteArray = MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(StandardCharsets.UTF_8))

    override fun toString() = "FornaxKey[hidden]"
}

/**
 * Which key Mail uses with the server a discovery file names. Today the file's own token ([DISCOVERY_TOKEN]): any app
 * of this user's that can read the file can use the server. fornax4j#940 (per-app keys: Mail joins once, the person
 * approves, Mail keeps its own key in the keychain) replaces it here, and nothing else in Mail changes: the key is still
 * attested before it is sent.
 */
fun interface ServerCredentials {
    /** The key for the server whose discovery file holds [fileToken]; null when Mail has none for it (no call is made). */
    fun keyFor(fileToken: String): FornaxKey?

    companion object {
        /** The discovery file's token, as fornax#939 part 1 has it. */
        val DISCOVERY_TOKEN = ServerCredentials { FornaxKey(it) }
    }
}
