package org.liberationdata.mail.pictures

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URI
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** BIMI and DMARC records, TXT strings as JNDI gives them, organisational domains and the logo fetcher's rules: no network. */
class BimiTest {
    @Test
    fun `a BIMI record gives its https mark certificate`() {
        assertEquals(Bimi.Record.Mark(URI("https://example.com/vmc.pem")), Bimi.record(listOf("v=BIMI1; l=https://example.com/logo.svg; a=https://example.com/vmc.pem")))
        assertEquals(Bimi.Record.Mark(URI("https://example.com/vmc.pem")), Bimi.record(listOf("some other record", "v=BIMI1;l=https://example.com/logo.svg;a=https://EXAMPLE.com/vmc.pem;")))
        assertEquals(Bimi.Record.Mark(URI("https://example.com/a%20b.pem?x=1")), Bimi.record(listOf("v=BIMI1; l=; a=https://example.com/a%20b.pem?x=1")))
    }

    @Test
    fun `a record that declines, names no mark certificate, is damaged, or isn't one alone gives no logo`() {
        assertEquals(Bimi.Record.Declined, Bimi.record(listOf("v=BIMI1; l=; a=;")))
        assertEquals(Bimi.Record.Declined, Bimi.record(listOf("v=BIMI1;")))
        // A logo with no mark certificate: only the domain's own claim.
        assertEquals(Bimi.Record.Declined, Bimi.record(listOf("v=BIMI1; l=https://example.com/logo.svg")))
        for (url in listOf(
            "http://example.com/vmc.pem", "ftp://example.com/vmc.pem", "https://user:pw@example.com/vmc.pem",
            "https://example.com:8443/vmc.pem", "https://192.0.2.1/vmc.pem", "https://[2001:db8::1]/vmc.pem", "https://localhost/vmc.pem",
            "javascript:alert(1)", "data:application/x-pem-file,x", "//example.com/vmc.pem",
        )) assertEquals(Bimi.Record.Declined, Bimi.record(listOf("v=BIMI1; l=https://example.com/logo.svg; a=$url")), url)
        assertNull(Bimi.record(listOf("v=BIMI1; l=https://example.com/a.svg", "v=BIMI1; l=https://example.com/b.svg")))
        assertNull(Bimi.record(listOf("l=https://example.com/a.svg; v=BIMI1")))
        assertNull(Bimi.record(listOf("v=BIMI1; l=https://example.com/a.svg; l=https://example.com/b.svg")))
        assertNull(Bimi.record(listOf("v=spf1 -all")))
        assertNull(Bimi.record(emptyList()))
    }

    @Test
    fun `only an enforced DMARC policy lets a logo show`() {
        assertEquals(Bimi.Policy.ENFORCED, Bimi.policy(listOf("v=DMARC1; p=reject; rua=mailto:d@example.com"), subdomain = false))
        assertEquals(Bimi.Policy.ENFORCED, Bimi.policy(listOf("v=DMARC1; p=quarantine; pct=100"), subdomain = false))
        assertEquals(Bimi.Policy.NOT_ENFORCED, Bimi.policy(listOf("v=DMARC1; p=none"), subdomain = false))
        assertEquals(Bimi.Policy.NOT_ENFORCED, Bimi.policy(listOf("v=DMARC1; p=quarantine; pct=50"), subdomain = false))
        assertEquals(Bimi.Policy.NOT_ENFORCED, Bimi.policy(listOf("v=DMARC1; p=reject; pct=x"), subdomain = false))
        // A subdomain's mail goes by sp= at the organisational domain, where it has one.
        assertEquals(Bimi.Policy.NOT_ENFORCED, Bimi.policy(listOf("v=DMARC1; p=reject; sp=none"), subdomain = true))
        assertEquals(Bimi.Policy.ENFORCED, Bimi.policy(listOf("v=DMARC1; p=none; sp=reject"), subdomain = true))
        assertEquals(Bimi.Policy.ENFORCED, Bimi.policy(listOf("v=DMARC1; p=reject"), subdomain = true))
        assertNull(Bimi.policy(listOf("v=spf1 -all"), subdomain = false))
        assertNull(Bimi.policy(listOf("v=DMARC1; p=reject", "v=DMARC1; p=none"), subdomain = false))
    }

