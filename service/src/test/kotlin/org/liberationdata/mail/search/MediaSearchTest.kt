package org.liberationdata.mail.search

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.PageCursor
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Media's kind and search in the service, over a temp store of made-up mail. */
class MediaSearchTest {
    private val store = MailStore(Files.createTempDirectory("media-test").resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private val other = Ids.account("other@example.com")

    /** A message with [files] (name to MIME type), in [thread], at [at]. */
    private fun mail(account: String, id: String, thread: String, at: Long, from: String, subject: String, files: List<Pair<String, String>>, labels: List<String> = listOf("INBOX")) {
        store.saveFetched(account, listOf(Mapping.parse(account, GmailMessage(id, thread, labels, "snippet", at, 100, "multipart/mixed", mapOf("from" to from, "to" to "Me <me@example.com>", "subject" to subject)))))
        val m = Ids.message(account, id)
        val t = Ids.thread(account, thread)
        store.saveContent(listOf(MailStore.Content(m, t, null, files.mapIndexed { i, (name, type) ->
            AttachmentNode("$m:a:$i", m, account, t, at, "$i", null, name, type, 3, inline = false, listed = true)
        })))
    }

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com", phase = "ready", historyId = "1"))
        mail(acct, "m1", "falls", 1000, "Lena Berg <lena@example.org>", "Photos from the falls", listOf("IMG_4471.jpg" to "image/jpeg", "IMG_4472.jpg" to "image/jpeg"))
        mail(acct, "m2", "lease", 2000, "Tess Calder <tess@harbourside.example>", "Your lease", listOf("Lease.docx" to "application/octet-stream", "Invoice_0412.pdf" to "application/pdf"))
        mail(acct, "m3", "tunes", 3000, "Bo <bo@example.net>", "Songs", listOf("song.mp3" to "audio/mpeg", "archive.zip" to "application/zip"))
        // A file inline in a picture-less body is not listed, so not in Media.
        store.saveContent(listOf(MailStore.Content(Ids.message(acct, "m3"), Ids.thread(acct, "tunes"), null, listOf(
            AttachmentNode("${Ids.message(acct, "m3")}:a:9", Ids.message(acct, "m3"), acct, Ids.thread(acct, "tunes"), 3000, "9", null, "logo.png", "image/png", 3, inline = true, listed = false),
        ))))
        // In the Trash: a thread all of it there, and a trashed message of a live thread.
        mail(acct, "m4", "binned", 4000, "Lena Berg <lena@example.org>", "Old photos", listOf("IMG_0001.jpg" to "image/jpeg"), labels = listOf("TRASH"))
        mail(acct, "m5", "falls", 5000, "Lena Berg <lena@example.org>", "Re: Photos from the falls", listOf("IMG_9999.jpg" to "image/jpeg"), labels = listOf("TRASH"))
        // Another account's, not asked for.
        mail(other, "o1", "elsewhere", 6000, "Lena Berg <lena@example.org>", "Photos", listOf("IMG_5555.jpg" to "image/jpeg"))
    }

    @AfterTest
    fun close() = store.close()

    private fun names(page: MediaSearch.Page) = page.files.map { it.file.name.orEmpty() }

    @Test
    fun `every listed file of Media, newest first, outside the Trash and other accounts`() {
        val page = MediaSearch(store).find(setOf(acct), MediaKind.ALL, "", 50)
        assertEquals(listOf("song.mp3", "archive.zip", "Lease.docx", "Invoice_0412.pdf", "IMG_4471.jpg", "IMG_4472.jpg").sorted(), names(page).sorted())
        assertEquals(listOf(3000L, 3000L, 2000L, 2000L, 1000L, 1000L), page.files.map { it.file.at })
        assertNull(page.next)
        assertEquals(Ids.thread(acct, "falls"), page.files.last().thread.id)
    }

    @Test
    fun `a kind - photos, documents by type or name, and every other file`() {
        val search = MediaSearch(store)
        assertEquals(setOf("IMG_4471.jpg", "IMG_4472.jpg"), names(search.find(setOf(acct), MediaKind.PHOTO, "", 50)).toSet())
        assertEquals(setOf("Lease.docx", "Invoice_0412.pdf"), names(search.find(setOf(acct), MediaKind.DOCUMENT, "", 50)).toSet())
        assertEquals(setOf("song.mp3", "archive.zip"), names(search.find(setOf(acct), MediaKind.FILE, "", 50)).toSet())
    }

    @Test
    fun `words - every one, case aside, in the name, the subject or the sender`() {
        val search = MediaSearch(store)
        fun find(q: String, kind: MediaKind = MediaKind.ALL) = names(search.find(setOf(acct), kind, q, 50)).toSet()
        assertEquals(setOf("Invoice_0412.pdf"), find("INVOICE"))
        assertEquals(setOf("Invoice_0412.pdf"), find("voice")) // within a word, as the app's search was
        assertEquals(setOf("IMG_4471.jpg", "IMG_4472.jpg"), find("falls")) // the subject
        assertEquals(setOf("IMG_4471.jpg", "IMG_4472.jpg"), find("lena berg")) // the sender's name
        assertEquals(setOf("Lease.docx", "Invoice_0412.pdf"), find("harbourside")) // and address
        assertEquals(setOf("IMG_4471.jpg"), find("falls 4471"))
        assertEquals(emptySet(), find("falls zebra"))
        assertEquals(emptySet(), find("lease", MediaKind.PHOTO))
        assertEquals(setOf("Lease.docx"), find("lease docx", MediaKind.DOCUMENT))
        assertEquals(find(""), find("   "))
    }

