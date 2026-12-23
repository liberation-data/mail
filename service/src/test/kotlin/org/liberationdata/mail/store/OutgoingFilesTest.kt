package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.SendRefusedException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The files to send (#137): kept whole or not at all, under ids of Mail's own, while something names them. */
class OutgoingFilesTest {
    private val dir = Files.createTempDirectory("outgoing-files-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("ada@example.org")
    private var now = System.currentTimeMillis()
    private var free = Long.MAX_VALUE
    private val files = OutgoingFiles(store, dir, oneFile = 100_000, freeSpace = { free }, clock = { now })

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "ada@example.org"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() {
        store.close()
        dir.deleteRecursively()
    }

    private fun keep(name: String, content: ByteArray = "made-up".toByteArray()) = files.keep(name, ByteArrayInputStream(content))
    private fun onDisk() = dir.resolve("outgoing").listDirectoryEntries().map { it.name }.toSet()
    private fun draft(id: String, vararg files: String, rev: Long = 1, account: String = acct) =
        store.saveDraftIfNewer(DraftNode(id = id, rev = rev, account = account, kind = "new", route = "new", attachments = files.toList(), modifiedAt = 1))
    private fun days(n: Int) { now += Duration.ofDays(n.toLong()).toMillis() }

    @Test
    fun `a file is kept whole, owner-only, under an id of its own`() {
        val content = ByteArray(100_000) { it.toByte() }
        val f = keep("Plan.bin", content)
        assertEquals(f.id to "Plan.bin", f.id to f.name)
        assertEquals(content.size.toLong(), f.size)
        assertEquals(setOf(f.id), onDisk())
        val (node, path) = files.file(f.id)!!
        assertEquals(f, node)
        assertContentEquals(content, Files.readAllBytes(path))
        if (OwnerOnly.posix(path)) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path.parent)))
        }
        assertNotEquals(f.id, keep("Plan.bin", content).id)
    }

    @Test
    fun `only an id made here names a file`() {
        Files.writeString(dir.resolve("secret.txt"), "made-up")
        for (id in listOf("../secret.txt", "..", "", ".", "/etc/passwd", "outgoing", "00000000-0000-0000-0000-000000000000", "..%2Fsecret.txt", "%")) {
            assertNull(files.file(id), id)
            assertTrue(files.kept(listOf(id)).isEmpty())
            assertFailsWith<SendRefusedException> { files.forSending(listOf(id)) }
        }
        // Nor does one whose file is a link to another.
        val f = keep("a.txt")
        val at = dir.resolve("outgoing").resolve(f.id)
        Files.delete(at)
        Files.createSymbolicLink(at, dir.resolve("secret.txt"))
        assertNull(files.file(f.id))
        assertFailsWith<SendRefusedException> { files.forSending(listOf(f.id)) }
    }

    @Test
    fun `one too big, with no room for it, or cut short leaves nothing`() {
        fun refused(status: Int, words: String, keep: () -> Unit) {
            val e = assertFailsWith<FileRefusedException> { keep() }
            assertEquals(status to words, e.status to e.message)
            assertTrue(onDisk().isEmpty())
        }
        val big = "This file is over 0.1 MB, more than Mail can attach. Send a link to it instead."
        refused(413, big) { keep("a", ByteArray(100_001)) }
        // Not read at all when it says so itself.
        refused(413, big) { files.keep("a", object : InputStream() { override fun read() = throw AssertionError("read") }, 100_001) }
        free = OutgoingFiles.FREE_FLOOR
        refused(507, "This computer's disk has too little room to keep this file. Make some room, then attach it again.") { files.keep("a", ByteArrayInputStream(ByteArray(9)), 9) }
        free = Long.MAX_VALUE
        assertFailsWith<IOException> { files.keep("a", ByteArrayInputStream(ByteArray(5)), 9) }
        assertFailsWith<IOException> {
            files.keep("a", object : InputStream() {
                var n = 0
                override fun read() = if (n++ < 70_000) 1 else throw IOException("gone")
            })
        }
        assertTrue(onDisk().isEmpty())
        assertTrue(store.sweepOutgoing(now, now).isEmpty())
    }

    @Test
    fun `what a stop left half written goes at the next start`() {
        val f = keep("a.txt")
        Files.write(dir.resolve("outgoing").resolve(".tmp-1"), ByteArray(9))
        OutgoingFiles(store, dir)
        assertEquals(setOf(f.id), onDisk())
    }

    @Test
    fun `a received file is kept again without its bytes twice, and outlives it`() {
        val received = Files.write(dir.resolve("received"), "kiwi".toByteArray())
        val f = files.keepReceived("Kiwi.txt", received)
        val path = files.file(f.id)!!.second
        assertEquals("text/plain" to 4L, f.type to f.size)
        if (OwnerOnly.posix(path)) assertEquals(Files.getAttribute(received, "unix:ino"), Files.getAttribute(path, "unix:ino"))
        Files.delete(received)
        assertEquals("kiwi", Files.readString(path))
        assertEquals("Kiwi.txt", files.forSending(listOf(f.id)).single().name)
        assertFailsWith<FileRefusedException> { files.keepReceived("a", Files.write(dir.resolve("big"), ByteArray(100_001))) }
    }

    @Test
    fun `names are made safe, and keep their ending`() {
        val names = mapOf(
            "Πρόγραμμα 👩‍👩‍👧.pdf" to "Πρόγραμμα 👩‍👩‍👧.pdf", "/home/ada/plan.txt" to "plan.txt", "C:\\Users\\ada\\plan.txt" to "plan.txt", "../../etc/passwd" to "passwd",
            "a\r\nBcc: eve@evil.example" to "a Bcc: eve@evil.example", "a\u0000b\u0007.txt" to "ab.txt", "photo\u202egpj.exe" to "photogpj.exe", "" to "file", " " to "file", ".." to "file", "a/" to "file",
            "\ud83d.txt" to ".txt", "Cafe\u0301.txt" to "Café.txt", "\"q\".txt" to "\"q\".txt",
        )
        for ((given, safe) in names) assertEquals(safe, OutgoingFiles.safeName(given), given)
        val long = OutgoingFiles.safeName("🗺".repeat(200) + ".pdf")
        assertTrue(long.length in 250..255 && long.endsWith("🗺.pdf"))
    }

    @Test
    fun `what it is comes from its content, then its name, never another's word`() {
        fun of(name: String, content: String) = keep(name, content.toByteArray(Charsets.ISO_8859_1)).let { Triple(it.type, it.charset, it.kind) }
        assertEquals(Triple("application/pdf", null, FileKind.PDF), of("plan", "%PDF-1.7 x"))
        assertEquals(Triple("image/png", null, FileKind.PHOTO), of("plan.txt", "\u0089PNG\r\n\u001a\n"))
        assertEquals(Triple("image/jpeg", null, FileKind.PHOTO), of("a.jpg", "\u00ff\u00d8\u00ff\u00e0"))
        // Named as what it isn't: only bytes, to save.
        assertEquals(Triple("application/octet-stream", null, FileKind.FILE), of("a.png", "<script>alert(1)</script>"))
        assertEquals(Triple("application/octet-stream", null, FileKind.FILE), of("a.pdf", "<script>alert(1)</script>"))
        assertEquals(Triple("text/html", "UTF-8", FileKind.FILE), of("a.html", "<p>Hi</p>"))
        assertEquals(Triple("text/plain", "UTF-8", FileKind.TEXT), of("a.TXT", "Hi"))
        assertEquals(Triple("text/plain", null, FileKind.TEXT), of("latin.txt", "caf\u00e9"))
        assertEquals(Triple("message/rfc822", null, FileKind.FILE), of("a.eml", "Subject: Hi"))
        assertEquals(Triple("application/octet-stream", null, FileKind.FILE), of("a.unknown", "x"))
        assertEquals(Triple("text/plain", "UTF-8", FileKind.TEXT), of("empty.txt", ""))
    }

    @Test
    fun `one gone or changed is refused by name before anything is sent, the rest in order`() {
        val (a, b) = listOf(keep("a.txt"), keep("b.txt", "other".toByteArray()))
        assertEquals(listOf("b.txt", "a.txt"), files.forSending(listOf(b.id, a.id)).map { it.name })
        Files.writeString(files.file(b.id)!!.second, "OTHER")
        assertEquals(
            "“b.txt” isn't on this computer any more, or has changed since it was attached, so nothing was sent. Remove it and attach it again.",
            assertFailsWith<SendRefusedException> { files.forSending(listOf(a.id, b.id)) }.message,
        )
        Files.delete(files.file(b.id)!!.second)
        assertFailsWith<SendRefusedException> { files.forSending(listOf(a.id, b.id)) }
    }

    @Test
    fun `what nothing names goes a day after it is found so, and not before`() {
        val (held, sending, loose) = listOf(keep("held.txt"), keep("sending.txt"), keep("loose.txt"))
        draft("d1", held.id)
        store.saveSend(SendNode(SendNode.idOf(acct, "s1"), acct, "s1", SendNode.LEFT, at = now, files = listOf(sending.id)))
        assertEquals(0, files.sweep())
        now += Duration.ofHours(23).toMillis()
        assertEquals(0, files.sweep())
        days(1)
        assertEquals(1, files.sweep())
        assertEquals(setOf(held.id, sending.id), onDisk())
        assertNull(files.file(loose.id))
        days(30)
        assertEquals(0, files.sweep())
        // Filed, the message needs its file no more.
        store.saveSend(SendNode(SendNode.idOf(acct, "s1"), acct, "s1", SendNode.FILED, at = now, files = listOf(sending.id)))
        files.sweep()
        days(2)
        assertEquals(1, files.sweep())
        assertEquals(setOf(held.id), onDisk())
    }

    @Test
    fun `a discarded draft undone, or a file attached again, has its day again`() {
        val f = keep("a.txt")
        draft("d1", f.id)
        store.removeDraft("d1", DraftTombstoneNode.DISCARDED, 1)
        files.sweep()
        days(2)
        // Undone in time, then discarded again: not gone for the first time's sake.
        draft("d1", f.id, rev = 2)
        store.removeDraft("d1", DraftTombstoneNode.DISCARDED, 2)
        assertEquals(0, files.sweep())
        assertNotNull(files.file(f.id))
        days(2)
        assertEquals(1, files.sweep())
    }

    @Test
    fun `a clock put back starts a file's day again, not a year of it`() {
        keep("loose.txt")
        now += Duration.ofDays(365).toMillis()
        assertEquals(0, files.sweep())
        now -= Duration.ofDays(365).toMillis()
        assertEquals(0, files.sweep())
        days(1)
        assertEquals(1, files.sweep())
    }

    @Test
    fun `a file on the disk that nothing records goes once it is a day old`() {
        val stray = dir.resolve("outgoing").resolve("0b5b1a52-6c6e-4c1f-8a7d-2e9f1c3b5a7d")
        Files.writeString(stray, "x")
        assertEquals(0, files.sweep())
        Files.setLastModifiedTime(stray, FileTime.fromMillis(now - Duration.ofDays(2).toMillis()))
        assertEquals(1, files.sweep())
        assertTrue(onDisk().isEmpty())
    }

    @Test
    fun `signing out takes the account's files with its drafts, and leaves one another account's draft has`() {
        val other = Ids.account("bob@example.org")
        store.saveAccount(AccountNode(id = other, provider = "gmail", email = "bob@example.org"))
        val (mine, both, theirs) = listOf(keep("mine.txt"), keep("both.txt"), keep("theirs.txt"))
        draft("d1", mine.id, both.id)
        draft("d2", both.id, theirs.id, account = other)
        ContentFiles(dir).delete(store.removeAccount(acct))
        assertEquals(setOf(both.id, theirs.id), onDisk())
        assertEquals(listOf(both.id), files.kept(listOf(mine.id, both.id)).map { it.id })
    }

    @Test
    fun `a message changed only by its files since it went is kept, with the files it has now`() {
        val (a, b) = listOf(keep("a.txt"), keep("b.txt"))
        draft("d1", a.id)
        fun edited(vararg files: String) = DraftNode(id = "e1", rev = 1, account = acct, kind = "new", route = "new", attachments = files.toList(), modifiedAt = 1)
        val kept = store.keepEdited(edited(a.id, b.id), "d1")!!
        assertEquals(listOf(a.id, b.id), kept.attachments)
        // Its files not those of the draft it was written in: that one has changed yet again, and stays.
        assertNotNull(store.draft("d1"))
        store.removeDraft("e1", DraftTombstoneNode.DISCARDED)
        assertNotEquals(store.draft("d1")!!.sendDigest("s", acct), edited(a.id, b.id).sendDigest("s", acct))
    }

    @Test
    fun `a message whose From alone changed since it went is kept with the address it has now (#275)`() {
        draft("d1")
        val edited = store.draft("d1")!!.copy(id = "e1", rev = 1, fromAddress = "shop@example.net")
        assertEquals("shop@example.net", store.keepEdited(edited, "d1")!!.fromAddress)
        // The one it was written in goes from another address: it has changed yet again, and stays.
        assertNotNull(store.draft("d1"))
    }
}
