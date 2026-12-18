package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.MAX_REFERENCES
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.gmail.withThreading
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Threads from headers, the fallback: a reply whose mail app sent no In-Reply-To or References joins, by its subject,
 * the conversation of what it answers, as JWZ's threading does; never on a common subject, between strangers, or
 * long after. And the counts that compare conversations with Gmail's threads.
 */
class SubjectThreadingTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private val home = Ids.account("me@example.com")
    private val work = Ids.account("me@work.example", "imap")
    private val day = 24L * 60 * 60 * 1000

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("subject-threading-test")
        store = MailStore(dir.resolve("mail.db"))
        store.saveAccount(AccountNode(id = home, provider = "gmail", email = "me@example.com"))
        store.saveAccount(AccountNode(id = work, provider = "imap", email = "me@work.example"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        store.close()
        dir.deleteRecursively()
    }

    private fun save(
        account: String, id: String, thread: String, subject: String, at: Long,
        from: String = "Ada <ada@example.org>", to: String = "me@example.com", headers: Map<String, String> = emptyMap(),
        labels: List<String> = listOf("INBOX"),
    ) = store.saveFetched(account, listOf(Mapping.parse(account, GmailMessage(
        id, thread, labels, "s", at, 10, "text/plain",
        mapOf("from" to from, "to" to to, "subject" to subject, "message-id" to "<$id@x>") + headers,
    ))))

    private fun conv(account: String, thread: String) = store.thread(Ids.thread(account, thread))!!.conversationOf

    @Test
    fun `a subject is matched without its reply and forward prefixes, list tags, case or spacing`() {
        assertEquals("plans for friday", Subjects.key("Plans for Friday"))
        assertEquals("plans for friday", Subjects.key("Re: Fwd: AW: [team] Re[2]: SV:  Plans   for FRIDAY "))
        assertEquals("plans for friday", Subjects.key("RE(3)： plans for friday"))
        assertEquals("regarding friday", Subjects.key("Regarding Friday"), "a word that starts like a prefix is no prefix")
        for (generic in listOf(null, "", "   ", "Re:", "Re: Hi", "Fwd: (no subject)", "Re: ok", "Thanks!", "[list] Re: test", "Re: ???")) {
            assertNull(Subjects.key(generic), "$generic")
        }
        assertTrue(Subjects.isReply("Re: Plans"))
        assertTrue(Subjects.isReply("[team] Fwd: Plans"))
        assertTrue(Subjects.isReply("aw: Plans"))
        for (cjk in listOf("回复：会议纪要", "回覆: 会议纪要", "答复：会议纪要", "转发：会议纪要", "轉寄：会议纪要", "ＲＥ：会议纪要", "ＦＷ：会议纪要", "返信：会议纪要", "転送: 会议纪要", "회신: 会议纪要", "전달: 会议纪要")) {
            assertTrue(Subjects.isReply(cjk), cjk)
            assertEquals("会议纪要", Subjects.key(cjk), cjk)
        }
        assertFalse(Subjects.isReply("Plans"))
        assertFalse(Subjects.isReply("Regarding plans"))
        assertFalse(Subjects.isReply(null))
    }

    @Test
    fun `a long References keeps its first id and the latest, and the reply still answers the last`() {
        val refs = (1..60).joinToString(" ") { "<r$it@x>" }
        val m = MessageNode(id = "n", account = home, providerId = "p", threadId = "t", subject = "Re: Plans for Friday")
            .withThreading(mapOf("message-id" to "<n@x>", "references" to refs))
        assertEquals(MAX_REFERENCES, m.references!!.size)
        assertEquals("r1@x", m.references!!.first())
        assertEquals("r60@x", m.references!!.last())
        assertEquals("r12@x", m.references!![1])
        assertEquals("r60@x", m.inReplyTo)
        assertEquals("plans for friday", m.subjectKey)
    }

    @Test
    fun `a reply without threading headers joins what it answers by subject, in its own account only`() {
        save(home, "orig", "a", "Plans for Friday", 1000)
        save(home, "reply", "b", "Re: Plans for Friday", 1000 + day, from = "me@example.com", to = "ada@example.org")
        assertEquals(conv(home, "a"), conv(home, "b"))
        // In another account a subject alone joins nothing: a row's actions would reach that account's mail on a guess.
        save(home, "orig2", "c", "Plans for Saturday", 1000)
        save(work, "reply2", "d", "Re: Plans for Saturday", 1000 + day, from = "me@work.example", to = "ada@example.org")
        assertNotEquals(conv(home, "c"), conv(work, "d"))
        // Headers still join across accounts: they are exact.
        save(work, "reply3", "e", "Re: Plans for Saturday", 1000 + 2 * day, from = "me@work.example", to = "ada@example.org", headers = mapOf("in-reply-to" to "<orig2@x>"))
        assertEquals(conv(home, "c"), conv(work, "e"))
    }

    @Test
    fun `a reply held before what it answers joins it once it arrives`() {
        // Mail arrives newest first, so the reply is often stored first.
        save(home, "reply", "b", "Re: Plans for Friday", 1000 + day, from = "me@example.com", to = "ada@example.org")
        save(home, "orig", "a", "Plans for Friday", 1000)
        assertEquals(conv(home, "a"), conv(home, "b"))
    }

    @Test
    fun `a reply joins the latest earlier message with its subject, not every one`() {
        save(home, "old", "a", "Plans for Friday", 1000)
        save(home, "newer", "c", "Plans for Friday", 1000 + 2 * day)
        save(home, "reply", "b", "Re: Plans for Friday", 1000 + 3 * day, from = "me@example.com", to = "ada@example.org")
        assertEquals(conv(home, "c"), conv(home, "b"))
        assertNotEquals(conv(home, "a"), conv(home, "b"))
    }

    @Test
    fun `no join by subject on a common subject, without a reply prefix, long after, or between strangers`() {
        save(home, "o1", "a1", "Hi", 1000)
        save(home, "r1", "b1", "Re: Hi", 2000, from = "me@example.com", to = "ada@example.org")
        assertNotEquals(conv(home, "a1"), conv(home, "b1"), "too common")

        save(home, "o2", "a2", "Weekly figures", 1000)
        save(home, "r2", "b2", "Weekly figures", 2000)
        assertNotEquals(conv(home, "a2"), conv(home, "b2"), "two messages alike, neither says it is a reply")

        save(home, "o3", "a3", "Plans for the lake", 1000)
        save(home, "r3", "b3", "Re: Plans for the lake", 1000 + Subjects.WINDOW_MS + 1, from = "me@example.com", to = "ada@example.org")
        assertNotEquals(conv(home, "a3"), conv(home, "b3"), "too long after")

        save(home, "o4", "a4", "Your weekly digest", 1000, from = "News <news@example.net>")
        save(home, "r4", "b4", "Re: Your weekly digest", 2000, from = "Stranger <someone@example.com>", to = "list@example.net")
        assertNotEquals(conv(home, "a4"), conv(home, "b4"), "not between the same people")
    }

    @Test
    fun `the account's own address makes no one the same people`() {
        // One subject sent to two people apart: Ada's header-less reply answers hers, not Bob's, sent later.
        save(home, "toAda", "a", "Invoice December 2026", 1000, from = "me@example.com", to = "ada@example.org")
        save(home, "toBob", "b", "Invoice December 2026", 2000, from = "me@example.com", to = "bob@example.org")
        save(home, "fromAda", "c", "Re: Invoice December 2026", 3000, from = "ada@example.org", to = "me@example.com")
        assertEquals(conv(home, "a"), conv(home, "c"))
        assertNotEquals(conv(home, "b"), conv(home, "c"))
        // Two people write with one subject: the account's header-less reply to the first answers hers, not the later one's.
        save(home, "fromDi", "d", "Lake trip photos", 1000, from = "di@example.org")
        save(home, "fromCy", "e", "Lake trip photos", 2000, from = "cy@example.org")
        save(home, "toDi", "f", "Re: Lake trip photos", 3000, from = "Me <ME@example.com>", to = "di@example.org")
        assertEquals(conv(home, "d"), conv(home, "f"))
        assertNotEquals(conv(home, "e"), conv(home, "f"))
    }

    @Test
    fun `mail in Spam or the Trash is never joined by its subject, either side, either order`() {
        // What the reply would answer is only in Spam or the Trash (Gmail's labels; an IMAP Junk or Trash folder's).
        for ((i, bin) in listOf("SPAM", "TRASH").withIndex()) {
            save(home, "o$i", "a$i", "Plans for Friday $i", 1000, labels = listOf(bin))
            save(home, "r$i", "b$i", "Re: Plans for Friday $i", 2000, from = "me@example.com", to = "ada@example.org")
            assertNotEquals(conv(home, "a$i"), conv(home, "b$i"), "answering one in $bin")
            // The reply held first, then the earlier one.
            save(work, "r$i", "d$i", "Re: Plans for Saturday $i", 2000, from = "me@work.example", to = "ada@example.org")
            save(work, "o$i", "c$i", "Plans for Saturday $i", 1000, labels = listOf(bin))
            assertNotEquals(conv(work, "c$i"), conv(work, "d$i"), "answering one in $bin, held first")
            // The reply itself in Spam or the Trash, before and after what it would answer.
            save(home, "p$i", "e$i", "Plans for Sunday $i", 1000)
            save(home, "s$i", "f$i", "Re: Plans for Sunday $i", 2000, from = "ada@example.org", labels = listOf(bin))
            assertNotEquals(conv(home, "e$i"), conv(home, "f$i"), "a reply in $bin")
            save(work, "s$i", "h$i", "Re: Plans for Monday $i", 2000, from = "ada@example.org", labels = listOf(bin))
            save(work, "p$i", "g$i", "Plans for Monday $i", 1000)
            assertNotEquals(conv(work, "g$i"), conv(work, "h$i"), "a reply in $bin, held first")
        }
        // Nor by the pass over stored mail.
        store.joinStoredSubjects(home)
        store.joinStoredSubjects(work)
        assertNotEquals(conv(home, "a0"), conv(home, "b0"))
        assertNotEquals(conv(work, "g1"), conv(work, "h1"))
    }

    @Test
    fun `headers read again join by the stored labels, not those read before a move to the Trash`() {
        save(home, "orig", "a", "Plans for Friday", 1000)
        val old = MessageNode(
            id = Ids.message(home, "old"), account = home, providerId = "old", threadId = Ids.thread(home, "b"), fetched = true,
            at = 2000, labelIds = listOf("INBOX"), subject = "Re: Plans for Friday", fromEmail = "me@example.com", toEmails = listOf("ada@example.org"),
        )
        store.saveStubs(home, listOf(old))
        store.saveFetched(home, listOf(ParsedMessage(old, null, emptyList(), emptyList())))
        val read = store.threadingUnread(home, 10)
        // Moved to the Trash while its headers were asked for.
        store.saveFetched(home, listOf(ParsedMessage(old.copy(labelIds = listOf("TRASH")), null, emptyList(), emptyList())))
        store.saveThreading(read.map { it.withThreading(mapOf("message-id" to "<old@x>")) })
        assertNotEquals(conv(home, "a"), conv(home, "b"))
    }

    @Test
    fun `headers read again join by the stored labels, not those read before a move out of the Trash`() {
        save(home, "orig", "a", "Plans for Friday", 1000)
        val old = MessageNode(
            id = Ids.message(home, "old"), account = home, providerId = "old", threadId = Ids.thread(home, "b"), fetched = true,
            at = 2000, labelIds = listOf("TRASH"), subject = "Re: Plans for Friday", fromEmail = "me@example.com", toEmails = listOf("ada@example.org"),
        )
        store.saveStubs(home, listOf(old))
        store.saveFetched(home, listOf(ParsedMessage(old, null, emptyList(), emptyList())))
        val read = store.threadingUnread(home, 10)
        // Moved out of the Trash while its headers were asked for.
        store.saveFetched(home, listOf(ParsedMessage(old.copy(labelIds = listOf("INBOX")), null, emptyList(), emptyList())))
        store.saveThreading(read.map { it.withThreading(mapOf("message-id" to "<old@x>")) })
        assertEquals(conv(home, "a"), conv(home, "b"))
    }

    @Test
    fun `a reply with threading headers is threaded by them alone, even when what they name isn't held`() {
        save(home, "orig", "a", "Plans for Friday", 1000)
        save(home, "reply", "b", "Re: Plans for Friday", 2000, from = "me@example.com", to = "ada@example.org", headers = mapOf("in-reply-to" to "<elsewhere@x>"))
        assertNotEquals(conv(home, "a"), conv(home, "b"))
    }

    @Test
    fun `a copy of the reply in another account is not what it answers`() {
        // The same header-less reply in both accounts is one message (one Message-ID), joined by that: the home copy
        // joins what it answers by subject, and the work copy that conversation by its Message-ID.
        save(home, "orig", "a", "Plans for Friday", 1000)
        save(home, "reply", "b", "Re: Plans for Friday", 2000, from = "me@example.com", to = "ada@example.org")
        save(work, "reply", "c", "Re: Plans for Friday", 2000, from = "me@example.com", to = "ada@example.org")
        assertEquals(conv(home, "a"), conv(home, "b"))
        assertEquals(conv(home, "a"), conv(work, "c"))
    }

    @Test
    fun `mail whose headers aren't read yet keeps Gmail's thread until they are`() {
        save(home, "orig", "a", "Plans for Friday", 1000)
        val old = MessageNode(
            id = Ids.message(home, "old"), account = home, providerId = "old", threadId = Ids.thread(home, "b"), fetched = true,
            at = 2000, labelIds = listOf("INBOX"), subject = "Re: Plans for Friday", fromEmail = "me@example.com", toEmails = listOf("ada@example.org"),
        )
        store.saveStubs(home, listOf(old))
        store.saveFetched(home, listOf(ParsedMessage(old, null, emptyList(), emptyList())))
        assertNotEquals(conv(home, "a"), conv(home, "b"))
        // Read again: it has none, so its subject joins it.
        store.saveThreading(store.threadingUnread(home, 10).map { it.withThreading(mapOf("message-id" to "<old@x>")) })
        assertEquals(conv(home, "a"), conv(home, "b"))
    }

    @Test
    fun `mail stored before subjects were keyed is joined by one pass`() {
        // As an older Mail stored them: headers read, no subject key.
        fun stored(id: String, thread: String, subject: String, at: Long, from: String, to: String) = MessageNode(
            id = Ids.message(work, id), account = work, providerId = id, threadId = Ids.thread(work, thread), fetched = true, at = at,
            labelIds = listOf("INBOX"), subject = subject, fromEmail = from, toEmails = listOf(to), messageId = "$id@x", idsRead = true,
        )
        val ms = listOf(
            stored("reply", "b", "Re: Plans for Friday", 2000, "me@work.example", "ada@example.org"),
            stored("orig", "a", "Plans for Friday", 1000, "ada@example.org", "me@work.example"),
            stored("other", "c", "Re: Something else entirely", 3000, "me@work.example", "ada@example.org"),
        )
        store.saveStubs(work, ms)
        store.saveFetched(work, ms.map { ParsedMessage(it, null, emptyList(), emptyList()) })
        assertNotEquals(conv(work, "a"), conv(work, "b"))
        assertEquals(2, store.joinStoredSubjects(work, batch = 1), "the two header-less replies looked at")
        assertEquals(conv(work, "a"), conv(work, "b"))
        assertEquals(Ids.thread(work, "c"), conv(work, "c"), "nothing to answer")
        // Another account's message with the subject is never what the pass joins a reply to.
        save(home, "elsewhere", "h", "Lunch at the lake", 1000, from = "ada@example.org")
        val late = stored("late", "l", "Re: Lunch at the lake", 2000, "me@work.example", "ada@example.org")
        store.saveStubs(work, listOf(late))
        store.saveFetched(work, listOf(ParsedMessage(late, null, emptyList(), emptyList())))
        store.joinStoredSubjects(work)
        assertNotEquals(conv(home, "h"), conv(work, "l"))
    }

    @Test
    fun `the pass over stored mail ends between batches once asked to stop`() {
        fun stored(id: String, thread: String, subject: String, at: Long, from: String, to: String) = MessageNode(
            id = Ids.message(work, id), account = work, providerId = id, threadId = Ids.thread(work, thread), fetched = true, at = at,
            labelIds = listOf("INBOX"), subject = subject, fromEmail = from, toEmails = listOf(to), messageId = "$id@x", idsRead = true,
        )
        val ms = listOf(
            stored("orig", "a", "Plans for Friday", 1000, "ada@example.org", "me@work.example"),
            stored("reply", "b", "Re: Plans for Friday", 2000, "me@work.example", "ada@example.org"),
        )
        store.saveStubs(work, ms)
        store.saveFetched(work, ms.map { ParsedMessage(it, null, emptyList(), emptyList()) })
        var asked = 0
        // Stopped after the first batch of keying: nothing joined.
        assertEquals(0, store.joinStoredSubjects(work, batch = 1, stop = { ++asked > 1 }))
        assertEquals(2, asked)
        assertNotEquals(conv(work, "a"), conv(work, "b"))
        assertEquals(1, store.joinStoredSubjects(work, batch = 1))
        assertEquals(conv(work, "a"), conv(work, "b"))
    }

    @Test
    fun `messages are found by subject key by index, never by a scan of every message`() {
        val plan = store.planOf(MailStore.BY_SUBJECT, mapOf("rows" to listOf(mapOf("k" to "plans", "lo" to 0L, "hi" to 1L))))
        assertTrue(plan.any { it.trim().startsWith("SEARCH") && "USING INDEX" in it }, plan.joinToString("\n"))
        assertTrue(plan.none { it.trim().startsWith("SCAN") && "VIRTUAL TABLE" !in it }, plan.joinToString("\n"))
    }

    @Test
    fun `the comparison with Gmail's threads counts threads joined by headers and threads holding unlinked mail`() {
        // a: a reply and what it answers, as Gmail threads them. b and c: a reply Gmail split off (two threads joined).
        // d: two unrelated messages Gmail put in one thread. e: one message alone.
        save(home, "a1", "a", "Lunch", 1000)
        save(home, "a2", "a", "Re: Lunch", 2000, headers = mapOf("in-reply-to" to "<a1@x>"))
        save(home, "b1", "b", "Budget", 1000)
        save(home, "c1", "c", "New subject", 2000, headers = mapOf("references" to "<b1@x>"))
        save(home, "d1", "d", "Report", 1000)
        save(home, "d2", "d", "Report", 2000)
        save(home, "e1", "e", "Alone", 1000)
        // Another account's copy joins nothing of this account's.
        save(work, "e1", "w", "Alone", 1000)
        assertEquals(ThreadingComparison(threads = 5, joined = 2, unlinked = 1), store.threadingComparison(home))
    }

    @Test
    fun `the comparison counts no thread that is gone, though its id still names the conversation`() {
        save(home, "b1", "b", "Budget", 1000)
        save(home, "c1", "c", "New subject", 2000, headers = mapOf("references" to "<b1@x>"))
        save(home, "c2", "c", "Re: New subject", 3000, headers = mapOf("in-reply-to" to "<c1@x>"))
        assertEquals(Ids.thread(home, "b"), conv(home, "c"))
        // Thread b is deleted for good: c, alone now, still names it as its conversation.
        store.deleteMessages(listOf(Ids.message(home, "b1")))
        assertEquals(ThreadingComparison(threads = 1, joined = 0, unlinked = 0), store.threadingComparison(home))
    }
}
