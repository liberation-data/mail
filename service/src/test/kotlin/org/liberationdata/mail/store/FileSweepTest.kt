package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.Ids
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Files left over: gone once old when the store doesn't know them, and nothing else ever. */
class FileSweepTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private lateinit var files: ContentFiles
    private val acct = Ids.account("me@example.com")
    private val m = Ids.message(acct, "m1")
    private val old = FileTime.fromMillis(System.currentTimeMillis() - FileSweep.AGE.toMillis() - 60_000)

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("file-sweep-test")
        store = MailStore(dir.resolve("mail.db"))
        files = ContentFiles(dir)
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        store.close()
        dir.deleteRecursively()
    }

    private fun all(): Set<String> = Files.walk(dir).use { all -> all.filter { Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(it) }.map { dir.relativize(it).joinToString("/") }.filter { !it.startsWith("mail.db") }.toList().toSet() }

    private fun age() = all().forEach { if (!Files.isSymbolicLink(dir.resolve(it))) Files.setLastModifiedTime(dir.resolve(it), old) }

    @Test
    fun `what the store doesn't know goes once old, and what it knows stays`() {
        val known = setOf(files.saveHtml(m, "<p>Hi</p>"), files.saveFile("$m:a:1", byteArrayOf(1)), files.saveThumb("$m:a:1", byteArrayOf(2)), files.savePicture(acct, "example.org", byteArrayOf(3)), files.saveWebPicture("w", byteArrayOf(4)))
        store.saveContent(listOf(MailStore.Content(m, "t", BodyNode(id = m, threadId = "t", account = acct, htmlFile = known.first()), listOf(
            AttachmentNode("$m:a:1", m, acct, "t", localPath = known.first { it.startsWith("files/") && !it.endsWith(".jpg") }, thumbPath = known.first { it.endsWith(".jpg") }),
        ))))
        store.savePicture(PictureNode(id = "$acct|example.org", account = acct, domain = "example.org", hash = "h", file = known.first { it.startsWith("pictures/") }, checkedAt = 0, expiresAt = 0))
        store.saveWebPicture(WebPictureNode("w", acct, "test", "k", hash = "h", file = files.webPicturePath("w"), checkedAt = 0, expiresAt = 0))
        val left = setOf(files.saveHtml("x", ""), files.saveFile("x:a:1", byteArrayOf()), files.saveThumb("x:a:1", byteArrayOf()), files.savePicture("x", "x", byteArrayOf()), files.saveWebPicture("x", byteArrayOf()))
        val cut = dir.resolve("bodies/ab").also(Files::createDirectories).resolve(".tmp-123").also(Files::createFile)
        assertEquals(0, FileSweep(store, files).run())
        assertEquals(known + left + dir.relativize(cut).joinToString("/"), all())
        age()
        assertEquals(6, FileSweep(store, files).run())
        assertEquals(known, all())
    }

    @Test
    fun `a draft's and an unsent message's files, and anything that isn't received mail's, are never touched`() {
        val outgoing = OutgoingFiles(store, dir, freeSpace = { Long.MAX_VALUE })
        val written = outgoing.keep("mine.txt", ByteArrayInputStream("mine".toByteArray()))
        // Forwarded: a second name for a received file's bytes, which the store no longer knows.
        val received = files.saveFile("$m:a:1", "received".toByteArray())
        val forwarded = outgoing.keepReceived("received.txt", dir.resolve(received))
        val unsent = outgoing.keep("unsent.txt", ByteArrayInputStream("unsent".toByteArray()))
        val free = outgoing.keep("nobody's.txt", ByteArrayInputStream("free".toByteArray()))
        store.saveDraftIfNewer(DraftNode(id = "d", rev = 1, kind = "new", route = "new", attachments = listOf(written.id, forwarded.id), modifiedAt = 1))
        store.saveSend(SendNode(SendNode.idOf(acct, "s"), acct, "s", SendNode.LEFT, at = 1, files = listOf(unsent.id)))
        val hex = "ab" + "0".repeat(62)
        for (other in listOf("accounts.json", "contacts/$hex.json", "bodies/notes.txt", "bodies/ab/notes.txt", "bodies/ab/$hex.html", "files/ab/$hex.txt", "files/cd/$hex", "files/$hex", "pictures/ab/$hex.png", "outgoing/ab/$hex", "ab/$hex")) {
            dir.resolve(other).also { Files.createDirectories(it.parent) }.let(Files::createFile)
        }
        val elsewhere = Files.createTempFile("elsewhere", "")
        try {
            Files.createSymbolicLink(dir.resolve("files/ab/$hex"), elsewhere)
            val before = all()
            age()
            assertEquals(1, FileSweep(store, files).run())
            assertEquals(before - received, all())
            for ((f, said) in listOf(written to "mine", forwarded to "received", unsent to "unsent", free to "free")) assertEquals(said, Files.readString(assertNotNull(outgoing.file(f.id)).second))
        } finally {
            Files.deleteIfExists(elsewhere)
        }
    }

    @Test
    fun `one being written isn't taken for left over, however long that takes`() {
        files.staging().use { staged ->
            val rel = staged.file("$m:a:1", byteArrayOf(1))
            age()
            assertEquals(0, FileSweep(store, files).run())
            staged.keep { }
            assertNotNull(files.file(rel))
        }
        assertEquals(1, FileSweep(store, files).run())
    }

    @Test
    fun `files that can't be recorded don't stay, and those not kept go`() {
        files.staging().use { staged ->
            staged.html(m, "<p>Hi</p>")
            staged.file("$m:a:1", byteArrayOf(1))
            runCatching { staged.keep { error("the disk is full") } }
            assertEquals(emptySet(), all())
            staged.thumb("$m:a:1", byteArrayOf(1))
        }
        assertEquals(emptySet(), all())
    }

    @Test
    fun `with another database in the folder nothing is removed, as it may know the files`() {
        files.saveHtml("x", "")
        age()
        Files.copy(dir.resolve("mail.db"), dir.resolve("mail-copy.db"))
        assertNull(FileSweep(store, files).run())
        assertEquals(1, Files.walk(dir.resolve("bodies")).use { all -> all.filter(Files::isRegularFile).count() })
    }

    /**
     * The look for another database never opens the store's `-shm` (#297): closing it would drop the service's POSIX
     * locks on it, and another program opening the store would then take it as unused, cut it short under the service's
     * mapping of it, and crash the service. Another JVM asks for the whole file, which it gets only when no lock is held.
     */
    @Test
    fun `the look for another database leaves the service holding the store's shared memory`() {
        val shm = dir.resolve("mail.db-shm")
        assertEquals("held", lockFromAnotherProcess(shm), "the store holds its -shm once open")
        FileSweep(store, files).run()
        assertEquals("held", lockFromAnotherProcess(shm), "the service lost its locks on -shm")
    }

    /**
     * Nor the store itself under another name (#297): a second link to it in the folder, or on a Mac's folder, which
     * ignores case, `Mail.db` for a store opened as `mail.db`. Closing a descriptor of the store drops the service's
     * POSIX locks on it just as one of `-shm` does.
     */
    @Test
    fun `the look for another database never opens the store under another name`() {
        val db = dir.resolve("mail.db")
        assertEquals("held", lockFromAnotherProcess(db), "the store holds its file once open")
        Files.createLink(dir.resolve("also.db"), db)
        FileSweep(store, files).run()
        assertEquals("held", lockFromAnotherProcess(db), "the service lost its locks on the store")
    }

    /** A link to the store is the store, looked through and left shut; one to nothing isn't a database: the sweep goes on. */
    @Test
    fun `the look for another database looks through links, to the store and to nothing`() {
        val db = dir.resolve("mail.db")
        Files.createSymbolicLink(dir.resolve("link.db"), db)
        Files.createSymbolicLink(dir.resolve("gone.db"), dir.resolve("nothing.db"))
        assertEquals(0, FileSweep(store, files).run())
        assertEquals("held", lockFromAnotherProcess(db), "the service lost its locks on the store")
    }

    /** Nor either's `-shm` under a name of its own, nor the search index, open beside the store as in the service. */
    @Test
    fun `the look for another database never opens the store's nor the index's files under other names`() {
        org.liberationdata.mail.search.SearchIndex(dir.resolve("search.db")).use {
            val held = listOf("mail.db-shm", "search.db", "search.db-shm").map(dir::resolve)
            for (f in held) assertEquals("held", lockFromAnotherProcess(f), "${f.fileName} is held once open")
            held.forEachIndexed { i, f -> Files.createLink(dir.resolve("also$i.db"), f) }
            FileSweep(store, files).run()
            for (f in held) assertEquals("held", lockFromAnotherProcess(f), "the service lost its locks on ${f.fileName}")
        }
    }

    /** The AI's passages (#413), open beside the store as in the service: Mail's own, so no other database, and never opened by another name. */
    @Test
    fun `the AI's passages beside the store are no other database, and keep their locks`() {
        assertEquals(org.liberationdata.mail.ai.Passages.FILE, FileSweep.PASSAGES)
        org.liberationdata.mail.ai.Passages(dir.resolve(FileSweep.PASSAGES)).use {
            val held = listOf("passages.db", "passages.db-shm").map(dir::resolve)
            for (f in held) assertEquals("held", lockFromAnotherProcess(f), "${f.fileName} is held once open")
            held.forEachIndexed { i, f -> Files.createLink(dir.resolve("passages-also$i.db"), f) }
            assertEquals(0, FileSweep(store, files).run(), "not taken for another database")
            for (f in held) assertEquals("held", lockFromAnotherProcess(f), "the service lost its locks on ${f.fileName}")
        }
    }

    /** Nor the lock that keeps a second service off the store (#642), under its own name or another: a close would let one in. */
    @Test
    fun `the look for another database leaves the service its lock on the store`() {
        StoreLock.take(dir.resolve("mail.db"), ::println).use {
            val lock = dir.resolve("mail.db.lock")
            assertEquals("held", lockFromAnotherProcess(lock), "the service holds its lock")
            Files.createLink(dir.resolve("also.lock"), lock)
            assertEquals(0, FileSweep(store, files).run())
            assertEquals("held", lockFromAnotherProcess(lock), "the service lost its lock on the store")
        }
    }

    private fun lockFromAnotherProcess(file: Path): String {
        val source = dir.resolve("TryLock.java")
        Files.writeString(source, """
            import java.nio.channels.FileChannel;
            import java.nio.file.*;
            public class TryLock {
                public static void main(String[] a) throws Exception {
                    try (var c = FileChannel.open(Path.of(a[0]), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                        var lock = c.tryLock(0, Long.MAX_VALUE, false);
                        System.out.print(lock == null ? "held" : "free");
                    }
                }
            }
        """.trimIndent())
        val java = ProcessHandle.current().info().command().get()
        val p = ProcessBuilder(java, source.toString(), file.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(0, p.waitFor(), out)
        return out
    }

    @Test
    fun `a store that knows hardly any of the files isn't theirs, and nothing is removed`() {
        repeat(150) { files.saveHtml("lost$it", "") }
        val known = files.saveHtml(m, "<p>Hi</p>")
        store.saveContent(listOf(MailStore.Content(m, "t", BodyNode(id = m, threadId = "t", account = acct, htmlFile = known), emptyList())))
        age()
        assertNull(FileSweep(store, files).run())
        assertEquals(151, all().size)
    }

    @Test
    fun `labels set on mail that has gone make nothing again`() {
        store.setLabels("gmail:gone@example.com", mapOf("gmail:gone@example.com:m1" to setOf("INBOX")))
        assertEquals(0, store.count("MATCH (l:Label) RETURN count(l)", emptyMap()))
    }
}
