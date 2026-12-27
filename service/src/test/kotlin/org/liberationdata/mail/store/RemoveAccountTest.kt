package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.search.FileDoc
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.sync.SyncState
import org.liberationdata.mail.sync.deleteMessages
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Signing out: one account's mail, files and index entries go, and another's stay. */
class RemoveAccountTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private lateinit var files: ContentFiles
    private lateinit var index: SearchIndex
    private val gone = Ids.account("gone@example.com")
    private val kept = Ids.account("kept@example.com")

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("remove-account-test")
        store = MailStore(dir.resolve("mail.db"))
        files = ContentFiles(dir)
        index = SearchIndex(dir.resolve("search.db"))
        for ((acct, email) in listOf(gone to "gone@example.com", kept to "kept@example.com")) {
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = email))
            val m = Ids.message(acct, "m1")
            val t = Ids.thread(acct, "t1")
            store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m1", "t1", listOf("INBOX"), "kiwi", 1000, 100, "multipart/mixed", mapOf("from" to "Ada <ada@example.org>", "to" to email, "subject" to "Kiwi")))))
            val html = files.saveHtml(m, "<p>kiwi</p>")
            val file = files.saveFile("$m:a:1", byteArrayOf(1, 2, 3))
            val body = BodyNode(m, t, acct, 1000, "Kiwi", "Ada ada@example.org", "The kiwi report", false, html)
            store.saveContent(listOf(MailStore.Content(m, t, body, listOf(
                AttachmentNode("$m:a:1", m, acct, t, 1000, "1", "A1", "Kiwi.pdf", "application/pdf", 3, inline = false, listed = true, localPath = file),
            ))))
            index.index(listOf(body))
            index.indexFiles(listOf(FileDoc("$m:a:1", m, t, "Kiwi.pdf", "Kiwi", "Ada")))
        }
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        index.close()
        store.close()
        dir.deleteRecursively()
    }

    @Test
    fun `an account's mail, files and index entries go, and the other account's stay`() {
        val paths = store.removeAccount(gone)
        assertEquals(2, paths.size)
        files.delete(paths)

        assertNull(store.account(gone))
        assertNull(store.thread(Ids.thread(gone, "t1")))
        assertTrue(paths.all { files.file(it) == null })
        index.removeAccount(gone)
        assertEquals(listOf(Ids.message(kept, "m1")), index.search("kiwi", 10).map { it.messageId })
        assertEquals(1L, index.fileCount())

        assertNotNull(store.account(kept))
        assertNotNull(store.thread(Ids.thread(kept, "t1")))
        assertEquals(1, store.accounts().size)
    }

    @Test
    fun `its messages go first, whole conversations at a time, with others' writes between, and it is synced from the start if that is all (#678)`() {
        val m = { n: Int -> Ids.message(gone, "m$n") }
        // m1 and m2 are of one conversation, m3 to m5 of others.
        store.saveFetched(gone, (2..5).map { n ->
            Mapping.parse(gone, GmailMessage("m$n", if (n == 2) "t1" else "t$n", listOf("INBOX"), "kiwi", 1000L * n, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "to" to "gone@example.com", "subject" to "Kiwi $n")))
        })
        store.saveAccount(store.account(gone)!!.copy(phase = "ready", historyId = "7", notYet = listOf("x"), lastSyncAt = 5, subjectsJoined = true))
        store.saveFolder(FolderNode(id = "$gone:f:inbox", account = gone, role = "inbox", name = "INBOX", uidValidity = 9, lastUid = 3, complete = true, delta = "next"))
        val before = store.bodies(listOf(m(1))).values.single().htmlFile!!
        val told = mutableListOf<List<String>>()
        val named = mutableListOf<List<String>>()
        store.removeMessages(gone, batch = 2, named = { paths ->
            // In the write that forgets them: not committed yet, so read by nobody else.
            if (paths.isNotEmpty()) assertTrue(CompletableFuture.supplyAsync { store.messages(listOf(m(1))) }.get(30, TimeUnit.SECONDS).isNotEmpty())
            named += paths
        }) { ids, paths ->
            assertEquals(named.last(), paths)
            assertTrue(store.messages(ids).isEmpty())
            // Another account's change isn't kept waiting.
            CompletableFuture.runAsync { store.saveAccount(store.account(kept)!!.copy(messagesTotal = told.size.toLong())) }.get(30, TimeUnit.SECONDS)
            told += ids
        }
        assertEquals((1..5).map(m), told.flatten().sorted())
        assertEquals(setOf(m(1), m(2)), told.single { m(1) in it }.toSet())
        assertTrue(told.all { it.size <= 2 }, "$told")
        assertTrue(before in named.flatten())
        // As far as it got, the account is there, with nothing that says its mail is.
        val left = store.account(gone)!!
        assertEquals(SyncState.New, SyncState.of(left.phase, left.startHistoryId, left.listPageToken, left.listed, left.historyId, left.relabel))
        assertEquals(listOf(null, null, "gone@example.com", true), listOf(left.notYet, left.lastSyncAt, left.email, left.subjectsJoined))
        assertEquals(FolderNode(id = "$gone:f:inbox", account = gone, role = "inbox", name = "INBOX", uidValidity = 9), store.folders(gone).single())
        assertNull(store.thread(Ids.thread(gone, "t1")))
        assertNotNull(store.thread(Ids.thread(kept, "t1")))
        store.removeAccount(gone)
        assertEquals(listOf(kept), store.accounts().map { it.id })
    }

    @Test
    fun `stopped partway, what is counted of the account is put right by the next start's checks, and another's stays right (#678)`() {
        store.saveFetched(gone, (2..5).map { n ->
            Mapping.parse(gone, GmailMessage("m$n", "t$n", listOf("INBOX"), "kiwi", 1000L * n, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "to" to "gone@example.com", "subject" to "Kiwi $n")))
        })
        fun counted(account: String) = store.placeCount(account, Place.INBOX) to store.correspondents(account).first.sumOf { it.count }
        assertEquals(5L to 5, counted(gone))
        var parts = 0
        assertFailsWith<IllegalStateException> { store.removeMessages(gone, batch = 2, named = {}) { _, _ -> if (++parts == 2) error("stopped") } }
        assertEquals(1L to 1, counted(kept))
        store.keepListings(); store.keepPeople(); store.keepReads()
        assertEquals(1L to 1, counted(gone))
        assertEquals(1L to 1, counted(kept))
        assertEquals(1, store.threads(gone, Place.INBOX, 10, null).size)
    }

    @Test
    fun `a deleted message's body, files' records, files and index entries go, and another message's stay`() {
        val m = Ids.message(gone, "m1")
        val other = Ids.message(kept, "m1")
        val html = store.bodies(listOf(m)).values.single().htmlFile!!
        val file = store.attachment("$m:a:1")!!.localPath!!
        store.deleteMessages(listOf(m)) { ids, paths -> files.delete(paths); index.removeMessages(ids) }

        assertTrue(store.messages(listOf(m)).isEmpty())
        assertTrue(store.bodies(listOf(m)).isEmpty())
        assertNull(store.attachment("$m:a:1"))
        assertNull(files.file(html))
        assertNull(files.file(file))
        assertEquals(listOf(other), index.search("kiwi", 10).map { it.messageId })
        assertEquals(listOf("$other:a:1"), index.searchFiles("kiwi", 10).map { it.attachmentId })

        val kept = store.bodies(listOf(other)).values.single()
        assertNotNull(files.file(kept.htmlFile!!))
        assertNotNull(files.file(store.attachment("$other:a:1")!!.localPath!!))
        // The account itself stays.
        assertNotNull(store.account(gone))
    }

    @Test
    fun `a path outside the store's folder is never deleted`() {
        val outside = Files.createTempFile("outside", ".txt")
        try {
            files.delete(listOf("../" + outside.fileName, outside.toString()))
            assertTrue(Files.exists(outside))
        } finally {
            Files.deleteIfExists(outside)
        }
    }

    @Test
    fun `a reply being written keeps what it says of the message it answers, should its account stay after all (#678)`() {
        store.saveFetched(gone, listOf(Mapping.parse(gone, GmailMessage("m2", "t2", listOf("INBOX"), "kiwi", 2000, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "to" to "gone@example.com", "subject" to "Pears", "message-id" to "<pears@example.org>", "references" to "<first@example.org>")))))
        val m = Ids.message(gone, "m2")
        store.saveDraftIfNewer(DraftNode(id = "d", rev = 1, account = gone, kind = "reply", route = "reply", inReplyTo = m, modifiedAt = 1))
        val said = store.answered(gone, m, store.draft("d"))!!
        assertEquals("pears@example.org", said.messageId)
        assertFailsWith<IllegalStateException> { store.removeMessages(gone, named = {}) { _, _ -> error("stopped") } }
        assertTrue(store.messages(listOf(m)).isEmpty())
        val kept = store.answered(gone, m, store.draft("d"))
        assertEquals(said.messageId to said.references, kept?.let { it.messageId to it.references })
    }

    @Test
    fun `the start's check of an account signed out of as it ran writes nothing of it (#184)`() {
        store.removeAccount(kept)
        // Its mail waits for its bodies in spans the check read, and would note; signed out of before it does.
        store.saveFetched(gone, listOf(Mapping.parse(gone, GmailMessage("m2", "t2", listOf("INBOX"), "kiwi", 2000, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "subject" to "Pears")))))
        var asked = 0
        val spans = { store.rowsForTest("MATCH (s:UnbodiedSpan {account: \$a}) RETURN {id: s.id}", mapOf("a" to gone)) }
        assertEquals(1, spans().size)
        // Asked before each account, and again before its sums.
        store.keepReads { if (++asked == 2) store.removeAccount(gone); false }
        assertNull(store.account(gone))
        assertEquals(emptyList(), spans())
    }
}
