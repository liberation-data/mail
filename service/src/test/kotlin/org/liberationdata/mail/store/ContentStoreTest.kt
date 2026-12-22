package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.search.DrivineSearch
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.sync.Download
import org.liberationdata.mail.sync.Preload
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Bodies, attachments and files through a temp store, and what the store tells listeners. */
class ContentStoreTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private val acct = Ids.account("me@example.com")

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("content-test")
        store = MailStore(dir.resolve("mail.db"))
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        store.close()
        dir.deleteRecursively()
    }

    private fun gm(id: String, thread: String, at: Long, labels: List<String>, from: String = "Ada <ada@example.org>", mime: String = "multipart/mixed") =
        GmailMessage(id, thread, labels, "snippet $id", at, 100, mime, mapOf("from" to from, "to" to "me@example.com", "subject" to "Subject $id"))

    private fun mid(id: String) = Ids.message(acct, id)
    private fun tid(id: String) = Ids.thread(acct, id)

    @Test
    fun `bodies and attachments round-trip, and set what the thread lists`() {
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX"))), Mapping.parse(acct, gm("m2", "t2", 2000, listOf("INBOX")))))
        // Before bodies, multipart/mixed is a guess that there are files.
        assertEquals(true, store.thread(tid("t1"))!!.hasAttachments)
        assertEquals(listOf("m2", "m1"), store.unbodied(acct, 10).map { it.providerId })

        val events = mutableListOf<Pair<Changes.Kind, Set<String>>>()
        store.changes.listen { k, ids -> events += k to ids }.use {
            store.saveContent(listOf(
                MailStore.Content(mid("m1"), tid("t1"), BodyNode(mid("m1"), tid("t1"), acct, 1000, "Subject m1", "Ada ada@example.org", "The kiwi report", true, null), listOf(
                    AttachmentNode("${mid("m1")}:a:1", mid("m1"), acct, tid("t1"), 1000, "1", "A1", "Report.pdf", "application/pdf", 48000, inline = false, listed = true),
                    AttachmentNode("${mid("m1")}:a:0.1", mid("m1"), acct, tid("t1"), 1000, "0.1", "A0", "logo.png", "image/png", 2000, contentId = "logo", inline = true, listed = false),
                )),
                // m2 was multipart/mixed with nothing attached after all.
                MailStore.Content(mid("m2"), tid("t2"), BodyNode(mid("m2"), tid("t2"), acct, 2000, "Subject m2", "Ada", "Nothing here", true, null), emptyList()),
            ))
        }
        assertEquals(listOf(Changes.Kind.CONTENT to setOf(tid("t1"), tid("t2"))), events)
        assertTrue(store.unbodied(acct, 10).isEmpty())
        assertEquals(true, store.thread(tid("t1"))!!.hasAttachments)
        assertEquals(false, store.thread(tid("t2"))!!.hasAttachments)
        assertEquals(listOf(tid("t1")), store.threads(acct, Place.MEDIA, 10, null).map { it.id })

        val files = store.attachmentsOf(listOf(mid("m1")))[mid("m1")]!!
        assertEquals(listOf("0.1", "1"), files.map { it.partId }) // MIME order
        assertEquals("The kiwi report", store.bodies(listOf(mid("m1")))[mid("m1")]!!.text)

        // A file fetched, then the message's content saved again: the file stays.
        store.setFile("${mid("m1")}:a:1", "files/ab/x", at = 5)
        store.saveContent(listOf(MailStore.Content(mid("m1"), tid("t1"), null, listOf(files[1].copy(localPath = null)))))
        assertEquals("files/ab/x", store.attachment("${mid("m1")}:a:1")!!.localPath)

        val counts = store.contentCounts(acct)
        assertEquals(MailStore.ContentCounts(bodies = 2, bodyless = 0, waiting = 0, attachments = 2, listed = 1, files = 1), counts)
        // OWNS, IN_THREAD, SENT, TO and LABELLED for each message, then HAS_BODY twice and HAS_ATTACHMENT twice: once
        // each, however often saved.
        assertEquals(14, store.count("MATCH ()-[e]->() RETURN count(e)", emptyMap()))

        // The recent files to fetch ahead: only the one without a file, in the window.
        assertEquals(listOf("${mid("m1")}:a:0.1"), store.filesToPreload(acct, since = 0, limit = 10).map { it.id })
        assertTrue(store.filesToPreload(acct, since = 1001, limit = 10).isEmpty())
        store.markFileFailed("${mid("m1")}:a:0.1")
        assertTrue(store.filesToPreload(acct, since = 0, limit = 10).isEmpty())
    }

    @Test
    fun `a sent thread with a reply is in Sent and the Inbox`() {
        store.saveFetched(acct, listOf(
            Mapping.parse(acct, gm("m1", "t1", 1000, listOf("SENT"), from = "me@example.com")),
            Mapping.parse(acct, gm("m2", "t1", 2000, listOf("INBOX"))),
            Mapping.parse(acct, gm("m3", "t2", 3000, listOf("SENT"), from = "me@example.com")),
            Mapping.parse(acct, gm("m4", "t3", 4000, listOf("INBOX"))),
        ))
        assertEquals(listOf("t3", "t1"), store.threads(acct, Place.INBOX, 10, null).map { it.providerId })
        assertEquals(listOf("t2", "t1"), store.threads(acct, Place.SENT, 10, null).map { it.providerId })
        assertEquals(2, store.placeCount(acct, Place.SENT))
        // Summaries from before inSent existed are worked out again, once.
        assertEquals(0, store.resummarise(acct))
    }

    @Test
    fun `message HTML and files on disk, owner-only`() {
        val files = ContentFiles(dir.resolve("data"))
        val rel = files.saveHtml("m1", "<p>Hi</p>")
        assertEquals("<p>Hi</p>", files.html(rel))
        assertFalse("m1" in rel)
        val f = files.saveFile("a:1", byteArrayOf(1, 2, 3))
        assertEquals(listOf<Byte>(1, 2, 3), Files.readAllBytes(files.file(f)!!).toList())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(files.file(f)!!)))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("data/files"))))
        assertNull(files.file("../mail.db"))
        assertNull(files.html("bodies/00/none.html.gz"))
    }

    @Test
    fun `the search index finds bodies by words, subject and sender, best first`() {
        SearchIndex(dir.resolve("search.db")).use { idx ->
            idx.index(listOf(
                BodyNode("b1", "t1", acct, 1, "Lunch on Friday", "Ada ada@example.org", "Shall we try the new place by the river? Kiwi smoothies.", true),
                BodyNode("b2", "t2", acct, 2, "Invoice 42", "Billing billing@example.com", "Your invoice for December is attached.", true),
                BodyNode("b3", "t2", acct, 3, "Re: Invoice 42", "Bo", "Paid, thanks. Café receipts too.", true),
            ))
            assertEquals(3, idx.count())
            assertEquals(listOf("b1"), idx.search("kiwi", 10).map { it.messageId })
            assertEquals(listOf("b1"), idx.search("ada river", 10).map { it.messageId })
            // The subject counts most; the words of a search typed so far match as a start.
            assertEquals("b2", idx.search("invoice", 10).first().messageId)
            assertEquals(listOf("b2", "b3").toSet(), idx.search("invo", 10).map { it.messageId }.toSet())
            assertEquals(listOf("b3"), idx.search("cafe", 10).map { it.messageId })
            assertTrue(idx.search("\"; DROP TABLE doc; --", 10).isEmpty())
            assertTrue(idx.search("   ", 10).isEmpty())
            assertTrue("Kiwi" in idx.search("kiwi", 10).single().passage!!)
            // Indexing a body again replaces it.
            idx.index(listOf(BodyNode("b1", "t1", acct, 1, "Lunch", "Ada", "Pears instead.", true)))
            assertTrue(idx.search("kiwi", 10).isEmpty())
            assertEquals(3, idx.count())
        }
        // Drivine's own full-text index finds the same, by loadMatching.
        store.saveFetched(acct, listOf(Mapping.parse(acct, gm("m1", "t1", 1000, listOf("INBOX")))))
        store.saveContent(listOf(MailStore.Content(mid("m1"), tid("t1"), BodyNode(mid("m1"), tid("t1"), acct, 1000, "Lunch", "Ada", "Kiwi smoothies by the river.", true), emptyList())))
        val hit = DrivineSearch(store).search("kiwi", 10).single()
        assertEquals(mid("m1"), hit.messageId)
        assertEquals("Kiwi smoothies by the river.", hit.passage)
    }

    @Test
    fun `files are fetched ahead as Download says - recent is the last 90 days, all every one, opened none`() {
        val day = 86_400_000L
        val now = 1000L * day
        val a = AttachmentNode("a", "m", at = now - 3 * day)
        assertTrue(Preload.wanted(a, now))
        assertTrue(Preload.wanted(a.copy(at = now - 90 * day), now))
        assertFalse(Preload.wanted(a.copy(at = now - 90 * day - 1), now))
        assertFalse(Preload.wanted(a.copy(localPath = "files/x"), now))
        assertFalse(Preload.wanted(a.copy(failed = true), now))
        assertFalse(Preload.wanted(a.copy(at = null), now))
        assertTrue(Preload.wanted(a.copy(at = now - 900 * day), now, Download.ALL))
        assertFalse(Preload.wanted(a.copy(at = null), now, Download.ALL))
        assertFalse(Preload.wanted(a, now, Download.OPENED))
        assertNull(Preload.since(now, Download.OPENED))
        assertEquals(Download.RECENT, Download.DEFAULT)
        assertEquals(Download.ALL, Download.of("all"))
        assertNull(Download.of("everything"))
    }
}
