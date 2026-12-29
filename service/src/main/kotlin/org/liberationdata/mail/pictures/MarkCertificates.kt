package org.liberationdata.mail.pictures

import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.cert.CertPathBuilder
import java.security.cert.CertStore
import java.security.cert.CertificateFactory
import java.security.cert.CollectionCertStoreParameters
import java.security.cert.PKIXBuilderParameters
import java.security.cert.PKIXCertPathBuilderResult
import java.security.cert.TrustAnchor
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * A BIMI record's mark certificate (its `a=`): a Verified Mark Certificate, or a Common Mark Certificate, which is
 * checked the same way (draft-fetch-validation-vmc-wchuang). Mail shows a logo only from one that verifies, as the
 * mailbox providers do, since without it a logo is only the domain's own claim and a lookalike domain that enforces
 * DMARC could publish anyone's. [verify] takes the PEM file and the domain whose BIMI record named it:
 *
 * - The file holds at most [MAX_CERTIFICATES] certificates, exactly one of them a mark certificate (not a CA, with the
 *   BIMI extended key usage, [BIMI_EKU]); the rest are its issuers, in any order, the root optional.
 * - Its chain is built and checked by the JDK's PKIX (signatures, validity now, CA constraints, path length) to one of
 *   [roots] only: the mark certificate roots bundled with Mail ([bundledRoots]), never the system's trust store.
 * - The mark certificate is valid now, and its issuing CA also carries the BIMI extended key usage.
 * - Its subject alternative names include the record's domain ([covers]): the sender's domain, or its organisational
 *   domain when the record was found there.
 * - Its logo is the one in its logotype extension (RFC 3709, [LOGOTYPE]): the subject logo, `image/svg+xml`, given
 *   directly as a `data:` URL of base64 gzipped SVG, at most [SvgSafety.MAX_BYTES] once unzipped. A record's `l=` is
 *   never fetched: the certificate's logo is the one its issuer checked.
 * - It was made public in a Certificate Transparency log Mail knows, by the log's signature inside it ([CtLogs]).
 * - Neither it nor its issuing CA (nor any CA between) is revoked, by CRL, as the draft requires: each certificate's
 *   CRL, from a URL in its CRL Distribution Points ([Crls], over http://: [HttpCrlFetcher]), verified with its issuer's
 *   key, current and covering it ([Crls.covers]); no OCSP, no other source. A certificate with no CRL Mail can fetch: refused. A CRL that can't be fetched, or doesn't verify:
 *   [Result.Unchecked], no logo, asked again sooner. Checked last, so a certificate refused anyway costs no fetch.
 */
class MarkCertificates(
    private val roots: Set<TrustAnchor> = bundledRootsOrNone(),
    /** Where each certificate's CRL comes from; tests give their own CA's. */
    private val crls: Crls,
    private val logs: CtLogs = CtLogs.KNOWN,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** What checking a mark certificate gave. */
    sealed interface Result {
        /** It verifies: its logo, unzipped (not yet made safe: [SvgSafety] does that). */
        class Verified(val svg: ByteArray) : Result
        /** It doesn't: why, for the log and the tests. */
        data class Refused(val reason: String) : Result
        /** Whether it is revoked couldn't be found (a CRL couldn't be fetched, or didn't verify): no logo, asked again sooner. */
        data class Unchecked(val reason: String) : Result
    }

    /** Checks the mark certificate in [pem] for [domain], the domain whose BIMI record named it. */
    fun verify(pem: ByteArray, domain: String): Result {
        val certs = parse(pem) ?: return Result.Refused("not a PEM file of certificates")
        if (certs.isEmpty() || certs.size > MAX_CERTIFICATES) return Result.Refused("${certs.size} certificates")
        val marks = certs.filter { it.basicConstraints == -1 && BIMI_EKU in eku(it) }
        val leaf = marks.singleOrNull() ?: return Result.Refused("${marks.size} mark certificates")
        val now = Date(clock())
        try {
            leaf.checkValidity(now)
        } catch (_: GeneralSecurityException) {
            return Result.Refused("not valid now")
        }
        val path = try {
            val params = PKIXBuilderParameters(roots, X509CertSelector().apply { certificate = leaf })
            params.isRevocationEnabled = false
            params.date = now
            params.maxPathLength = MAX_CERTIFICATES
            params.addCertStore(CertStore.getInstance("Collection", CollectionCertStoreParameters(certs)))
            CertPathBuilder.getInstance("PKIX").build(params) as PKIXCertPathBuilderResult
        } catch (e: GeneralSecurityException) {
            return Result.Refused("no chain to a mark certificate root: ${e.message}")
        } catch (e: IllegalArgumentException) {
            return Result.Refused("no roots: ${e.message}")
        }
        val issuer = path.certPath.certificates.getOrNull(1) as? X509Certificate ?: path.trustAnchor.trustedCert
        if (issuer == null || BIMI_EKU !in eku(issuer)) return Result.Refused("its issuing CA isn't for marks")
        val names = leaf.subjectAlternativeNames.orEmpty().filter { it[0] == 2 }.mapNotNull { it[1] as? String }
        if (!covers(names, domain)) return Result.Refused("not for $domain: $names")
        val svg = logo(leaf) ?: return Result.Refused("no SVG logo in it")
        if (!logs.has(leaf, issuer, now.time)) return Result.Refused("in no Certificate Transparency log Mail knows")
        return revoked(path, now) ?: Result.Verified(svg)
    }

    /**
     * Null when no certificate in [path] is revoked, by each one's CRL; else why not (see the class comment). Checked
     * here, never by the JDK's PKIX revocation checker, which fetches a CRL Distribution Point itself, by its own rules,
     * when the CRLs given don't settle it.
     */
    private fun revoked(path: PKIXCertPathBuilderResult, now: Date): Result? {
        val chain = path.certPath.certificates.map { it as X509Certificate }
        val issuers = chain.drop(1) + path.trustAnchor.trustedCert
        for ((cert, issuer) in chain.zip(issuers)) {
            val urls = Crls.urls(cert).ifEmpty { return Result.Refused("no CRL for ${cert.subjectX500Principal.name}") }
            val (url, crl) = urls.firstNotNullOfOrNull { u -> crls.get(u, issuer, now.time)?.let { u to it } }
                ?: return Result.Unchecked("no current CRL from $urls")
            if (!Crls.covers(crl, url, cert)) return Result.Unchecked("the CRL at $url doesn't cover ${cert.subjectX500Principal.name}")
            if (crl.isRevoked(cert)) return Result.Refused("revoked: ${cert.subjectX500Principal.name}")
        }
        return null
    }

    companion object {
        /** id-kp-BrandIndicatorforMessageIdentification. */
        const val BIMI_EKU = "1.3.6.1.5.5.7.3.31"
        /** id-pe-logotype. */
        const val LOGOTYPE = "1.3.6.1.5.5.7.1.12"
        /** A mark certificate, an intermediate or two, and perhaps the root: real files hold three. */
        const val MAX_CERTIFICATES = 6

        /**
         * The mark certificate roots of the BIMI Group's Mark Verifying Authorities, bundled as resources
         * (mark-roots/, with a README of where each came from), each checked against its SHA-256 fingerprint as it
         * is read. Mail trusts these and nothing else for marks.
         */
        val BUNDLED = mapOf(
            "digicert-verified-mark-root-ca.pem" to "504386c9ee8932fecc95fade427f69c3e2534b7310489e300fee448e33c46b42",
            "globalsign-verified-mark-root-r42.pem" to "cd122cb877c6928b9017b0f0b80dbd508196300bbd03cd7356c3beef524e7e0b",
            "godaddy-verified-mark-root-ca-vmcr1.pem" to "6ae4f0b06b187a7fc2b5815d252b637629734ae64a409ccbb53b14a352563d61",
            "sslcom-vmc-ecc-root-ca-2024.pem" to "1b82e7f4910b51e3e802a493acdc17ff58eac8b9eb7c09b52ac6cd2efb83598c",
            "sslcom-vmc-rsa-root-ca-2024.pem" to "8f9d1b7698886782a599b48510651c66a1aa0c5ca3192097bdc68534154bd30d",
        )

        /** The bundled roots, each as its fingerprint says; one that's missing or differs fails loudly. */
        fun bundledRoots(): Set<TrustAnchor> = BUNDLED.map { (name, sha256) ->
            val bytes = MarkCertificates::class.java.getResourceAsStream("mark-roots/$name")?.use { it.readBytes() }
                ?: error("Mark certificate root $name is missing")
            val cert = parse(bytes)?.singleOrNull() ?: error("Mark certificate root $name isn't one certificate")
            val actual = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
            check(actual == sha256) { "Mark certificate root $name has SHA-256 $actual, not $sha256" }
            TrustAnchor(cert, null)
        }.toSet()

        /** [bundledRoots], or none (no logo then verifies) when one is missing or damaged: said, never the service's end. */
        fun bundledRootsOrNone(): Set<TrustAnchor> = try {
            bundledRoots()
        } catch (e: IllegalStateException) {
            System.err.println("Sender pictures: no mark certificate roots, so no logos: ${e.message}")
            emptySet()
        }

        /** The certificates in a PEM file; null when it holds anything that isn't one. */
        internal fun parse(pem: ByteArray): List<X509Certificate>? = try {
            CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem)).map { it as X509Certificate }
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: ClassCastException) {
            null
        }

        private fun eku(cert: X509Certificate): List<String> = try {
            cert.extendedKeyUsage.orEmpty()
        } catch (_: GeneralSecurityException) {
            emptyList()
        }

        /**
         * Whether a mark certificate's DNS [names] cover [domain]: a name that is the domain itself, or
         * `default._bimi.<domain>` (a name for one selector covers only that one, and Mail reads only `default`).
         * Exact names only, as the draft has it: no wildcards, and a subdomain's name never covers its parent.
         */
        fun covers(names: List<String>, domain: String): Boolean {
            val d = domain.lowercase(Locale.ROOT).removeSuffix(".")
            return names.any {
                val n = it.lowercase(Locale.ROOT).removeSuffix(".")
                n == d || n == "default._bimi.$d"
            }
        }

        /** The subject logo in [cert]'s logotype extension, unzipped; null when it has none Mail takes. */
        internal fun logo(cert: X509Certificate): ByteArray? {
            val ext = cert.getExtensionValue(LOGOTYPE) ?: return null
            return try {
                logotypeSvg(Der.read(ext)?.takeIf { it.tag == Der.OCTET_STRING }?.content ?: return null)
            } catch (_: IOException) {
                null
            }
        }

        /**
         * The SVG in a LogotypeExtn (RFC 3709, implicit tags): `subjectLogo [2] EXPLICIT LogotypeInfo`, `direct [0]
         * LogotypeData`, its images' `LogotypeDetails` (mediaType, hashes, URIs): the first `image/svg+xml` one with a
         * `data:` URL. An indirect logo (one to fetch) isn't taken.
         */
        internal fun logotypeSvg(extn: ByteArray): ByteArray? {
            val top = Der.read(extn)?.takeIf { it.tag == Der.SEQUENCE } ?: return null
            val subject = top.children()?.firstOrNull { it.tag == 0xa2 }?.children()?.singleOrNull() ?: return null
            if (subject.tag != 0xa0) return null
            val images = subject.children()?.firstOrNull { it.tag == Der.SEQUENCE }?.children() ?: return null
            for (image in images) {
                val details = image.children()?.firstOrNull()?.children() ?: continue
                val type = details.getOrNull(0)?.takeIf { it.tag == Der.IA5_STRING }?.text() ?: continue
                if (type.lowercase(Locale.ROOT) != "image/svg+xml") continue
                val uris = details.getOrNull(2)?.takeIf { it.tag == Der.SEQUENCE }?.children() ?: continue
                for (uri in uris) {
                    if (uri.tag != Der.IA5_STRING) continue
                    dataSvg(uri.text())?.let { return it }
                }
            }
            return null
        }

        /** A `data:image/svg+xml;base64,` URL's SVG, gunzipped, at most [SvgSafety.MAX_BYTES]; null otherwise. */
        internal fun dataSvg(url: String): ByteArray? {
            val comma = url.indexOf(',')
            if (comma < 0) return null
            val head = url.substring(0, comma).lowercase(Locale.ROOT).replace(" ", "")
            if (head != "data:image/svg+xml;base64") return null
            val zipped = runCatching { Base64.getMimeDecoder().decode(url.substring(comma + 1)) }.getOrNull() ?: return null
            // Compressed, as the draft has it: gzip's magic number.
            if (zipped.size < 2 || zipped[0] != 0x1f.toByte() || zipped[1] != 0x8b.toByte()) return null
            return try {
                GZIPInputStream(ByteArrayInputStream(zipped)).use { HttpsMarkFetcher.readCapped(it, SvgSafety.MAX_BYTES) }
            } catch (_: IOException) {
                null
            }
        }
    }
}

