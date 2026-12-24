package org.liberationdata.mail.pictures

import java.net.URI
import java.security.cert.TrustAnchor
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Mark certificates from a test CA made in the test, and three real ones as published, with the bundled roots: no network. */
class MarkCertificatesTest {
    private val ca = TestMarks()
    private val marks = MarkCertificates(ca.anchors, ca.crls(), ca.logs, clock = { TestMarks.NOW })

    /** Refused, for the [why] expected: so each test fails its own check, not an earlier one. */
    private fun refused(why: String, pem: ByteArray, domain: String = "example.com", with: MarkCertificates = marks) {
        val r = with.verify(pem, domain)
        assertIs<MarkCertificates.Result.Refused>(r, "should be refused")
        assertTrue(why in r.reason, "refused for ${r.reason}, not $why")
    }

    @Test
    fun `a mark certificate that chains to a trusted root gives the logo inside it`() {
        val r = marks.verify(ca.pem(), "example.com")
        assertIs<MarkCertificates.Result.Verified>(r)
        assertContentEquals(TestMarks.SVG.toByteArray(), r.svg)
        // The root may be in the file too, and the chain in any order.
        assertIs<MarkCertificates.Result.Verified>(marks.verify(ca.pem(withRoot = true), "example.com"))
        val (leaf, inter) = MarkCertificates.parse(ca.pem())!!
        assertIs<MarkCertificates.Result.Verified>(marks.verify(TestMarks.pemOf(listOf(inter, leaf)), "example.com"))
        // A name for the default selector covers the domain.
        assertIs<MarkCertificates.Result.Verified>(marks.verify(ca.pem(names = listOf("default._bimi.example.com")), "example.com"))
    }

    @Test
    fun `the wrong extended key usage, or an issuing CA not for marks - refused`() {
        refused("0 mark certificates", ca.pem(eku = listOf("1.3.6.1.5.5.7.3.1")))
        refused("0 mark certificates", ca.pem(eku = emptyList()))
        refused("issuing CA", ca.pemFromPlainIntermediate())
        // Issued by the root itself, which has no BIMI extended key usage.
        refused("issuing CA", ca.pem(issuer = ca.root))
    }

    @Test
    fun `expired or not yet valid - refused`() {
        refused("not valid now", ca.pem(notAfter = Instant.ofEpochMilli(TestMarks.NOW - 1000)))
        refused("not valid now", ca.pem(notBefore = Instant.ofEpochMilli(TestMarks.NOW + 1000)))
        val later = MarkCertificates(ca.anchors, ca.crls(), ca.logs, clock = { TestMarks.NOT_AFTER.toEpochMilli() + 1 })
        refused("not valid now", ca.pem(), with = later)
    }

    @Test
    fun `names that don't cover the record's domain - refused`() {
        refused("not for", ca.pem(names = listOf("example.net")))
        refused("not for", ca.pem(names = listOf("mail.example.com")))
        refused("not for", ca.pem(names = listOf("*.example.com")))
        refused("not for", ca.pem(names = listOf("other._bimi.example.com")))
        refused("not for", ca.pem(names = emptyList()))
        // The record was found at the organisational domain: a certificate for it covers it, not for a subdomain.
        assertIs<MarkCertificates.Result.Verified>(marks.verify(ca.pem(names = listOf("example.com")), "EXAMPLE.com"))
        refused("not for", ca.pem(names = listOf("example.com")), domain = "mail.example.com")
    }

    @Test
    fun `a chain to a root Mail doesn't trust - refused`() {
        val other = TestMarks("Some Other Root")
        refused("no chain", other.pem())
        refused("no chain", other.pem(withRoot = true))
    }