    @Test
    fun `JNDI's TXT strings are joined as RFC 7208 joins them`() {
        assertEquals("v=BIMI1;l=https://example.com/logo.svg", joinJndiTxt("v=BIMI1;l=https://example.com/logo.svg"))
        assertEquals("v=BIMI1; l=https://example.com/logo.svg", joinJndiTxt("\"v=BIMI1; l=https://example.com/lo\" go.svg"))
        assertEquals("a\"b\\c d", joinJndiTxt("\"a\\\"b\\\\c d\""))
        assertEquals("abc", joinJndiTxt("a b c"))
        assertEquals("", joinJndiTxt("\"\""))
    }

    @Test
    fun `organisational domains follow the public suffix list, private section and exceptions included`() {
        val dir = Files.createTempDirectory("psl")
        val list = dir.resolve("public_suffix_list.dat")
        ZipOutputStream(Files.newOutputStream(list)).use { z ->
            for ((tld, rules) in mapOf(
                // As the runtime writes it: a NUL before each rule of ICANN's section.
                "com" to "\u0000com\nexample-hosting.com\n",
                "uk" to "\u0000uk\n\u0000co.uk\n",
                "ck" to "\u0000*.ck\n\u0000!www.ck\n",
            )) {
                z.putNextEntry(ZipEntry(tld)); z.write(rules.toByteArray()); z.closeEntry()
            }
        }
        val org = OrgDomains(list)
        assertEquals("example.com", org.of("example.com"))
        assertEquals("example.com", org.of("mail.news.example.com"))
        assertEquals("example.co.uk", org.of("mail.example.co.uk"))
        assertEquals("ada.example-hosting.com", org.of("www.ada.example-hosting.com"))
        assertEquals("www.ck", org.of("www.ck"))
        assertEquals("a.b.ck", org.of("x.a.b.ck"))
        // A TLD the list doesn't name: the default rule, `*`.
        assertEquals("example.test", org.of("a.example.test"))
        assertNull(org.of("co.uk"))
        assertNull(org.of("example-hosting.com"))
        assertNull(OrgDomains(dir.resolve("missing.dat")).of("mail.example.com"))
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `the Java runtime carries a public suffix list`() {
        assertEquals("example.co.uk", OrgDomains().of("mail.example.co.uk"))
    }

    @Test
    fun `mark certificates are read up to their limit, and never from this computer or the local network`() {
        assertEquals(10, HttpsMarkFetcher.readCapped(ByteArrayInputStream(ByteArray(10)), 10)?.size)
        assertNull(HttpsMarkFetcher.readCapped(ByteArrayInputStream(ByteArray(11)), 10))
        for (a in listOf("127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.1.1", "100.64.0.1", "100.100.1.1", "0.0.0.0", "::1", "fe80::1", "fd00::1", "::ffff:192.168.1.1", "224.0.0.1")) {
            assertTrue(HttpsMarkFetcher.local(InetAddress.getByName(a)), a)
        }
        // An IPv6 address that carries a local IPv4 one: NAT64 (a network's own too), 6to4, IPv4-compatible, IPv4-translated, Teredo.
        for (a in listOf("64:ff9b::a00:1", "64:ff9b::7f00:1", "2002:c0a8:101::1", "2002:7f00:1::1", "::7f00:1", "::a00:1", "::ffff:0:a00:1", "64:ff9b:1::a00:1", "2001:0:c000:201::1")) {
            assertTrue(HttpsMarkFetcher.local(InetAddress.getByName(a)), a)
        }
        for (a in listOf("192.0.2.1", "198.51.100.7", "2001:db8::1", "64:ff9b::c000:201", "2002:c000:201::1", "::ffff:0:c000:201")) assertFalse(HttpsMarkFetcher.local(InetAddress.getByName(a)), a)
        // A name that gives a local address is refused before anything is asked of it.
        val fetcher = HttpsMarkFetcher(addresses = { listOf(InetAddress.getByName("192.168.1.1")) })
        assertEquals(Fetched.Refused, fetcher.fetch(URI("https://example.com/vmc.pem")))
        assertEquals(Fetched.Refused, HttpsMarkFetcher(addresses = { error("never asked") }).fetch(URI("http://example.com/vmc.pem")))
    }
}
