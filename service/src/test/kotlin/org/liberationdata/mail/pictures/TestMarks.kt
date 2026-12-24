package org.liberationdata.mail.pictures

import java.io.ByteArrayOutputStream
import java.net.URI
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream

/**
 * A made-up mark certificate authority, made in the test: a root, an intermediate and mark certificates, written
 * with a small DER writer and signed with the JDK's own EC keys (no BouncyCastle on the test classpath). Every part
 * a check looks at can be made wrong. Its CRLs too: the intermediate's names [ROOT_CRL], each mark certificate
 * [INTER_CRL], and [crls] serves them from [served] (good, empty ones to start with), never from the network.
 */
class TestMarks(rootName: String = "Test Verified Mark Root CA") {
    private val rootKeys = keys()
    private val interKeys = keys()
    val root: X509Certificate = cert(rootName, rootName, rootKeys, rootKeys, ca = true)
    val intermediate: X509Certificate = cert("Test Verified Mark CA 1", rootName, interKeys, rootKeys, ca = true, eku = listOf(MarkCertificates.BIMI_EKU), crl = ROOT_CRL)
    val anchors: Set<TrustAnchor> = setOf(TrustAnchor(root, null))

    /** What each CRL URL gives: a test changes it. */
    val served: MutableMap<URI, Fetched> = Collections.synchronizedMap(mutableMapOf<URI, Fetched>(
        URI(ROOT_CRL) to Fetched.Got(crl(root)),
        URI(INTER_CRL) to Fetched.Got(crl(intermediate)),
    ))
    /** Every CRL URL asked for, in order. */
    val crlsFetched: MutableList<URI> = Collections.synchronizedList(mutableListOf())

    private val logKeys = keys()

    /** The one log this CA's mark certificates are in, unless a test says otherwise. */
    val logs = CtLogs(listOf(logKeys.public))

    /** This CA's CRLs, as [served]; anything else isn't there. */
    fun crls(): Crls = Crls { url -> crlsFetched += url; served[url] ?: Fetched.Refused }

