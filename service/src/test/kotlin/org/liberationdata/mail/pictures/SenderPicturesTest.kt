package org.liberationdata.mail.pictures

import org.liberationdata.mail.accounts.diskFull
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.URI
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Senders' pictures looked up after a sync round, from made-up DNS, a test CA and a made-up server: never the network. */
class SenderPicturesTest {
    private val dir = Files.createTempDirectory("pictures-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val files = ContentFiles(dir)
    private val ada = Ids.account("ada@example.org")
    private val bob = Ids.account("bob@example.org")
    private val on = AtomicBoolean(true)

    private val logo = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"><circle cx="5" cy="5" r="5" fill="#c00" onload="x()"/></svg>"""

    /** The mark certificate authority these tests trust, made in the test; the clock starts where its certificates are valid. */
    private val ca = TestMarks()
    private val now = AtomicLong(TestMarks.NOW)
    private fun mark(vararg names: String, svg: String = logo) = ca.pem(names = names.toList(), logotype = TestMarks.logotype(TestMarks.dataUrl(svg.toByteArray())))

    /**
     * The DNS every test sees: example.com has an enforced policy, an `l=` logo and a mark certificate; example.net
     * declines; example.info isn't enforced; example.biz has an `l=` logo but no mark certificate.
     */
    private val records = mutableMapOf<String, TxtAnswer>(
        "_dmarc.example.com" to TxtAnswer.Found(listOf("v=DMARC1; p=reject")),
        "default._bimi.example.com" to TxtAnswer.Found(listOf("v=BIMI1; l=https://example.com/logo.svg; a=https://example.com/vmc.pem")),
        "_dmarc.example.net" to TxtAnswer.Found(listOf("v=DMARC1; p=quarantine")),
        "default._bimi.example.net" to TxtAnswer.Found(listOf("v=BIMI1; l=; a=")),
        "_dmarc.example.info" to TxtAnswer.Found(listOf("v=DMARC1; p=none")),
        "default._bimi.example.info" to TxtAnswer.Found(listOf("v=BIMI1; l=https://example.info/logo.svg; a=https://example.info/vmc.pem")),
        "_dmarc.example.biz" to TxtAnswer.Found(listOf("v=DMARC1; p=reject")),
        "default._bimi.example.biz" to TxtAnswer.Found(listOf("v=BIMI1; l=https://example.biz/logo.svg")),
    )
    private val asked = Collections.synchronizedList(mutableListOf<String>())
    private val fetched = Collections.synchronizedList(mutableListOf<URI>())
    private val dns = TxtResolver { name -> asked += name; records[name] ?: TxtAnswer.None }
    private var serve: (URI) -> Fetched = { Fetched.Got(mark("example.com")) }
    private val marks = MarkFetcher { url -> fetched += url; serve(url) }
    private val certificates = MarkCertificates(ca.anchors, ca.crls(), ca.logs, clock = { now.get() })
    private val pictures = SenderPictures(store, files, enabled = { on.get() }, dns = dns, marks = marks, clock = { now.get() }, certificates = certificates, log = {})

    init {
        for ((acct, email) in listOf(ada to "ada@example.org", bob to "bob@example.org")) {
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = email))
        }
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        store.close()
        dir.toFile().deleteRecursively()
    }

    private fun mail(acct: String, id: String, from: String, auth: String?) = store.saveFetched(acct, listOf(Mapping.parse(acct,
        GmailMessage(id, "t$id", listOf("INBOX"), "s", now.get(), 1, "text/plain", mapOf("from" to from, "subject" to "Hi"), authResults = auth),
    )))

    private fun pass(domain: String) = "mx.google.com; dmarc=pass (p=REJECT) header.from=$domain"

    @Test
    fun `a logo whose file is gone is looked up again in the next round, not when it would have expired`() {
        mail(ada, "m1", "News <news@example.com>", pass("example.com"))
        assertEquals(1, pictures.refresh(ada))
        assertEquals(0, pictures.refresh(ada))
        val file = dir.resolve(store.pictures(ada).single().file!!)
        Files.delete(file)
        assertEquals(1, pictures.refresh(ada))
        assertTrue(Files.exists(file))
    }

    @Test
    fun `a lookup that got no answer is told from a domain without a logo`() {
        records["_dmarc.example.com"] = TxtAnswer.Failed
        for (a in listOf(ada, bob)) mail(a, "m1", "News <news@example.com>", pass("example.com"))
        mail(ada, "m2", "Shop <shop@example.net>", pass("example.net"))
        pictures.refresh(ada)
        assertEquals(mapOf("example.com" to true, "example.net" to null), store.pictures(ada).associate { it.domain to it.failed })
        // Another account's, copied, says so too.
        pictures.refresh(bob)
        assertEquals(true, store.pictures(bob).single().failed)
    }

    @Test
    fun `a domain's logo is looked up once, made safe, and kept with the account`() {
        mail(ada, "m1", "News <news@example.com>", pass("example.com"))
        mail(ada, "m2", "Billing <billing@example.com>", pass("example.com"))
        assertEquals(1, pictures.refresh(ada))
        // The mark certificate is fetched, never the l= logo: the logo shown is the certificate's.
        assertEquals(listOf(URI("https://example.com/vmc.pem")), fetched)
        val p = store.pictures(ada).single()
        assertEquals("example.com", p.domain)
        val svg = Files.readString(files.file(p.file!!)!!)
        assertTrue("circle" in svg && "onload" !in svg, svg)
        assertEquals(SenderPictures.hash(svg.toByteArray()), p.hash)
        assertEquals(now.get() + SenderPictures.LOGO_MILLIS, p.expiresAt)
        // Fresh: not asked again, however often the sync runs.
        assertEquals(0, pictures.refresh(ada))
        assertEquals(1, fetched.size)
        // A week on, it is (the certificate still valid then).
        now.addAndGet(SenderPictures.LOGO_MILLIS + 1)
        assertEquals(1, pictures.refresh(ada))
        assertEquals(2, fetched.size)
    }

    @Test
    fun `a logo found is told to an open window as its threads changed, once, and a domain without one isn't`() {
        mail(ada, "m1", "News <news@example.com>", pass("example.com"))
        mail(ada, "m2", "News <news@example.net>", pass("example.net"))
        mail(bob, "m3", "News <news@example.com>", pass("example.com"))
        val told = mutableListOf<Pair<Changes.Kind, Set<String>>>()
        store.changes.listen { kind, ids -> told += kind to ids }
        pictures.refresh(ada)
        assertEquals(listOf(Changes.Kind.CONTENT to store.messages(listOf(Ids.message(ada, "m1"))).map { it.threadId }.toSet()), told)
        // Looked up again a week on, the same logo: nothing changed.
        now.addAndGet(SenderPictures.LOGO_MILLIS + 1)
        pictures.refresh(ada)
        assertEquals(1, told.size)
    }

    @Test
    fun `mail without a pass is never looked up`() {
        mail(ada, "m1", "News <news@example.com>", null)
        mail(ada, "m2", "News <news@example.com>", "mx.google.com; dmarc=fail header.from=example.com")
        mail(ada, "m3", "News <news@example.com>", "mx.example.net; dmarc=pass header.from=example.com")
        assertEquals(0, pictures.refresh(ada))
        assertTrue(asked.isEmpty() && fetched.isEmpty())
    }

    @Test
    fun `no enforced policy, a declined record or none - no logo, and asked again a day later`() {
        mail(ada, "m1", "a@example.net", pass("example.net"))
        mail(ada, "m2", "a@example.info", pass("example.info"))
        mail(ada, "m3", "a@example.org", pass("example.org"))
        assertEquals(3, pictures.refresh(ada))
        assertTrue(fetched.isEmpty(), "nothing fetched: $fetched")
        assertTrue(store.pictures(ada).all { it.hash == null && it.file == null && it.expiresAt == now.get() + SenderPictures.NONE_MILLIS })
        // example.info's policy isn't enforced, so its BIMI record is never even read.
        assertTrue("default._bimi.example.info" !in asked, "$asked")
        now.addAndGet(SenderPictures.NONE_MILLIS + 1)
        assertEquals(3, pictures.refresh(ada))
    }

    @Test
    fun `a subdomain uses its organisational domain's records`() {
        mail(ada, "m1", "a@mail.example.com", pass("mail.example.com"))
        assertEquals(1, pictures.refresh(ada))
        assertEquals(listOf("_dmarc.mail.example.com", "_dmarc.example.com", "default._bimi.mail.example.com", "default._bimi.example.com"), asked)
        assertNotNull(store.pictures(ada).single().hash)
    }

    @Test
    fun `no answer is asked again within the hour, and a bad logo is no logo`() {
        records["_dmarc.example.com"] = TxtAnswer.Failed
        mail(ada, "m1", "a@example.com", pass("example.com"))
        pictures.refresh(ada)
        assertEquals(now.get() + SenderPictures.FAILED_MILLIS, store.pictures(ada).single().expiresAt)
        records["_dmarc.example.com"] = TxtAnswer.Found(listOf("v=DMARC1; p=reject"))
        serve = { Fetched.Got(mark("example.com", svg = "<!DOCTYPE svg [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><svg/>")) }
        now.addAndGet(SenderPictures.FAILED_MILLIS + 1)
        pictures.refresh(ada)
        val p = store.pictures(ada).single()
        assertNull(p.hash)
        assertEquals(now.get() + SenderPictures.NONE_MILLIS, p.expiresAt)
    }

    @Test
    fun `another account's fresh lookup is used rather than asking again`() {
        mail(ada, "m1", "a@example.com", pass("example.com"))
        mail(bob, "m1", "a@example.com", pass("example.com"))
        pictures.refresh(ada)
        val before = asked.size
        assertEquals(1, pictures.refresh(bob))
        assertEquals(before, asked.size)
        assertEquals(1, fetched.size)
        val (a, b) = store.pictures(ada).single() to store.pictures(bob).single()
        assertEquals(a.hash, b.hash)
        assertTrue(a.file != b.file, "each account's own file")
    }

    @Test
    fun `turned off, nothing is looked up, and what was kept is forgotten`() {
        mail(ada, "m1", "a@example.com", pass("example.com"))
        on.set(false)
        assertEquals(0, pictures.refresh(ada))
        assertTrue(asked.isEmpty() && fetched.isEmpty())
        on.set(true)
        pictures.refresh(ada)
        val file = files.file(store.pictures(ada).single().file!!)!!
        on.set(false)
        pictures.forgetAll()
        assertTrue(store.pictures(ada).isEmpty())
        assertTrue(!Files.exists(file))
        // Turned off mid-lookup: what it found isn't kept.
        on.set(true)
        serve = { on.set(false); Fetched.Got(mark("example.com")) }
        pictures.refresh(ada)
        assertTrue(store.pictures(ada).isEmpty())
    }

    @Test
    fun `what was left as it was being turned off goes at the next round, and one file that can't be deleted keeps none of the others`() {
        mail(ada, "m1", "a@example.com", pass("example.com"))
        mail(bob, "m1", "a@example.com", pass("example.com"))
        fun kept() = listOf(ada, bob).onEach { pictures.refresh(it) }.map { files.root.resolve(store.pictures(it).single().file!!) }
        val first = kept()
        on.set(false)
        pictures.refresh(bob)
        assertTrue(listOf(ada, bob).all { store.pictures(it).isEmpty() } && first.none(Files::exists))
        // On again and off, a folder with something in it where a file was: it can't be deleted.
        for (stuck in 0..1) {
            on.set(true)
            val files = kept()
            Files.delete(files[stuck])
            Files.createDirectories(files[stuck].resolve("in it"))
            on.set(false)
            pictures.forgetAll()
            assertTrue(!Files.exists(files[1 - stuck]))
            assertTrue(listOf(ada, bob).all { store.pictures(it).isEmpty() })
            files[stuck].toFile().deleteRecursively()
        }
        // What came since the last time they went goes at the next round too.
        on.set(true)
        val last = kept()
        on.set(false)
        // While the store fails they stay, to be tried again.
        diskFull(dir, true)
        assertTrue(runCatching { pictures.forgetAll() }.isFailure && runCatching { pictures.refresh(ada) }.isFailure && last.all(Files::exists))
        diskFull(dir, false)
        pictures.refresh(ada)
        assertTrue(listOf(ada, bob).all { store.pictures(it).isEmpty() } && last.none(Files::exists))
    }

    @Test
    fun `signing out takes the account's pictures with it`() {
        mail(ada, "m1", "a@example.com", pass("example.com"))
        mail(bob, "m1", "a@example.com", pass("example.com"))
        pictures.refresh(ada)
        pictures.refresh(bob)
        val adaFile = files.file(store.pictures(ada).single().file!!)!!
        files.delete(store.removeAccount(ada))
        assertTrue(store.pictures(ada).isEmpty())
        assertTrue(!Files.exists(adaFile))
        assertNotNull(files.file(store.pictures(bob).single().file!!), "the other account's stays")
    }

    @Test
    fun `a round looks up a limited number, the rest in the next`() {
        val few = SenderPictures(store, files, enabled = { true }, dns = dns, marks = marks, clock = { now.get() }, certificates = certificates, perRound = 2, log = {})
        for (i in 1..5) mail(ada, "m$i", "a@d$i.example", pass("d$i.example"))
        assertEquals(2, few.refresh(ada))
        assertEquals(2, few.refresh(ada))
        assertEquals(1, few.refresh(ada))
        assertEquals(0, few.refresh(ada))
        // A stop between domains ends the round.
        mail(ada, "m9", "a@d9.example", pass("d9.example"))
        assertEquals(0, few.refresh(ada, stop = { true }))
    }

    @Test
    fun `no mark certificate, or one that doesn't verify - no picture, asked again a day later`() {
        mail(ada, "m1", "a@example.biz", pass("example.biz"))
        assertEquals(1, pictures.refresh(ada))
        assertTrue(fetched.isEmpty(), "l= alone is never fetched: $fetched")
        assertTrue(store.pictures(ada).single().let { it.hash == null && it.expiresAt == now.get() + SenderPictures.NONE_MILLIS })
        // example.com's record names a certificate, but one for another domain, from another CA, or a broken file.
        mail(ada, "m2", "a@example.com", pass("example.com"))
        for (bad in listOf(mark("example.org"), TestMarks("Lookalike Root").pem(names = listOf("example.com"), withRoot = true), "<svg/>".toByteArray())) {
            serve = { Fetched.Got(bad) }
            now.addAndGet(SenderPictures.NONE_MILLIS + 1)
            pictures.refresh(ada)
            val p = store.pictures(ada).single { it.domain == "example.com" }
            assertNull(p.hash)
            assertEquals(now.get() + SenderPictures.NONE_MILLIS, p.expiresAt)
        }
    }

    @Test
    fun `a lookalike domain that enforces DMARC and copies the record gets no picture`() {
        records["_dmarc.examp1e.com"] = TxtAnswer.Found(listOf("v=DMARC1; p=reject"))
        records["default._bimi.examp1e.com"] = TxtAnswer.Found(listOf("v=BIMI1; l=https://examp1e.com/logo.svg; a=https://example.com/vmc.pem"))
        mail(ada, "m1", "a@examp1e.com", pass("examp1e.com"))
        pictures.refresh(ada)
        // The real brand's certificate, fetched from the real brand, names example.com only.
        assertEquals(listOf(URI("https://example.com/vmc.pem")), fetched)
        assertNull(store.pictures(ada).single().hash)
    }

    @Test
    fun `a record found at the organisational domain needs a certificate for that domain`() {
        mail(ada, "m1", "a@mail.example.com", pass("mail.example.com"))
        serve = { Fetched.Got(mark("mail.example.com")) }
        pictures.refresh(ada)
        assertNull(store.pictures(ada).single().hash)
        serve = { Fetched.Got(mark("example.com")) }
        now.addAndGet(SenderPictures.NONE_MILLIS + 1)
        pictures.refresh(ada)
        assertNotNull(store.pictures(ada).single().hash)
    }

    @Test
    fun `no answer from the certificate's server is asked again within the hour`() {
        mail(ada, "m1", "a@example.com", pass("example.com"))
        serve = { Fetched.Failed }
        pictures.refresh(ada)
        assertEquals(now.get() + SenderPictures.FAILED_MILLIS, store.pictures(ada).single().expiresAt)
        serve = { Fetched.Refused }
        now.addAndGet(SenderPictures.FAILED_MILLIS + 1)
        pictures.refresh(ada)
        assertEquals(now.get() + SenderPictures.NONE_MILLIS, store.pictures(ada).single().expiresAt)
    }

    @Test
    fun `turned off mid-lookup, nothing more is asked of the network`() {
        mail(ada, "m1", "a@example.com", pass("example.com"))
        val offing = SenderPictures(
            store, files, enabled = { on.get() }, dns = { name -> asked += name; on.set(false); records[name] ?: TxtAnswer.None },
            marks = marks, clock = { now.get() }, certificates = certificates, log = {},
        )
        offing.refresh(ada)
        assertEquals(listOf("_dmarc.example.com"), asked)
        assertTrue(fetched.isEmpty() && ca.crlsFetched.isEmpty())
        assertTrue(store.pictures(ada).isEmpty())
    }

    @Test
    fun `the mark certificate's and its CA's CRLs are checked - a CRL that can't be had is asked again within the hour`() {
        mail(ada, "m1", "a@example.com", pass("example.com"))
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Failed
        pictures.refresh(ada)
        val p = store.pictures(ada).single()
        assertNull(p.hash)
        assertEquals(now.get() + SenderPictures.FAILED_MILLIS, p.expiresAt)
        // Back: the logo, both CRLs checked.
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate))
        now.addAndGet(SenderPictures.FAILED_MILLIS + 1)
        pictures.refresh(ada)
        assertNotNull(store.pictures(ada).single().hash)
        assertTrue(URI(TestMarks.ROOT_CRL) in ca.crlsFetched && URI(TestMarks.INTER_CRL) in ca.crlsFetched)
    }

    @Test
    fun `a revoked mark certificate - no picture, asked again a day later`() {
        mail(ada, "m1", "a@example.com", pass("example.com"))
        val pem = mark("example.com")
        serve = { Fetched.Got(pem) }
        ca.served[URI(TestMarks.INTER_CRL)] = Fetched.Got(ca.crl(ca.intermediate, revoked = listOf(MarkCertificates.parse(pem)!!.first())))
        pictures.refresh(ada)
        val p = store.pictures(ada).single()
        assertNull(p.hash)
        assertEquals(now.get() + SenderPictures.NONE_MILLIS, p.expiresAt)
    }

    @Test
    fun `turning lookups off never waits on a lookup's network`() {
        // Another account's lookup is kept but its file is gone, so this account looks the domain up itself.
        store.savePicture(org.liberationdata.mail.store.PictureNode(id = "$bob|example.com", account = bob, domain = "example.com", hash = "a".repeat(64), file = "pictures/gone.svg", checkedAt = now.get(), expiresAt = now.get() + 1000))
        mail(ada, "m1", "a@example.com", pass("example.com"))
        val asking = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val slow = SenderPictures(
            store, files, enabled = { on.get() }, dns = { name -> asking.countDown(); answer.await(10, TimeUnit.SECONDS); records[name] ?: TxtAnswer.None },
            marks = marks, clock = { now.get() }, certificates = certificates, log = {},
        )
        val lookup = thread { slow.refresh(ada) }
        try {
            assertTrue(asking.await(10, TimeUnit.SECONDS))
            on.set(false)
            val forgot = CountDownLatch(1)
            thread { slow.forgetAll(); forgot.countDown() }
            assertTrue(forgot.await(2, TimeUnit.SECONDS), "forgetAll waited for the DNS")
        } finally {
            answer.countDown()
            lookup.join(10_000)
        }
        assertTrue(store.pictures(ada).isEmpty())
    }
}
