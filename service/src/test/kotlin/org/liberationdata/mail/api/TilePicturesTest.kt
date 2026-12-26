package org.liberationdata.mail.api

import jakarta.mail.MessagingException
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.MessageContent
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.Samples
import org.liberationdata.mail.store.Thumbnailer
import org.liberationdata.mail.sync.ContentFetcher
import org.liberationdata.mail.sync.ContentSource
import org.liberationdata.mail.sync.Download
import org.liberationdata.mail.sync.Preload
import java.io.IOException
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pictures of tiles whose files have no thumbnail yet (#658): made as they are asked for, one file at a time, behind what someone opens. */
class TilePicturesTest {
    private val dir = Files.createTempDirectory("tile-pictures")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val files = ContentFiles(dir.resolve("data"))
    private val http = HttpClient.newHttpClient()

    /** The provider: what each file is (none: it is gone), what was downloaded, and whether anyone was waiting for it. */
    private val source = object : ContentSource {
        val bytes = ConcurrentHashMap<String, ByteArray>()
        val asked = ConcurrentHashMap<String, Boolean>()
        /** Whether anyone waits for a file now, as asked while it is downloaded. */
        val waitedFor = ConcurrentHashMap<String, () -> Boolean>()
        val now = AtomicInteger()
        val most = AtomicInteger()
        @Volatile var gate: CountDownLatch? = null
        @Volatile var down: Exception? = null
        override fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent? = null
        override fun download(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray? {
            down?.let { throw it }
            val open = urgent()
            waitedFor[a.id] = urgent
            asked[a.id] = open
            if (!open) most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            try {
                if (!open) gate?.await(20, TimeUnit.SECONDS)
                return bytes[a.id]
            } finally {
                if (!open) now.decrementAndGet()
            }
        }
    }
    @Volatile private var download = Download.DEFAULT
    @Volatile private var free = Long.MAX_VALUE
    /** Three months after the mail's (all from the first seconds of 1970), and a day: none of it is recent. */
    @Volatile private var now = 100 * 86_400_000L
    private val content = ContentFetcher(source, store, files, null, log = {}, clock = { now }, download = { download }, freeSpace = { free })
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, content = content, files = files, log = {})

    private fun id(n: Int) = "${Ids.message(acct, "m$n")}:a:1"

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        store.saveFetched(acct, (1..6).map { Mapping.parse(acct, GmailMessage("m$it", "t$it", listOf("INBOX"), "s", 1000L * it, 100, "multipart/mixed", mapOf("from" to "ada@example.org", "subject" to "S"))) })
        // m5's kind is one only the window can read; m6's is a PDF.
        fun file(n: Int, name: String, type: String) =
            MailStore.Content(Ids.message(acct, "m$n"), Ids.thread(acct, "t$n"), null, listOf(AttachmentNode(id(n), Ids.message(acct, "m$n"), acct, Ids.thread(acct, "t$n"), 1000L * n, "1", null, name, type, 3, listed = true)))
        store.saveContent((1..4).map { file(it, "p$it.jpg", "image/jpeg") } + file(5, "p5.avif", "image/avif") + file(6, "p6.pdf", "application/pdf"))
        for (n in 1..4) source.bytes[id(n)] = Samples.picture(800, 600)
        source.bytes[id(5)] = "AVIF".toByteArray()
        source.bytes[id(6)] = Samples.pdf(pages = 1)
        server.start()
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        source.gate?.countDown()
        server.stop()
        content.close()
        store.close()
        dir.deleteRecursively()
    }

    private fun ask(n: Int, make: Boolean = true, at: Int = port): CompletableFuture<HttpResponse<ByteArray>> = http.sendAsync(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$at/api/attachments/${URLEncoder.encode(id(n), Charsets.UTF_8)}/thumb${if (make) "?make=1" else ""}")).build(),
        HttpResponse.BodyHandlers.ofByteArray(),
    )

    @Test
    fun `a picture that isn't here is downloaded and its thumbnail made and given, once`() {
        assertEquals(404, ask(1, make = false).get().statusCode())
        assertTrue(source.asked.isEmpty(), "asked for as before, nothing is downloaded")
        repeat(2) {
            val got = ask(1).get()
            assertEquals(200, got.statusCode())
            assertEquals("image/jpeg", got.headers().firstValue("Content-Type").get())
            assertEquals(256, javax.imageio.ImageIO.read(got.body().inputStream()).width)
        }
        assertEquals(mapOf(id(1) to false), source.asked.toMap(), "downloaded with nobody waiting for it")
        assertNotNull(store.attachment(id(1))?.thumbPath)
    }

    /** What is on the disk under the files' folder. */
    private fun onDisk() = Files.walk(dir.resolve("data").resolve("files")).use { all -> all.filter(Files::isRegularFile).map { it.fileName.toString() }.toList() }

    @Test
    fun `a file downloaded only for its tile isn't kept, its thumbnail is`() {
        assertEquals(200, ask(1).get().statusCode())
        assertNull(store.attachment(id(1))?.localPath)
        assertEquals(1, onDisk().size)
        assertTrue(onDisk().single().endsWith(".thumb.jpg"))
        // Opened then, it is downloaded and kept, as ever.
        assertNotNull(content.fileNow(id(1)))
        assertNotNull(store.attachment(id(1))?.localPath)
        assertEquals(200, ask(1).get().statusCode())
    }

    @Test
    fun `it is kept where Download attachments keeps it, while there is room`() {
        fun keptAfterAsking(n: Int): Boolean {
            assertEquals(200, ask(n).get().statusCode())
            assertNotNull(store.attachment(id(n))?.thumbPath)
            return store.attachment(id(n))?.localPath != null
        }
        download = Download.OPENED
        assertFalse(keptAfterAsking(1))
        download = Download.ALL
        free = Preload.FREE_FLOOR_BYTES - 1
        assertFalse(keptAfterAsking(2))
        free = Long.MAX_VALUE
        assertTrue(keptAfterAsking(3))
        download = Download.RECENT
        now = 86_400_000L
        assertTrue(keptAfterAsking(4))
    }

    @Test
    fun `one file at a time however many are asked for, and one that someone opens goes ahead of them`() {
        source.gate = CountDownLatch(1)
        val tiles = (1..3).map { ask(it) }
        val until = System.nanoTime() + 10_000_000_000
        while (source.asked.isEmpty() && System.nanoTime() < until) Thread.sleep(5)
        // Opened while the tiles are at their first: it waits for none of them.
        assertNotNull(content.fileNow(id(4)))
        assertEquals(true, source.asked[id(4)])
        assertEquals(1, source.now.get())
        source.gate!!.countDown()
        for (t in tiles) assertEquals(200, t.get(20, TimeUnit.SECONDS).statusCode())
        assertEquals(1, source.most.get())
    }

    @Test
    fun `one opened while a tile downloads it is waited for from then on, and downloaded once`() {
        source.gate = CountDownLatch(1)
        val tile = ask(1)
        val until = System.nanoTime() + 10_000_000_000
        while (source.waitedFor[id(1)] == null && System.nanoTime() < until) Thread.sleep(5)
        assertEquals(false, source.waitedFor[id(1)]!!())
        val opened = CompletableFuture.supplyAsync { content.fileNow(id(1)) }
        while (!source.waitedFor[id(1)]!!() && System.nanoTime() < until) Thread.sleep(5)
        assertTrue(source.waitedFor[id(1)]!!(), "the tile's download goes ahead now")
        source.gate!!.countDown()
        assertNotNull(opened.get(20, TimeUnit.SECONDS))
        assertEquals(200, tile.get(20, TimeUnit.SECONDS).statusCode())
        assertEquals(mapOf(id(1) to false), source.asked.toMap())
        assertNotNull(store.attachment(id(1))?.localPath, "opened, it is kept")
    }

    @Test
    fun `one opened while its thumbnail is drawn is kept, not downloaded again`() {
        // Both drawing turns taken, so the tile's waits for one, its file downloaded.
        val drawing = CountDownLatch(1)
        val busy = (1..Thumbnailer.CONCURRENT).map { CompletableFuture.runAsync { Thumbnailer.draw { drawing.await(20, TimeUnit.SECONDS) } } }
        try {
            val tile = ask(1)
            val until = System.nanoTime() + 10_000_000_000
            while ((source.asked[id(1)] == null || source.now.get() > 0) && System.nanoTime() < until) Thread.sleep(5)
            val opened = CompletableFuture.supplyAsync { content.fileNow(id(1)) }
            while (!source.waitedFor[id(1)]!!() && System.nanoTime() < until) Thread.sleep(5)
            drawing.countDown()
            assertNotNull(opened.get(20, TimeUnit.SECONDS))
            assertEquals("image/jpeg", tile.get(20, TimeUnit.SECONDS).headers().firstValue("Content-Type").get())
            assertEquals(mapOf(id(1) to false), source.asked.toMap(), "downloaded once, for the tile")
            assertEquals(2, onDisk().size)
        } finally {
            drawing.countDown()
            busy.forEach { it.join() }
        }
    }

    @Test
    fun `one gone from the disk that Download attachments keeps is kept again`() {
        download = Download.ALL
        store.setFile(id(1), files.saveFile(id(1), source.bytes[id(1)]!!))
        Files.delete(files.file(store.attachment(id(1))!!.localPath!!)!!)
        assertEquals(200, ask(1).get().statusCode())
        assertNotNull(files.file(store.attachment(id(1))!!.localPath!!))
    }

    @Test
    fun `signed out of, a tile's thumbnail goes, and one still downloading leaves nothing`() {
        assertEquals(200, ask(1).get().statusCode())
        source.gate = CountDownLatch(1)
        val tile = ask(2)
        val until = System.nanoTime() + 10_000_000_000
        while (source.asked[id(2)] == null && System.nanoTime() < until) Thread.sleep(5)
        content.close()
        files.delete(store.removeAccount(acct))
        source.gate!!.countDown()
        assertEquals(404, tile.get(20, TimeUnit.SECONDS).statusCode())
        assertEquals(emptyList(), onDisk())
    }

    @Test
    fun `a thumbnail gone from the disk is made again, from the file kept or one downloaded again`() {
        download = Download.ALL
        assertEquals(200, ask(1).get().statusCode())
        source.asked.clear()
        val thumb = files.file(store.attachment(id(1))!!.thumbPath!!)!!
        Files.delete(thumb)
        assertEquals(200, ask(1).get().statusCode())
        assertTrue(source.asked.isEmpty(), "its file is here")
        Files.delete(files.file(store.attachment(id(1))!!.thumbPath!!)!!)
        Files.delete(files.file(store.attachment(id(1))!!.localPath!!)!!)
        assertEquals(200, ask(1).get().statusCode())
        assertEquals(setOf(id(1)), source.asked.keys.toSet())
    }

    @Test
    fun `a picture Mail draws no thumbnail of is given itself, and safely, if it is here, and never downloaded for its tile`() {
        assertEquals(404, ask(5).get().statusCode())
        assertTrue(source.asked.isEmpty())
        assertNotNull(content.fileNow(id(5)))
        val got = ask(5).get()
        assertEquals(200, got.statusCode())
        assertEquals("image/avif", got.headers().firstValue("Content-Type").get())
        assertEquals("nosniff", got.headers().firstValue("X-Content-Type-Options").get())
        assertTrue(got.headers().firstValue("Content-Security-Policy").get().startsWith("sandbox"))
        assertEquals("AVIF", String(got.body()))
    }

    @Test
    fun `a picture with no thumbnail whose file is here waits for no other's download`() {
        assertNotNull(content.fileNow(id(5)))
        source.gate = CountDownLatch(1)
        val tile = ask(1)
        val until = System.nanoTime() + 10_000_000_000
        while (source.asked[id(1)] == null && System.nanoTime() < until) Thread.sleep(5)
        assertEquals("AVIF", String(ask(5).get(5, TimeUnit.SECONDS).body()))
        assertFalse(tile.isDone)
        source.gate!!.countDown()
        assertEquals(200, tile.get(20, TimeUnit.SECONDS).statusCode())
    }

    @Test
    fun `a picture whose file is here is given though its account isn't connected`() {
        assertNotNull(content.fileNow(id(5)))
        // As an account signed out of, or whose password can't be read yet: nothing fetches for it.
        val at = ServerSocket(0).use { it.localPort }
        val unconnected = ApiServer(store, null, at, content = null, files = files, log = {})
        unconnected.start()
        try {
            val got = ask(5, at = at).get()
            assertEquals(200, got.statusCode())
            assertEquals("AVIF", String(got.body()))
            assertEquals(404, ask(1, at = at).get().statusCode())
        } finally {
            unconnected.stop()
        }
    }

    @Test
    fun `a picture whose file is here is given though its thumbnail can't be kept`() {
        val rel = files.saveFile(id(1), source.bytes[id(1)]!!)
        store.setFile(id(1), rel)
        // Nothing can be put where the thumbnail goes, as on a full disk.
        Files.createDirectories(dir.resolve("data").resolve("$rel.thumb.jpg").resolve("in the way"))
        val got = ask(1).get()
        assertEquals(200, got.statusCode())
        assertEquals(source.bytes[id(1)]!!.toList(), got.body().toList())
        assertTrue(source.asked.isEmpty())
    }

    @Test
    fun `none for one that is gone, damaged or no picture, and a server that doesn't answer is said`() {
        source.bytes.remove(id(1))
        assertEquals(404, ask(1).get().statusCode())
        source.asked.clear()
        assertEquals(404, ask(1).get().statusCode())
        assertTrue(source.asked.isEmpty(), "gone is not asked for again")
        source.bytes[id(2)] = byteArrayOf(1, 2, 3)
        repeat(2) { assertEquals(404, ask(2).get().statusCode()) }
        assertEquals(setOf(id(2)), source.asked.keys.toSet())
        assertEquals(true, store.attachment(id(2))?.noThumb)
        assertEquals(emptyList(), onDisk())
        // Opened, it is here: the window may draw it, or shows its kind.
        source.asked.clear()
        assertNotNull(content.fileNow(id(2)))
        assertEquals(listOf<Byte>(1, 2, 3), ask(2).get().body().toList())
        assertEquals(404, ask(6).get().statusCode())
        assertFalse(source.asked.containsKey(id(6)))
        // As Gmail's client says it, and as an IMAP connection does.
        for (down in listOf(IOException("made up: down"), MessagingException("made up: down"))) {
            source.down = down
            assertEquals(502, ask(3).get().statusCode(), down.javaClass.simpleName)
        }
        source.down = null
        assertEquals(200, ask(3).get().statusCode())
        assertNull(store.attachment(id(6))?.localPath)
    }
}