    /**
     * A CRL from [issuer] (the root or the intermediate) listing [revoked], signed with [issuer]'s key unless
     * [signedByOther], current from [thisUpdate] to [nextUpdate].
     */
    fun crl(
        issuer: X509Certificate,
        revoked: List<X509Certificate> = emptyList(),
        thisUpdate: Instant = NOT_BEFORE,
        nextUpdate: Instant = NOT_AFTER,
        signedByOther: Boolean = false,
        /** An Issuing Distribution Point naming these URLs (critical, as real ones are), only for CA certificates if [onlyCaCerts]. */
        idp: List<String>? = null,
        onlyCaCerts: Boolean = false,
    ): ByteArray {
        val signer = if (signedByOther) keys() else if (issuer === root) rootKeys else interKeys
        val alg = seq(oid("1.2.840.10045.4.3.2"))
        val entries = revoked.map { seq(integer(it.serialNumber), time(thisUpdate)) }
        val tbs = seq(
            integer(BigInteger.ONE),
            alg,
            name(issuer.subjectX500Principal.name.substringAfter("CN=").substringBefore(',')),
            time(thisUpdate),
            time(nextUpdate),
            *(if (entries.isEmpty()) emptyArray() else arrayOf(seq(*entries.toTypedArray()))),
            *(if (idp == null) emptyArray() else arrayOf(tlv(0xa0, seq(issuingDistributionPoint(idp, onlyCaCerts))))),
        )
        val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(signer.private); update(tbs) }.sign()
        return seq(tbs, alg, tlv(0x03, byteArrayOf(0) + sig))
    }

    /** A mark certificate and its chain, as a PEM file; the root left out unless [withRoot]. */
    fun pem(
        names: List<String> = listOf("example.com"),
        eku: List<String> = listOf(MarkCertificates.BIMI_EKU),
        logotype: ByteArray? = logotype(),
        notBefore: Instant = NOT_BEFORE,
        notAfter: Instant = NOT_AFTER,
        issuer: X509Certificate = intermediate,
        withRoot: Boolean = false,
        crl: String? = if (issuer === root) ROOT_CRL else INTER_CRL,
        /** The SCTs in it: each as [Sct] says, by this CA's log unless it has its own. */
        scts: List<Sct>? = listOf(Sct()),
        /** Their list as it goes in the certificate, given as it should be. */
        sctList: (ByteArray) -> ByteArray = { it },
    ): ByteArray {
        val issuerKeys = if (issuer === root) rootKeys else interKeys
        val leaf = cert(
            "Example Brand", issuer.subjectX500Principal.name.substringAfter("CN=").substringBefore(','), keys(), issuerKeys,
            ca = false, eku = eku, names = names, logotype = logotype, notBefore = notBefore, notAfter = notAfter, crl = crl,
            scts = scts?.map { it.copy(log = it.log ?: logKeys) }, listed = sctList,
        )
        return pemOf(listOfNotNull(leaf, issuer.takeIf { it !== root }, root.takeIf { withRoot }))
    }

    /** An intermediate without the BIMI extended key usage, and a mark certificate it issued. */
    fun pemFromPlainIntermediate(): ByteArray {
        val plainKeys = keys()
        val plain = cert("Test Plain CA", root.subjectX500Principal.name.substringAfter("CN="), plainKeys, rootKeys, ca = true)
        val leaf = cert("Example Brand", "Test Plain CA", keys(), plainKeys, ca = false, eku = listOf(MarkCertificates.BIMI_EKU), names = listOf("example.com"), logotype = logotype())
        return pemOf(listOf(leaf, plain))
    }

    /** A log's signature that it has a certificate; each part can be made wrong. */
    data class Sct(val log: KeyPair? = null, val at: Long = NOW - 1000, val version: Int = 0, val algorithm: Int = 0x0403, val otherIssuer: Boolean = false, val changed: Boolean = false, val extensions: ByteArray = ByteArray(0), val after: ByteArray = ByteArray(0))

    companion object {
        val NOT_BEFORE: Instant = Instant.parse("2026-01-01T00:00:00Z")
        val NOT_AFTER: Instant = Instant.parse("2027-01-01T00:00:00Z")
        const val ROOT_CRL = "http://crl.example.org/root.crl"
        const val INTER_CRL = "http://crl.example.org/ca1.crl"

        /** A time all of the default certificates are valid at. */
        val NOW: Long = Instant.parse("2026-06-01T00:00:00Z").toEpochMilli()

        const val SVG = """<svg xmlns="http://www.w3.org/2000/svg" version="1.2" baseProfile="tiny-ps" viewBox="0 0 10 10"><title>Example</title><circle cx="5" cy="5" r="5" fill="#c00"/></svg>"""

        private val serial = AtomicLong(1)

        fun gzip(b: ByteArray): ByteArray = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()

        /** A data: URL of [svg], gzipped unless not [zipped]. */
        fun dataUrl(svg: ByteArray = SVG.toByteArray(), type: String = "image/svg+xml", zipped: Boolean = true): String =
            "data:$type;base64," + Base64.getEncoder().encodeToString(if (zipped) gzip(svg) else svg)

        /** A LogotypeExtn (RFC 3709) whose subject logo is [type] at [url]; [indirect] for a reference rather than the data. */
        fun logotype(url: String = dataUrl(), type: String = "image/svg+xml", indirect: Boolean = false): ByteArray {
            val details = seq(ia5(type), seq(seq(seq(oid("2.16.840.1.101.3.4.2.1")), octets(ByteArray(32)))), seq(ia5(url)))
            val info = if (indirect) tlv(0xa1, seq(seq(ia5(url)), seq(octets(ByteArray(32))))) else tlv(0xa0, seq(seq(details)))
            return seq(tlv(0xa2, info))
        }

        fun pemOf(certs: List<X509Certificate>): ByteArray = certs.joinToString("") {
            "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(it.encoded) + "\n-----END CERTIFICATE-----\n"
        }.toByteArray()

        fun keys(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        private fun cert(
            subject: String, issuer: String, keys: KeyPair, signer: KeyPair, ca: Boolean,
            eku: List<String>? = null, names: List<String> = emptyList(), logotype: ByteArray? = null,
            notBefore: Instant = Instant.parse("2025-01-01T00:00:00Z"), notAfter: Instant = Instant.parse("2035-01-01T00:00:00Z"),
            crl: String? = null, scts: List<Sct>? = null, listed: (ByteArray) -> ByteArray = { it },
        ): X509Certificate {
            val alg = seq(oid("1.2.840.10045.4.3.2"))
            val exts = buildList {
                add(ext("2.5.29.19", if (ca) seq(tlv(0x01, byteArrayOf(-1))) else seq(), critical = true))
                eku?.let { add(ext("2.5.29.37", seq(*it.map(::oid).toTypedArray()))) }
                if (names.isNotEmpty()) add(ext("2.5.29.17", seq(*names.map { tlv(0x82, it.toByteArray()) }.toTypedArray())))
                logotype?.let { add(ext(MarkCertificates.LOGOTYPE, it)) }
                // CRL Distribution Points: one point, its full name one URI.
                crl?.let { add(ext(Crls.CRL_DISTRIBUTION_POINTS, seq(seq(tlv(0xa0, tlv(0xa0, tlv(0x86, it.toByteArray()))))))) }
            }
            val number = serial.getAndIncrement()
            fun signedPart(exts: List<ByteArray>) = seq(
                tlv(0xa0, integer(BigInteger.TWO)),
                integer(BigInteger.valueOf(number)),
                alg,
                name(issuer),
                seq(time(notBefore), time(notAfter)),
                name(subject),
                keys.public.encoded,
                tlv(0xa3, seq(*exts.toTypedArray())),
            )
            // In the middle, as nothing says it comes last.
            val tbs = signedPart(if (scts == null) exts else exts.take(2) + ext(CtLogs.SCT_LIST, octets(listed(sctList(scts, signedPart(exts), signer)))) + exts.drop(2))
            val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(signer.private); update(tbs) }.sign()
            val der = seq(tbs, alg, tlv(0x03, byteArrayOf(0) + sig))
            return CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        }

        /** [b] after its length, in two bytes. */
        fun block(b: ByteArray) = byteArrayOf((b.size shr 8).toByte(), b.size.toByte()) + b

        /** A SignedCertificateTimestampList: [scts], each signed over [entry], the certificate without them. */
        private fun sctList(scts: List<Sct>, entry: ByteArray, issuer: KeyPair): ByteArray {
            fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
            return block(scts.fold(ByteArray(0)) { all, s ->
                val signed = CtLogs.signedPart(s.at, sha((if (s.otherIssuer) keys() else issuer).public.encoded), if (s.changed) entry + 0 else entry, s.extensions)
                val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(s.log!!.private); update(signed) }.sign()
                val time = java.nio.ByteBuffer.allocate(8).putLong(s.at).array()
                all + block(byteArrayOf(s.version.toByte()) + sha(s.log!!.public.encoded) + time + block(s.extensions) + byteArrayOf((s.algorithm shr 8).toByte(), s.algorithm.toByte()) + block(sig) + s.after)
            })
        }

        private fun issuingDistributionPoint(urls: List<String>, onlyCaCerts: Boolean): ByteArray {
            val names = tlv(0xa0, tlv(0xa0, urls.fold(ByteArray(0)) { a, u -> a + tlv(0x86, u.toByteArray()) }))
            val value = if (onlyCaCerts) seq(names, tlv(0x82, byteArrayOf(-1))) else seq(names)
            return ext(Crls.ISSUING_DISTRIBUTION_POINT, value, critical = true)
        }

        private fun ext(id: String, value: ByteArray, critical: Boolean = false) =
            if (critical) seq(oid(id), tlv(0x01, byteArrayOf(-1)), octets(value)) else seq(oid(id), octets(value))

        private fun name(cn: String) = seq(tlv(0x31, seq(oid("2.5.4.3"), tlv(0x0c, cn.toByteArray()))))

        private fun time(t: Instant) = tlv(0x17, DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC).format(t).toByteArray())

        fun tlv(tag: Int, content: ByteArray): ByteArray {
            val len = content.size
            val head = when {
                len < 0x80 -> byteArrayOf(len.toByte())
                len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
                len < 0x10000 -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), len.toByte())
                else -> byteArrayOf(0x83.toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte())
            }
            return byteArrayOf(tag.toByte()) + head + content
        }

        fun seq(vararg items: ByteArray) = tlv(0x30, items.fold(ByteArray(0)) { a, b -> a + b })
        private fun ia5(s: String) = tlv(0x16, s.toByteArray(Charsets.US_ASCII))
        private fun octets(b: ByteArray) = tlv(0x04, b)
        private fun integer(n: BigInteger) = tlv(0x02, n.toByteArray())

        fun oid(dotted: String): ByteArray {
            val parts = dotted.split('.').map { it.toLong() }
            val out = ByteArrayOutputStream()
            out.write((parts[0] * 40 + parts[1]).toInt())
            for (p in parts.drop(2)) {
                val bytes = ArrayList<Int>()
                var v = p
                bytes += (v and 0x7f).toInt()
                v = v shr 7
                while (v > 0) {
                    bytes += ((v and 0x7f) or 0x80).toInt()
                    v = v shr 7
                }
                bytes.reversed().forEach(out::write)
            }
            return tlv(0x06, out.toByteArray())
        }
    }
}
