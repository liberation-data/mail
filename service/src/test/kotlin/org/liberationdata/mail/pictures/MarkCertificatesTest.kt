package org.liberationdata.mail.pictures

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
    private val marks = MarkCertificates(ca.anchors, clock = { TestMarks.NOW })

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
        val later = MarkCertificates(ca.anchors, clock = { TestMarks.NOT_AFTER.toEpochMilli() + 1 })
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
        assertIs<MarkCertificates.Result.Verified>(MarkCertificates(fake.anchors, clock = { TestMarks.NOW }).verify(pem, "examp1e.com"))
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
        val real = MarkCertificates(clock = { Instant.parse("2026-12-15T00:00:00Z").toEpochMilli() })
        for (domain in listOf("cnn.com", "globalsign.com", "ssl.com")) {
            val pem = javaClass.getResourceAsStream("real-marks/$domain.pem")!!.readBytes()
            val r = real.verify(pem, domain)
            assertIs<MarkCertificates.Result.Verified>(r, "$domain: $r")
            assertNotNull(SvgSafety.sanitise(r.svg), domain)
            // Not for another domain, and not with only a test CA trusted.
            assertIs<MarkCertificates.Result.Refused>(real.verify(pem, "examp1e.com"))
            assertIs<MarkCertificates.Result.Refused>(marks.verify(pem, domain))
        }
        // An empty trust set trusts nothing.
        assertIs<MarkCertificates.Result.Refused>(MarkCertificates(emptySet<TrustAnchor>()).verify(ca.pem(), "example.com"))
    }

    @Test
    fun `DER that runs past its end is no logo`() {
        assertNull(MarkCertificates.logotypeSvg(byteArrayOf(0x30, 0x7f, 0x00)))
        assertNull(MarkCertificates.logotypeSvg(byteArrayOf(0x30, 0x84.toByte(), 0x7f, 0x7f, 0x7f, 0x7f)))
        assertNull(MarkCertificates.logotypeSvg(ByteArray(0)))
    }
}
