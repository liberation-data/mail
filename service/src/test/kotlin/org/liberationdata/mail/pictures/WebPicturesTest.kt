package org.liberationdata.mail.pictures

import org.liberationdata.mail.accounts.diskFull
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.WebPictureNode
import org.liberationdata.mail.store.PictureNode
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Senders' pictures from a made-up source, for made-up mail: never the network. */
class WebPicturesTest {
    private val dir = Files.createTempDirectory("web-pictures-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val files = ContentFiles(dir)
    private val ada = Ids.account("ada@example.org")
    private val bob = Ids.account("bob@example.org")
    private val on = AtomicBoolean(true)
    private val now = AtomicLong(1_780_000_000_000)
    private val asked = Collections.synchronizedList(mutableListOf<String>())
    private var give: (String) -> Fetched = { Fetched.Got(png(300, 200)) }
    private val source = object : PictureSource {
        override val name = "test"
        override fun keyOf(sender: MailStore.Sender) = sender.email
        override fun fetch(key: String): Fetched { asked += key; return give(key) }
    }
    private fun pictures(perRound: Int = 25) = WebPictures(store, files, source, { on.get() }, { setOf("ada@example.org") }, clock = { now.get() }, perRound = perRound, log = {})
    private val web = pictures()

    init {
        for ((id, email) in listOf(ada to "ada@example.org", bob to "bob@example.org")) store.saveAccount(AccountNode(id = id, provider = "gmail", email = email))
    }

    @AfterTest
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun close() {
        store.close()
        dir.toFile().deleteRecursively()
    }

    private fun png(w: Int, h: Int) = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB), "png", it) }.toByteArray()

    private fun mail(id: String, from: String, account: String = ada, at: Long = now.get() - 1000, pass: Boolean = true, labels: List<String> = listOf("INBOX")) =
        store.saveFetched(account, listOf(Mapping.parse(account, GmailMessage(id, "t$id", labels, "s", at, 1, "text/plain", mapOf("from" to from, "subject" to "Hi"),
            authResults = "mx.google.com; dmarc=${if (pass) "pass" else "fail"} header.from=${from.substringAfter('@')}"))))

    /** [domain] looked up, and no logo found, unless it [has] one. */
    private fun lookedUp(domain: String, account: String = ada, has: Boolean = false, failed: Boolean? = null) {
        store.savePicture(PictureNode("$account|$domain", account, domain, if (has) "a".repeat(64) else null, null, 1, Long.MAX_VALUE, failed))
    }

    @Test
    fun `a recent sender proven by DMARC is asked for once, and what comes is kept small, as a JPEG`() {
        lookedUp("example.net")
        mail("m1", "cy@example.net")
        mail("m2", "cy@example.net")
        val told = mutableListOf<Set<String>>()
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.CONTENT) told += ids }
        assertEquals(1, web.refresh(ada))
        assertEquals(listOf("cy@example.net"), asked)
        val kept = store.webPictures(ada).single()
        val bytes = Files.readAllBytes(files.file(kept.file!!)!!)
        assertEquals(SenderPictures.hash(bytes), kept.hash)
        assertContentEquals(byteArrayOf(-1, -40), bytes.copyOf(2))
        val drawn = ImageIO.read(bytes.inputStream())
        assertEquals(128 to 85, drawn.width to drawn.height)
        // The open window hears of the threads that show it.
        assertEquals(setOf(Ids.thread(ada, "tm1"), Ids.thread(ada, "tm2")), told.flatten().toSet())
        assertTrue(kept.file in store.contentPaths())

        assertEquals(0, web.refresh(ada))
        now.addAndGet(WebPictures.KEPT_MILLIS + 1)
        assertEquals(1, web.refresh(ada))
        assertEquals(1, store.webPictures(ada).size)
        // A file gone is asked for again.
        Files.delete(files.file(kept.file)!!)
        assertEquals(1, web.refresh(ada))
    }

    @Test
    fun `nobody is asked about mail not proven, spam, old mail, a domain with a logo or not known to have none, or the user themselves`() {
        for (d in listOf("example.net", "example.org")) lookedUp(d)
        lookedUp("example.biz", failed = true)
        mail("m6", "shop@example.biz")
        mail("m7", "ada@example.org")
        lookedUp("example.com", has = true)
        mail("m1", "forged@example.net", pass = false)
        mail("m2", "spam@example.net", labels = listOf("SPAM"))
        mail("m3", "old@example.net", at = now.get() - WebPictures.RECENT_MILLIS - 1)
        mail("m4", "news@example.com")
        mail("m5", "early@example.info")
        // Passed, but From not read strictly yet (#551).
        mail("m8", "before@example.net")
        store.execForTest("MATCH (m:Message {id: \$id}) SET m.senderRead = null", mapOf("id" to Ids.message(ada, "m8")))
        assertEquals(0, web.refresh(ada))
        assertEquals(emptyList(), asked)
        lookedUp("example.info")
        assertEquals(1, web.refresh(ada))
        assertEquals(listOf("early@example.info"), asked)
    }

    @Test
    fun `the newest senders come first, some a round, and one without a picture is remembered`() {
        lookedUp("example.net")
        for (i in 1..5) mail("m$i", "s$i@example.net", at = now.get() - i * 24 * 3600_000L)
        give = { Fetched.Refused }
        val few = pictures(perRound = 2)
        assertEquals(listOf(2, 2, 1, 0), List(4) { few.refresh(ada) })
        assertEquals((1..5).map { "s$it@example.net" }, asked)
        assertTrue(store.webPictures(ada).all { it.hash == null && it.file == null })
    }

    @Test
    fun `with nobody left to ask about, older mail is looked through again only after an hour`() {
        lookedUp("example.net")
        assertEquals(0, web.refresh(ada))
        mail("m1", "old@example.net", at = now.get() - 10 * 24 * 3600_000L)
        assertEquals(0, web.refresh(ada))
        // New mail is seen at once, and more mail to ask about is then looked for everywhere.
        mail("m2", "new@example.net")
        assertEquals(1, web.refresh(ada))
        assertEquals(1, web.refresh(ada))
        assertEquals(listOf("new@example.net", "old@example.net"), asked)
        assertEquals(0, web.refresh(ada))
        mail("m3", "older@example.net", at = now.get() - 10 * 24 * 3600_000L)
        assertEquals(0, web.refresh(ada))
        now.addAndGet(WebPictures.SETTLED_MILLIS)
        assertEquals(1, web.refresh(ada))
    }

    @Test
    fun `turned off and on, or signed in to again, all recent mail is looked through at once`() {
        lookedUp("example.net")
        mail("m1", "old@example.net", at = now.get() - 10 * 24 * 3600_000L)
        assertEquals(listOf(1, 0), List(2) { web.refresh(ada) })
        web.forgetAll()
        assertEquals(listOf(1, 0), List(2) { web.refresh(ada) })
        mail("m2", "older@example.net", at = now.get() - 11 * 24 * 3600_000L)
        assertEquals(0, web.refresh(ada))
        web.startsOver(ada)
        assertEquals(1, web.refresh(ada))
    }

    @Test
    fun `an answer that can't be kept leaves the source alone for an hour, too`() {
        lookedUp("example.net")
        mail("m1", "cy@example.net")
        // Nothing can be put in a folder that is a file.
        Files.write(dir.resolve("pictures"), byteArrayOf(1))
        assertTrue(runCatching { web.refresh(ada) }.isFailure)
        assertEquals(0, web.refresh(ada))
        assertEquals(1, asked.size)
        Files.delete(dir.resolve("pictures"))
        now.addAndGet(WebPictures.FAILED_MILLIS)
        assertEquals(1, web.refresh(ada))
    }

    @Test
    fun `the clock set back doesn't keep the source quiet for longer`() {
        lookedUp("example.net")
        mail("m1", "cy@example.net", at = now.get() - 3 * 24 * 3600_000L)
        give = { Fetched.Failed }
        assertEquals(0, web.refresh(ada))
        give = { Fetched.Got(png(9, 9)) }
        assertEquals(0, web.refresh(ada))
        now.addAndGet(-24 * 3600_000L)
        assertEquals(1, web.refresh(ada))
        assertEquals(1, asked.distinct().size)
    }

    @Test
    fun `what isn't a picture is none`() {
        lookedUp("example.net")
        mail("m1", "cy@example.net")
        give = { Fetched.Got("<svg onload='x()'/>".toByteArray()) }
        assertEquals(1, web.refresh(ada))
        assertNull(store.webPictures(ada).single().hash)
    }

    @Test
    fun `a source that doesn't answer is left alone for an hour`() {
        lookedUp("example.net")
        for (i in 1..3) mail("m$i", "s$i@example.net")
        give = { Fetched.Failed }
        assertEquals(0, web.refresh(ada))
        assertEquals(0, web.refresh(ada))
        assertEquals(1, asked.size)
        assertEquals(emptyList(), store.webPictures(ada))
        now.addAndGet(WebPictures.FAILED_MILLIS)
        give = { Fetched.Refused }
        // The one it failed on may be why: the rest go on without it, till a day later.
        assertEquals(2, web.refresh(ada))
        assertEquals(1, asked.count { it == "s1@example.net" })
        now.addAndGet(WebPictures.KEY_FAILED_MILLIS)
        assertEquals(1, web.refresh(ada))
        assertEquals(2, asked.count { it == "s1@example.net" })
    }

    @Test
    fun `what was left as Mail stopped while it was being turned off goes at the next round`() {
        lookedUp("example.net")
        mail("m1", "cy@example.net")
        assertEquals(1, web.refresh(ada))
        val file = store.webPictures(ada).single().file!!
        on.set(false)
        // Mail starts again.
        assertEquals(0, pictures().refresh(ada))
        assertEquals(emptyList(), store.webPictures(ada))
        assertNull(files.file(file))
    }

    @Test
    fun `a domain's icon is asked for once, only where the source before has no picture, and shows on all its mail`() {
        for (d in listOf("news.example.net", "shop.example.net", "gmail.com")) lookedUp(d)
        mail("m1", "cy@news.example.net")
        mail("m2", "jo@shop.example.net")
        mail("m3", "friend@gmail.com")
        val icons = object : PictureSource {
            override val name = "icons"
            override val icon = true
            override fun keyOf(sender: MailStore.Sender) = DomainIcons().keyOf(sender)
            override fun fetch(key: String): Fetched { asked += "icon $key"; return Fetched.Got(png(32, 32)) }
        }
        val after = WebPictures(store, files, icons, { on.get() }, after = web, clock = { now.get() }, log = {})
        assertEquals(0, after.refresh(ada), "nobody has been asked about before it")
        assertEquals(3, web.refresh(ada))
        asked.clear()
        assertEquals(0, after.refresh(ada), "each has a picture of their own")
        web.forgetAll()
        give = { if (it.startsWith("cy")) Fetched.Got(png(9, 9)) else Fetched.Refused }
        web.refresh(ada)
        asked.clear()
        val told = mutableSetOf<String>()
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.CONTENT) told += ids }
        now.addAndGet(WebPictures.SETTLED_MILLIS)
        assertEquals(1, after.refresh(ada))
        assertEquals(listOf("icon example.net"), asked)
        assertEquals(setOf(Ids.thread(ada, "tm1"), Ids.thread(ada, "tm2")), told)
        told.clear()
        after.forgetAll()
        assertEquals(setOf(Ids.thread(ada, "tm1"), Ids.thread(ada, "tm2")), told)
        assertEquals(listOf("test"), store.webPictures(ada).map { it.source }.distinct())
    }

    @Test
    fun `the next source is asked only about those the one before has answered it has no picture for`() {
        for (i in 1..5) {
            lookedUp("d$i.example")
            mail("m$i", "cy@d$i.example", at = now.get() - i * 1000)
        }
        val icons = mutableListOf<String>()
        val second = object : PictureSource {
            override val name = "icons"
            override val icon = true
            override fun keyOf(sender: MailStore.Sender) = sender.domain
            override fun fetch(key: String): Fetched { icons += key; return Fetched.Refused }
        }
        val first = pictures(perRound = 2)
        val after = WebPictures(store, files, second, { on.get() }, after = first, clock = { now.get() }, log = {})
        fun round() { first.refresh(ada); after.refresh(ada) }
        give = { Fetched.Refused }
        round()
        assertEquals(listOf("d1.example", "d2.example"), icons)
        // One it doesn't answer about: not known to have none.
        give = { if (it == "cy@d4.example") Fetched.Failed else Fetched.Refused }
        round()
        assertEquals(listOf("d1.example", "d2.example", "d3.example"), icons)
        now.addAndGet(WebPictures.FAILED_MILLIS)
        repeat(3) { round() }
        assertEquals(listOf("d1.example", "d2.example", "d3.example", "d5.example"), icons)
        give = { Fetched.Refused }
        now.addAndGet(WebPictures.KEY_FAILED_MILLIS)
        repeat(3) { round() }
        assertEquals("d4.example", icons.last())
        assertEquals(5, icons.size)
    }

    @Test
    fun `the next source looks through all recent mail for as long as the one before is still asking`() {
        // The newest has a picture, the other, from days ago, has none.
        for ((i, days) in listOf(0, 10).withIndex()) {
            lookedUp("d$i.example")
            mail("m$i", "cy@d$i.example", at = now.get() - days * 24 * 3600_000L - 1000)
        }
        give = { if (it == "cy@d0.example") Fetched.Got(png(9, 9)) else Fetched.Refused }
        val icons = mutableListOf<String>()
        val second = object : PictureSource {
            override val name = "icons"
            override fun keyOf(sender: MailStore.Sender) = sender.domain
            override fun fetch(key: String): Fetched { icons += key; return Fetched.Refused }
        }
        val first = pictures(perRound = 1)
        val after = WebPictures(store, files, second, { on.get() }, after = first, clock = { now.get() }, log = {})
        repeat(2) { first.refresh(ada); after.refresh(ada) }
        assertEquals(listOf("d1.example"), icons)
    }

    @Test
    fun `turning it off with many icons kept takes no long time`() {
        val many = 1500
        store.saveFetched(ada, (1..many).map { Mapping.parse(ada, GmailMessage("m$it", "t$it", listOf("INBOX"), "s", now.get() - it, 1, "text/plain", mapOf("from" to "cy@news.d$it.com"), authResults = "mx.google.com; dmarc=pass header.from=news.d$it.com")) })
        val icons = WebPictures(store, files, DomainIcons(connect = { _, _ -> error("never asked") }), { on.get() }, clock = { now.get() }, log = {})
        for (i in 1..many) store.saveWebPicture(WebPictureNode(WebPictureNode.idOf(ada, DomainIcons.NAME, "d$i.com"), ada, DomainIcons.NAME, "d$i.com", "a".repeat(64), "pictures/none$i.jpg", 1, Long.MAX_VALUE))
        val told = mutableSetOf<String>()
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.CONTENT) told += ids }
        val from = System.nanoTime()
        icons.forgetAll()
        val took = (System.nanoTime() - from) / 1_000_000
        println("forgot $many icons in $took ms")
        assertTrue(took < 15_000, "$took ms")
        assertEquals(many, told.size)
    }

    @Test
    fun `two accounts' rounds at once ask about a sender once`() {
        for (a in listOf(ada, bob)) {
            lookedUp("example.net", a)
            mail("m1", "cy@example.net", a)
        }
        var other = -1
        give = { if (other < 0) { other = 0; other = web.refresh(bob) }; Fetched.Got(png(9, 9)) }
        assertEquals(1, web.refresh(ada))
        assertEquals(0, other)
        assertEquals(1, web.refresh(bob))
        assertEquals(listOf("cy@example.net"), asked)
        assertEquals(1, store.webPictures(bob).size)
    }

    @Test
    fun `another account's answer is used, and goes with its own account`() {
        for (a in listOf(ada, bob)) {
            lookedUp("example.net", a)
            mail("m1", "cy@example.net", a)
        }
        web.refresh(ada)
        assertEquals(1, web.refresh(bob))
        assertEquals(1, asked.size)
        val (hers, his) = listOf(ada, bob).map { store.webPictures(it).single() }
        assertEquals(hers.hash, his.hash)
        assertEquals(hers.expiresAt, his.expiresAt)
        files.delete(store.removeAccount(ada))
        assertNull(files.file(hers.file!!))
        assertNotNull(files.file(his.file!!))
        assertEquals(emptyList(), store.webPictures(ada))
        assertNull(store.webPictureByHash(his.hash!!, listOf(ada)))
        assertNotNull(store.webPictureByHash(his.hash!!, listOf(bob)))
    }

    @Test
    fun `turned off, nothing is asked, and what was kept goes, the open window told`() {
        lookedUp("example.net")
        for (i in 1..3) mail("m$i", "s$i@example.net")
        // Off while the first is asked for: it isn't kept, and no other is asked for.
        give = { on.set(false); web.forgetAll(); Fetched.Got(png(10, 10)) }
        assertEquals(0, web.refresh(ada))
        assertEquals(1, asked.size)
        assertEquals(emptyList(), store.webPictures(ada))
        assertEquals(0, web.refresh(ada))
        assertEquals(1, asked.size)
        on.set(true)
        give = { Fetched.Got(png(10, 10)) }
        assertEquals(3, web.refresh(ada))
        val kept = store.webPictures(ada).map { it.file!! }
        val told = mutableListOf<String>()
        store.changes.listen { _, ids -> told += ids }
        // A folder with something in it where a file was can't be deleted: the others go all the same.
        dir.resolve(kept[1]).let { Files.delete(it); Files.createDirectories(it.resolve("in it")) }
        on.set(false)
        // While the store fails they stay, to be tried again at the next round.
        diskFull(dir, true)
        assertTrue(runCatching { web.forgetAll() }.isFailure && files.file(kept[0]) != null && told.isEmpty())
        diskFull(dir, false)
        web.refresh(ada)
        assertTrue(kept.all { files.file(it) == null })
        assertEquals((1..3).map { Ids.thread(ada, "tm$it") }.toSet(), told.toSet())
    }

    @Test
    fun `Gravatar is asked by the address's SHA-256, and sends nobody else after it`() {
        val g = Gravatar(addresses = { error("no network in tests") })
        assertEquals("cy@example.net", g.keyOf(MailStore.Sender(" Cy@Example.NET ", "example.net")))
        // The example of Gravatar's own documentation.
        assertEquals("https://gravatar.com/avatar/84059b07d4be67b806386c0aad8070a23f18836bbaae342275dc0a83414c32ee?s=128&d=404&r=g", Gravatar.url("myemailaddress@example.com").toString())
        for (own in listOf("https://gravatar.com/avatar/x", "https://secure.gravatar.com/avatar/x")) assertEquals(URI(own), Gravatar.itsOwn(URI(own)))
        for (other in listOf("http://gravatar.com/x", "https://notgravatar.com/x", "https://gravatar.com.example.net/x", "https://example.net/x")) assertNull(Gravatar.itsOwn(URI(other)), other)
    }
}
