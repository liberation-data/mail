package org.liberationdata.mail.drafts

import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** When the uploader uploads (#43), and what a failure or a refused sign-in does: against a server in memory, on a made-up clock. */
class DraftUploaderTest {
    private val dir = Files.createTempDirectory("draft-uploader-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account("me@example.com")
    private var now = 1_000_000L
    private val id = "d0000000-0000-4000-8000-000000000001"

    /** Copies by id; what each call did, in order. */
    private val copies = LinkedHashMap<String, String>()
    private val calls = mutableListOf<String>()
    private var failWith: Exception? = null
    private var n = 0

    private val server = object : DraftServer {
        override fun state(h: CopyHandle) = if (h.id in copies) CopyState.SAME else CopyState.MISSING
        override fun find(messageId: String): CopyHandle? = null
        override fun create(m: CopyMessage, messageId: String): CopyHandle {
            calls += "create"
            failWith?.let { throw it }
            val c = "c${++n}"
            copies[c] = String(m.rfc5322)
            return CopyHandle(c, null, messageId)
        }
        override fun replace(h: CopyHandle, m: CopyMessage): CopyHandle {
            calls += "replace"
            failWith?.let { throw it }
            copies[h.id!!] = String(m.rfc5322)
            return h
        }
        override fun remove(h: CopyHandle) {
            calls += "remove"
            copies.remove(h.id)
        }
        override fun adopt(message: MessageNode): CopyHandle? = null
        override fun storedAs(h: CopyHandle): String? = null
    }

    private val logged = mutableListOf<String>()
    private val uploader = DraftUploader(acct, store, server, log = { logged += it }, clock = { now })

    init {
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @AfterTest
    fun stop() = store.close()

    private fun save(rev: Long, open: Boolean = true, subject: String = "Secret plans") =
        store.saveDraftIfNewer(DraftNode(id = id, rev = rev, account = acct, kind = "new", route = "new", subject = subject, html = "<p>v$rev</p>", open = open, modifiedAt = now))

    @Test
    fun `typing uploads 15 s after the last change, and at least every 60 s, a closed window at once`() {
        save(1)
        uploader.round()
        assertTrue(calls.isEmpty())
        // Typing on: each change puts it off, but not past a minute from the first one not uploaded.
        for (rev in 2L..6L) {
            now += 10_000
            save(rev)
            uploader.round()
        }
        assertTrue(calls.isEmpty())
        now += 10_000
        save(7)
        uploader.round()
        assertEquals(listOf("create"), calls)
        assertEquals(7, store.draft(id)!!.serverRev)
        // Then quiet for 15 s after the last change.
        now += 1_000
        save(8)
        uploader.round()
        assertEquals(1, calls.size)
        now += 15_000
        uploader.round()
        assertEquals(listOf("create", "replace"), calls)
        // The window closed: at once.
        now += 1_000
        save(9, open = false)
        uploader.round()
        assertEquals(listOf("create", "replace", "replace"), calls)
    }

    @Test
    fun `a failed upload keeps the draft, is tried again later with backoff, and logs no text`() {
        save(1, open = false)
        failWith = IOException("Secret plans in the server's words")
        uploader.round()
        assertEquals(1, calls.size)
        assertEquals("<p>v1</p>", store.draft(id)!!.html)
        // Not before its retry is due.
        now += 10_000
        uploader.round()
        assertEquals(1, calls.size)
        now += 25_000
        failWith = null
        uploader.round()
        assertEquals(2, calls.size)
        assertEquals(1, store.draft(id)!!.serverRev)
        assertTrue(logged.isNotEmpty() && logged.none { "Secret" in it })
    }

    @Test
    fun `a refused sign-in stops uploading for the run`() {
        save(1, open = false)
        failWith = DraftSignInRefused("no")
        uploader.round()
        assertTrue(uploader.refused)
        assertEquals(0L, store.draft(id)!!.serverRev)
    }

    @Test
    fun `quitting uploads at once what isn't due yet, and a closed uploader does nothing more`() {
        save(1)
        val running = DraftUploader(acct, store, server, log = { logged += it }, clock = { now }).start()
        try {
            running.flush(10_000)
            assertEquals(listOf("create"), calls)
            assertEquals(1, store.draft(id)!!.serverRev)
        } finally {
            running.close()
        }
        save(2, open = false)
        running.wake()
        running.flush(1_000)
        assertEquals(listOf("create"), calls)
    }
}
