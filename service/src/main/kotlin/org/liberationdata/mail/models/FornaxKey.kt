package org.liberationdata.mail.models

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * The key Mail sends the Fornax4j server it found: the token of the discovery file fornax-api read, sent as
 * `Authorization: Bearer <key>`, and only to a server fornax-api has just had prove it holds that token
 * ([ServerDiscovery]). A secret: [toString] hides it, and nothing logs it or puts it in a URL.
 */
class FornaxKey(private val secret: String) {
    init {
        require(secret.isNotEmpty()) { "an empty key" }
        // Visible ASCII only, as a Bearer token is: the JDK's exception for a header value it refuses quotes the value.
        require(secret.all { it in '!'..'~' }) { "a key with a character a header can't carry" }
    }

    /** The Authorization header's value. Only [FornaxModels] sends it, to a server that has just proved it holds it. */
    internal fun bearer(): String = "Bearer $secret"

    /** Whether [other] is this key, compared in constant time ([ServerDiscovery.stillRunning]: the same server). */
    internal fun sameAs(other: String): Boolean =
        MessageDigest.isEqual(secret.toByteArray(StandardCharsets.UTF_8), other.toByteArray(StandardCharsets.UTF_8))

    override fun toString() = "FornaxKey[hidden]"
}