    @Test
    fun `pages - each file once, in order, across batches and files of one message`() {
        val all = names(MediaSearch(store).find(setOf(acct), MediaKind.ALL, "", 50))
        // A batch of 1 and pages of 1, 2 and 4: the same files in the same order, whatever the sizes.
        for (batch in listOf(1, 2, 500)) for (limit in listOf(1, 2, 4)) {
            val search = MediaSearch(store, batch)
            val seen = mutableListOf<String>()
            var page = search.find(setOf(acct), MediaKind.ALL, "", limit)
            seen.addAll(names(page))
            while (page.next != null) {
                page = search.find(setOf(acct), MediaKind.ALL, "", limit, page.next)
                seen.addAll(names(page))
            }
            assertEquals(all, seen, "batch $batch, limit $limit")
        }
        // A narrow search reads on through the batches until a page is found.
        val narrow = MediaSearch(store, batch = 1).find(setOf(acct), MediaKind.PHOTO, "", 1)
        assertEquals(1, narrow.files.size)
        assertEquals(PageCursor(1000, narrow.files.single().file.id), narrow.next)
    }

    @Test
    fun `pages across accounts - one order, equal times by id, each file once`() {
        // At the very times of the first account's files, so a page's end falls between the two accounts'.
        mail(other, "o2", "there", 3000, "Bo <bo@example.net>", "Songs", listOf("b.zip" to "application/zip", "c.zip" to "application/zip"))
        mail(other, "o3", "there", 1000, "Bo <bo@example.net>", "Songs", listOf("d.zip" to "application/zip"))
        val both = setOf(acct, other)
        val all = MediaSearch(store).find(both, MediaKind.ALL, "", 50).files.map { it.file }
        assertEquals(10, all.size)
        assertEquals(all.sortedWith(compareByDescending<AttachmentNode> { it.at }.thenByDescending { it.id }).map { it.id }, all.map { it.id })
        for (batch in listOf(1, 3)) for (limit in listOf(1, 2, 3)) {
            val search = MediaSearch(store, batch)
            val pages = generateSequence(search.find(both, MediaKind.ALL, "", limit)) { p -> p.next?.let { search.find(both, MediaKind.ALL, "", limit, it) } }
            assertEquals(all.map { it.id }, pages.flatMap { p -> p.files.map { it.file.id } }.toList(), "batch $batch, limit $limit")
        }
    }

    @Test
    fun `a rare word reads a bounded number of files per request, then gives where to go on`() {
        // Reads at most 2 files a request: the first, of the newest two (no photos), is empty but not the end.
        val search = MediaSearch(store, batch = 1, scan = 2)
        var page = search.find(setOf(acct), MediaKind.PHOTO, "", 50)
        assertEquals(emptyList(), names(page))
        val seen = mutableListOf<String>()
        var requests = 1
        while (page.next != null) {
            page = search.find(setOf(acct), MediaKind.PHOTO, "", 50, page.next)
            seen.addAll(names(page))
            requests++
        }
        assertEquals(setOf("IMG_4471.jpg", "IMG_4472.jpg"), seen.toSet())
        assertEquals(2, seen.size)
        assert(requests <= 5) { "$requests requests" }
    }

    @Test
    fun `words are split at any space, as the app splits them (no-break, ideographic)`() {
        val search = MediaSearch(store)
        assertEquals(setOf("IMG_4471.jpg"), names(search.find(setOf(acct), MediaKind.ALL, "falls\u00A04471", 50)).toSet())
        assertEquals(setOf("IMG_4471.jpg"), names(search.find(setOf(acct), MediaKind.ALL, "falls\u30004471", 50)).toSet())
        // Case is folded as JavaScript's toLowerCase folds it: a dotted capital I is i and a combining dot, both sides.
        assertEquals(listOf("i\u0307stanbul"), MediaSearch.words("\u0130STANBUL"))
    }

    @Test
    fun `only the first 12 words count, as the app's filesMatching takes them`() {
        assertEquals(12, MediaSearch.MAX_WORDS)
        val words = (1..13).joinToString(" ") { "w$it" }
        assertEquals((1..12).map { "w$it" }, MediaSearch.words(words))
    }

    @Test
    fun `a cursor is a time and an id, which may hold colons`() {
        val c = PageCursor(1000, "gmail:me@example.com:m:1:a:0")
        assertEquals(c, PageCursor.parse(c.toString()))
        assertNull(PageCursor.parse("soon:x"))
        assertNull(PageCursor.parse("1000"))
        assertNull(PageCursor.parse("1000:"))
    }

    @Test
    fun `a file's kind, as the app's grid decides it`() {
        assertEquals(MediaKind.PHOTO, MediaKind.ofFile("image/jpeg", "a.jpg"))
        assertEquals(MediaKind.DOCUMENT, MediaKind.ofFile("application/pdf", "scan"))
        for (n in listOf("Lease.docx", "budget.XLSX", "deck.pptx", "notes.txt", "rows.csv", "letter.odt")) assertEquals(MediaKind.DOCUMENT, MediaKind.ofFile("application/octet-stream", n))
        for (n in listOf("song.mp3", "archive.zip", "invite.ics", "notes.txt.zip", "README")) assertEquals(MediaKind.FILE, MediaKind.ofFile("application/octet-stream", n))
        assertEquals(MediaKind.FILE, MediaKind.ofFile(null, null))
        assertEquals(MediaKind.of("document"), MediaKind.DOCUMENT)
        assertNull(MediaKind.of("pdf"))
    }
}