    @Test
    fun `a lookalike domain with its own valid-looking chain, root named as the trusted one - refused`() {
        // Every name as the real CA's, every check but the keys passed: a DMARC-enforcing lookalike can make this.
        val fake = TestMarks()
        val pem = fake.pem(names = listOf("examp1e.com"), withRoot = true)
        MarkCertificates(fake.anchors, fake.crls(), fake.logs, clock = { TestMarks.NOW }).verify(pem, "examp1e.com").let { assertIs<MarkCertificates.Result.Verified>(it, "$it") }
        refused("no chain", pem, domain = "examp1e.com")
    }

    @Test
    fun `no logo, a logo that isn't SVG, isn't zipped, isn't in the certificate, or is too large - refused`() {
        refused("no SVG logo", ca.pem(logotype = null))
        refused("no SVG logo", ca.pem(logotype = TestMarks.logotype(TestMarks.dataUrl(type = "image/png"), type = "image/png")))
        refused("no SVG logo", ca.pem(logotype = TestMarks.logotype(TestMarks.dataUrl(), type = "image/png")))
        refused("no SVG logo", ca.pem(logotype = TestMarks.logotype(TestMarks.dataUrl(zipped = false))))
        refused("no SVG logo", ca.pem(logotype = TestMarks.logotype("https://example.com/logo.svg")))
        refused("no SVG logo", ca.pem(logotype = TestMarks.logotype(TestMarks.dataUrl(), indirect = true)))
        refused("no SVG logo", ca.pem(logotype = byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x00)))
        // Zipped small, unzipped over the limit.
        val huge = ("<svg xmlns=\"http://www.w3.org/2000/svg\">" + " ".repeat(SvgSafety.MAX_BYTES) + "</svg>").toByteArray()
        refused("no SVG logo", ca.pem(logotype = TestMarks.logotype(TestMarks.dataUrl(huge))))
    }

    @Test
    fun `in no Certificate Transparency log Mail knows - refused`() {
        val why = "Certificate Transparency"
        val sct = TestMarks.Sct()
        refused(why, ca.pem(scts = null))
        refused(why, ca.pem(scts = emptyList()))
        refused(why, ca.pem(scts = listOf(sct.copy(log = TestMarks.keys()))))
        refused(why, ca.pem(scts = listOf(sct.copy(at = TestMarks.NOW + 1000))))
        refused(why, ca.pem(scts = listOf(sct.copy(version = 1))))
        refused(why, ca.pem(scts = listOf(sct.copy(algorithm = 0x0401))))
        // Signed for the same certificate from another issuer, and for another certificate.
        refused(why, ca.pem(scts = listOf(sct.copy(otherIssuer = true))))
        refused(why, ca.pem(scts = listOf(sct.copy(changed = true))))
        // The real log's key isn't this CA's.
        refused(why, ca.pem(), with = MarkCertificates(ca.anchors, ca.crls(), clock = { TestMarks.NOW }))
        refused(why, ca.pem(scts = listOf(sct.copy(after = byteArrayOf(0)))))
        // Refused for that, no CRL was asked for.
        assertEquals(emptyList(), ca.crlsFetched)
        // One with extensions, which the log signs too, as newer kinds of log give.
        assertIs<MarkCertificates.Result.Verified>(marks.verify(ca.pem(scts = listOf(sct.copy(extensions = byteArrayOf(0, 0, 5, 1, 2, 3, 4, 5)))), "example.com"))
        // One good one is enough, whatever is beside it.
        val good = ca.pem(scts = listOf(sct.copy(log = TestMarks.keys()), sct.copy(changed = true), sct))
        assertIs<MarkCertificates.Result.Verified>(marks.verify(good, "example.com"))
    }

    @Test
    fun `a list of SCTs cut short is none, never an error`() {
        val why = "Certificate Transparency"
        for (list in listOf(ByteArray(0), byteArrayOf(0), byteArrayOf(0, 0), byteArrayOf(0, 1), byteArrayOf(0, 1, 0))) refused(why, ca.pem(sctList = { list }))
        // A good SCT, cut at every length but the last few (a signature's length varies by a byte or two), its lengths saying so.
        var whole = 0
        ca.pem(sctList = { l -> whole = l.size - 4; l })
        assertTrue(whole > 100)
        for (n in 0 until whole - 8) refused(why, ca.pem(sctList = { l -> TestMarks.block(TestMarks.block(l.copyOfRange(4, 4 + n))) }))
        // One like that beside a good one doesn't spoil it.
        assertIs<MarkCertificates.Result.Verified>(marks.verify(ca.pem(sctList = { l -> TestMarks.block(TestMarks.block(byteArrayOf(0)) + l.copyOfRange(2, l.size)) }), "example.com"))
    }

    @Test
    fun `a damaged list of SCTs is none, never an error`() {
        val leaf = MarkCertificates.parse(ca.pem())!!.first().encoded
        var read = 0
        val at = leaf.indices.first { i -> i + 12 <= leaf.size && leaf.copyOfRange(i, i + 12).contentEquals(TestMarks.oid(CtLogs.SCT_LIST)) } + 12
        // Each byte of the extension after its name turned over: read as it is, whatever its signature says.
        for (i in at until at + 130) {
            val bad = leaf.copyOf().also { it[i] = (it[i].toInt() xor 0xff).toByte() }
            val cert = runCatching { java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(bad.inputStream()) as java.security.cert.X509Certificate }.getOrNull() ?: continue
            read++
            assertFalse(ca.logs.has(cert, ca.intermediate, TestMarks.NOW), "byte ${i - at}")
        }
        assertTrue(read > 100, "$read read")
    }

    @Test
    fun `a file that isn't one mark certificate and its chain - refused`() {
        refused("certificates", "not a certificate".toByteArray())
        refused("0 certificates", ByteArray(0))
        val (leaf, inter) = MarkCertificates.parse(ca.pem())!!
        val (leaf2, _) = MarkCertificates.parse(ca.pem())!!
        refused("2 mark certificates", TestMarks.pemOf(listOf(leaf, leaf2, inter)))
        refused("0 mark certificates", TestMarks.pemOf(listOf(inter)))
        refused("no chain", TestMarks.pemOf(listOf(leaf)))
        refused("7 certificates", TestMarks.pemOf(List(MarkCertificates.MAX_CERTIFICATES) { inter } + leaf))
    }

    private fun unchecked(why: String, pem: ByteArray = ca.pem(), with: MarkCertificates = marks) {
        val r = with.verify(pem, "example.com")
        assertIs<MarkCertificates.Result.Unchecked>(r, "should be unchecked")
        assertTrue(why in r.reason, "unchecked for ${r.reason}, not $why")
    }

    @Test
    fun `a revoked mark certificate - refused`() {
        val pem = ca.pem()
        val leaf = MarkCertificates.parse(pem)!!.first()
        assertIs<MarkCertificates.Result.Verified>(marks.verify(pem, "example.com"))
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate, revoked = listOf(leaf), thisUpdate = TestMarks.NOT_BEFORE.plusSeconds(1)))
        // A fresh checker: the one above kept the CRL it had until its nextUpdate.
        refused("revoked", pem, with = MarkCertificates(ca.anchors, ca.crls(), ca.logs, clock = { TestMarks.NOW }))
        // Another certificate of the same CA isn't.
        assertIs<MarkCertificates.Result.Verified>(MarkCertificates(ca.anchors, ca.crls(), ca.logs, clock = { TestMarks.NOW }).verify(ca.pem(), "example.com"))
    }

    @Test
    fun `a revoked issuing CA - refused`() {
        ca.served[URI(TestMarks.ROOT_CRL)] = Fetched.Got(ca.crl(ca.root, revoked = listOf(ca.intermediate)))
        refused("revoked", ca.pem())
    }

    @Test
    fun `a CRL signed by another key, from another issuer, stale, or not yet issued - unchecked`() {
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate, signedByOther = true))
        unchecked("no current CRL")
        // The root's own CRL, signed with its key, where the intermediate's should be.
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.root))
        unchecked("no current CRL")
        val stale = TestMarks.NOW - 1000
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate, thisUpdate = TestMarks.NOT_BEFORE, nextUpdate = java.time.Instant.ofEpochMilli(stale)))
        unchecked("no current CRL")
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate, thisUpdate = java.time.Instant.ofEpochMilli(TestMarks.NOW + 3600_000)))
        unchecked("no current CRL")
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got("not a CRL".toByteArray())
        unchecked("no current CRL")
        // A stale root CRL: the intermediate's status is unknown.
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate))
        ca.served[URI(TestMarks.ROOT_CRL)] = Fetched.Got(ca.crl(ca.root, nextUpdate = java.time.Instant.ofEpochMilli(stale)))
        unchecked("no current CRL")
    }

    @Test
    fun `a CRL whose Issuing Distribution Point is for another list - unchecked`() {
        // The CA's own narrower list, signed just as well, standing in for the one the certificate names.
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate, idp = listOf("http://crl.example.org/other.crl")))
        unchecked("doesn't cover")
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate, idp = listOf(TestMarks.INTER_CRL), onlyCaCerts = true))
        unchecked("doesn't cover")
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate, idp = listOf("http://crl.example.org/other.crl", TestMarks.INTER_CRL)))
        assertIs<MarkCertificates.Result.Verified>(MarkCertificates(ca.anchors, ca.crls(), ca.logs, clock = { TestMarks.NOW }).verify(ca.pem(), "example.com"))
        // The root's list for CAs only covers the intermediate.
        ca.served[URI(TestMarks.ROOT_CRL)] = Fetched.Got(ca.crl(ca.root, idp = listOf(TestMarks.ROOT_CRL), onlyCaCerts = true))
        assertIs<MarkCertificates.Result.Verified>(MarkCertificates(ca.anchors, ca.crls(), ca.logs, clock = { TestMarks.NOW }).verify(ca.pem(), "example.com"))
    }

    @Test
    fun `a CRL that can't be fetched - unchecked, and fetched again next time`() {
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Failed
        unchecked("no current CRL")
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate))
        assertIs<MarkCertificates.Result.Verified>(marks.verify(ca.pem(), "example.com"))
    }

    @Test
    fun `a good CRL is kept until its nextUpdate, then fetched again`() {
        val now = java.util.concurrent.atomic.AtomicLong(TestMarks.NOW)
        val crls = ca.crls()
        val checker = MarkCertificates(ca.anchors, crls, ca.logs, clock = { now.get() })
        val soon = java.time.Instant.ofEpochMilli(TestMarks.NOW + 3600_000)
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate, nextUpdate = soon))
        assertIs<MarkCertificates.Result.Verified>(checker.verify(ca.pem(), "example.com"))
        assertIs<MarkCertificates.Result.Verified>(checker.verify(ca.pem(), "example.com"))
        assertEquals(1, ca.crlsFetched.count { it == URI(TestMarks.INTER_CRL) })
        now.set(soon.toEpochMilli() + 1)
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate))
        assertIs<MarkCertificates.Result.Verified>(checker.verify(ca.pem(), "example.com"))
        assertEquals(2, ca.crlsFetched.count { it == URI(TestMarks.INTER_CRL) })
    }

    @Test
    fun `a certificate with no CRL Mail can fetch - refused, nothing fetched`() {
        refused("no CRL", ca.pem(crl = null))
        refused("no CRL", ca.pem(crl = "https://crl.example.org/ca1.crl"))
        refused("no CRL", ca.pem(crl = "http://192.0.2.1/ca1.crl"))
        refused("no CRL", ca.pem(crl = "http://crl.example.org:8080/ca1.crl"))
        assertEquals(emptyList(), ca.crlsFetched)
    }

    @Test
    fun `a certificate refused anyway fetches no CRL`() {
        refused("not for", ca.pem(names = listOf("example.net")))
        assertEquals(emptyList(), ca.crlsFetched)
    }

    @Test
    fun `names cover a domain exactly`() {
        assertTrue(MarkCertificates.covers(listOf("Example.COM."), "example.com"))
        assertTrue(MarkCertificates.covers(listOf("default._bimi.example.com"), "example.com"))
        assertFalse(MarkCertificates.covers(listOf("selector._bimi.example.com"), "example.com"))
        assertFalse(MarkCertificates.covers(listOf("example.com.evil.net", "xample.com"), "example.com"))
    }

    @Test
    fun `the bundled roots are the five mark certificate roots, each as its fingerprint says`() {
        val roots = MarkCertificates.bundledRoots()
        assertEquals(5, roots.size)
        assertEquals(
            setOf(
                "DigiCert Verified Mark Root CA", "GlobalSign Verified Mark Root R42", "GoDaddy Verified Mark Root CA - VMCR1",
                "SSL.com VMC ECC Root CA 2024", "SSL.com VMC RSA Root CA 2024",
            ),
            roots.map { it.trustedCert.subjectX500Principal.name.substringAfter("CN=").substringBefore(",") }.toSet(),
        )
    }

    @Test
    fun `real mark certificates, as their domains publish them, verify against the bundled roots`() {
        // Fetched once from each domain's a= (2026-12-18): DigiCert and GlobalSign VMCs, an SSL.com CMC (prior use mark).
        // Their CAs' CRLs fetched the same day from the URLs in them (real-marks/crls/, named as in the URL).
        val asked = mutableListOf<URI>()
        val realCrls = Crls { url ->
            asked += url
            javaClass.getResourceAsStream("real-marks/crls/" + url.path.substringAfterLast('/'))?.use { Fetched.Got(it.readBytes()) } ?: Fetched.Refused
        }
        val real = MarkCertificates(crls = realCrls, clock = { Instant.parse("2026-12-18T12:00:00Z").toEpochMilli() })
        for (domain in listOf("cnn.com", "globalsign.com", "ssl.com")) {
            val pem = javaClass.getResourceAsStream("real-marks/$domain.pem")!!.readBytes()
            val r = real.verify(pem, domain)
            assertIs<MarkCertificates.Result.Verified>(r, "$domain: $r")
            assertNotNull(SvgSafety.sanitise(r.svg), domain)
            // Not for another domain, and not with only a test CA trusted.
            assertIs<MarkCertificates.Result.Refused>(real.verify(pem, "examp1e.com"))
            assertIs<MarkCertificates.Result.Refused>(marks.verify(pem, domain))
        }
        // Each CA's CRL, the mark certificate's and its issuing CA's, over http://: DigiCert's first of its two.
        assertEquals(
            setOf(
                "http://crl3.digicert.com/DigiCertVerifiedMarkRSA4096SHA2562021CA1.crl", "http://crl3.digicert.com/DigiCertVerifiedMarkRootCA.crl",
                "http://crl.globalsign.com/gsgccr42verifiedmarkca2023.crl", "http://crl.globalsign.com/gsverifiedmarkrootr42.crl",
                "http://crls.ssl.com/SSL.com-VMC-I-R1.crl", "http://crls.ssl.com/SSL.com-VMC-Root-2024-RSA.crl",
            ),
            asked.map { it.toString() }.toSet(),
        )
        // An empty trust set trusts nothing.
        assertIs<MarkCertificates.Result.Refused>(MarkCertificates(emptySet<TrustAnchor>(), ca.crls(), ca.logs).verify(ca.pem(), "example.com"))
    }

    @Test
    fun `DER that runs past its end is no logo`() {
        assertNull(MarkCertificates.logotypeSvg(byteArrayOf(0x30, 0x7f, 0x00)))
        assertNull(MarkCertificates.logotypeSvg(byteArrayOf(0x30, 0x84.toByte(), 0x7f, 0x7f, 0x7f, 0x7f)))
        assertNull(MarkCertificates.logotypeSvg(ByteArray(0)))
    }
}
