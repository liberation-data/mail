package org.liberationdata.mail.pictures

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Whether a mark certificate was made public in a Certificate Transparency log (RFC 6962), as every mark certificate must
 * be: a CA can then issue none in secret, for a brand that isn't its customer's. The log's answer, a signed certificate
 * timestamp (SCT), is inside the certificate ([SCT_LIST]), so this is worked out on this computer, asking nobody.
 *
 * The log signs the certificate as it was before the SCTs were put in it, with a hash of its issuer's key (RFC 6962,
 * section 3.2, `precert_entry`): so the certificate's own bytes, that one extension taken out.
 *
 * [keys]: each log Mail knows, by its id, which is the SHA-256 of its public key.
 */
class CtLogs(keys: Collection<PublicKey>) {
    private val logs: Map<String, PublicKey> = keys.associateBy { hex(sha256(it.encoded)) }

    /** Whether one of the logs known signed that it has [cert], from [issuer], by [now]. SCTs of other logs, or that don't verify, count for nothing. */
    fun has(cert: X509Certificate, issuer: X509Certificate, now: Long): Boolean {
        val list = cert.getExtensionValue(SCT_LIST)?.let(::octets)?.let(::octets) ?: return false
        val entry = precertificate(cert) ?: return false
        val issuerKey = sha256(issuer.publicKey.encoded)
        return scts(list).any { sct ->
            val log = logs[hex(sct.log)] ?: return@any false
            sct.at in 0..now && signed(log, sct, issuerKey, entry)
        }
    }

    private class Sct(val log: ByteArray, val at: Long, val extensions: ByteArray, val signature: ByteArray)

    /** The SCTs in a SignedCertificateTimestampList: those of version 1 signed with ECDSA and SHA-256. One malformed is passed over; nothing is read past a length that runs over the end. */
    private fun scts(list: ByteArray): List<Sct> {
        val all = ByteBuffer.wrap(list).block() ?: return emptyList()
        val found = ArrayList<Sct>()
        while (all.hasRemaining()) {
            val b = all.block() ?: break
            // Its version, the log's id and the time.
            if (b.remaining() < 1 + 32 + 8 || b.get() != 0.toByte()) continue
            val log = ByteArray(32).also(b::get)
            val at = b.long
            val extensions = b.block()?.bytes() ?: continue
            if (b.remaining() < 2 || b.short != ECDSA_SHA256) continue
            val signature = b.block()?.bytes() ?: continue
            if (!b.hasRemaining()) found += Sct(log, at, extensions, signature)
        }
        return found
    }

    private fun signed(log: PublicKey, sct: Sct, issuerKey: ByteArray, entry: ByteArray): Boolean = try {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(log)
            update(signedPart(sct.at, issuerKey, entry, sct.extensions))
            verify(sct.signature)
        }
    } catch (_: GeneralSecurityException) {
        false
    }

    companion object {
        /** The certificate extension its SCTs are in. */
        const val SCT_LIST = "1.3.6.1.4.1.11129.2.4.2"

        /** SHA-256 (4) with ECDSA (3), as TLS 1.2 numbers them. */
        private const val ECDSA_SHA256: Short = 0x0403

        /**
         * DigiCert's Gorgon, the only log the BIMI Group's requirements for mark certificates name (their Appendix F,
         * read 2026-12-25). Where its key came from: mark-roots/README.md. When the group names another, it goes here.
         */
        val GORGON: PublicKey by lazy {
            key("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEbEiWluJDIqWi8JbeCSfR3V2k/a5s9XtZv+HU5u/gU9NSYnWGwEoEW6IK7n6LehfrJL3znCUAC0ayEaeiFQuibA==")
        }

        /** The logs Mail takes a mark certificate's SCT from; none (no logo then shows) on a Java that can't read their keys: said, never the service's end. */
        val KNOWN: CtLogs by lazy {
            try {
                CtLogs(listOf(GORGON))
            } catch (e: GeneralSecurityException) {
                System.err.println("Sender pictures: no Certificate Transparency log's key, so no logos: ${e.message}")
                CtLogs(emptyList())
            }
        }

        private fun key(base64: String): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(base64)))

        /** What a log signs for a certificate (RFC 6962, 3.2): version 1, a certificate's timestamp, its time, and a precertificate entry. */
        internal fun signedPart(at: Long, issuerKeyHash: ByteArray, entry: ByteArray, extensions: ByteArray): ByteArray =
            ByteBuffer.allocate(1 + 1 + 8 + 2 + issuerKeyHash.size + 3 + entry.size + 2 + extensions.size)
                .put(0).put(0).putLong(at).putShort(1).put(issuerKeyHash)
                .put((entry.size shr 16).toByte()).putShort(entry.size.toShort()).put(entry)
                .putShort(extensions.size.toShort()).put(extensions).array()

        /** [cert]'s signed part without its SCTs; null when it isn't there once, among its extensions. */
        internal fun precertificate(cert: X509Certificate): ByteArray? {
            val fields = Der.read(cert.tbsCertificate)?.children() ?: return null
            val last = fields.lastOrNull()?.takeIf { it.tag == EXTENSIONS } ?: return null
            val extensions = last.children()?.singleOrNull()?.children() ?: return null
            val (scts, others) = extensions.partition { it.children()?.firstOrNull()?.encoded().contentEquals(SCT_LIST_OID) }
            if (scts.size != 1) return null
            val without = Der.encode(EXTENSIONS, Der.encode(Der.SEQUENCE, joined(others)))
            return Der.encode(Der.SEQUENCE, joined(fields.dropLast(1)) + without)
        }

        /** `[3] EXPLICIT`, a certificate's last field. */
        private const val EXTENSIONS = 0xa3

        /** [SCT_LIST] in DER. */
        private val SCT_LIST_OID = byteArrayOf(0x06, 0x0a, 0x2b, 0x06, 0x01, 0x04, 0x01, 0xd6.toByte(), 0x79, 0x02, 0x04, 0x02)

        private fun joined(items: List<Der>): ByteArray = items.fold(ByteArray(0)) { all, i -> all + i.encoded() }

        private fun octets(der: ByteArray): ByteArray? = Der.read(der)?.takeIf { it.tag == Der.OCTET_STRING }?.content

        /** What follows a two-byte length, and moves past it; null when it says more than there is. */
        private fun ByteBuffer.block(): ByteBuffer? {
            if (remaining() < 2) return null
            val size = short.toInt() and 0xffff
            if (size > remaining()) return null
            return slice(position(), size).also { position(position() + size) }
        }

        private fun ByteBuffer.bytes() = ByteArray(remaining()).also(::get)
        private fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }
}
