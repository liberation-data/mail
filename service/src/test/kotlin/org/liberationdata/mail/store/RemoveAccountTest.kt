package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.search.FileDoc
import org.liberationdata.mail.search.SearchIndex
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun `a path outside the store's folder is never deleted`() {
        val outside = Files.createTempFile("outside", ".txt")
        try {
            files.delete(listOf("../" + outside.fileName, outside.toString()))
            assertTrue(Files.exists(outside))
        } finally {
            Files.deleteIfExists(outside)
        }
    }
}