/** Just enough DER to read a logotype extension, and to take a certificate's SCTs out of it: definite lengths, low tag numbers, every bound checked. */
internal class Der private constructor(val tag: Int, val content: ByteArray) {
    fun children(): List<Der>? {
        if (tag and 0x20 == 0) return null
        val out = ArrayList<Der>()
        var at = 0
        while (at < content.size) {
            val (item, next) = readAt(content, at) ?: return null
            out += item
            at = next
            if (out.size > 1024) return null
        }
        return out
    }

    fun text(): String = String(content, Charsets.US_ASCII)

    /** The item as DER writes it, its length as short as it goes: the very bytes it was read from, in a certificate. */
    fun encoded(): ByteArray = encode(tag, content)

    companion object {
        const val SEQUENCE = 0x30
        const val OCTET_STRING = 0x04
        const val IA5_STRING = 0x16

        fun encode(tag: Int, content: ByteArray): ByteArray {
            val size = content.size
            val length = if (size < 0x80) byteArrayOf(size.toByte()) else {
                val bytes = listOf(size shr 24, size shr 16, size shr 8, size).map(Int::toByte).dropWhile { it == 0.toByte() }
                byteArrayOf((0x80 or bytes.size).toByte()) + bytes
            }
            return byteArrayOf(tag.toByte()) + length + content
        }

        /** [bytes] as one DER item, nothing after it; null when it isn't. */
        fun read(bytes: ByteArray): Der? = readAt(bytes, 0)?.takeIf { it.second == bytes.size }?.first

        private fun readAt(b: ByteArray, start: Int): Pair<Der, Int>? {
            var at = start
            if (at + 2 > b.size) return null
            val tag = b[at++].toInt() and 0xff
            if (tag and 0x1f == 0x1f) return null
            var len = b[at++].toInt() and 0xff
            if (len and 0x80 != 0) {
                val n = len and 0x7f
                if (n == 0 || n > 3 || at + n > b.size) return null
                len = 0
                repeat(n) { len = (len shl 8) or (b[at++].toInt() and 0xff) }
            }
            if (len > b.size - at) return null
            return Der(tag, b.copyOfRange(at, at + len)) to at + len
        }
    }
}
