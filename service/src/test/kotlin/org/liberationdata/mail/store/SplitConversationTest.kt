package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Move to a new conversation: a message, and the messages that answer it by their headers, leave their conversation
 * for one of their own, and stay there through later threading (new replies, a rebuild, a resync) until Undo.
 */
class SplitConversationTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private val home = Ids.account("me@example.com")
    private val work = Ids.account("me@work.example", "imap")
    private val day = 24L * 60 * 60 * 1000

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("split-test")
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

    private val saved = LinkedHashMap<String, Pair<String, GmailMessage>>()

    /** A message [id] in provider thread [thread], answering the last of [refs] (the References chain, whole). */
    private fun save(account: String, id: String, thread: String, at: Long, subject: String = "Plans for Friday", refs: List<String> = emptyList(), messageId: String = id) {
        val headers = buildMap {
            put("from", "Ada <ada@example.org>"); put("to", Ids.emailOf(account)); put("subject", subject); put("message-id", "<$messageId@x>")
            if (refs.isNotEmpty()) {
                put("in-reply-to", "<${refs.last()}@x>")
                put("references", refs.joinToString(" ") { "<$it@x>" })
            }
        }
        val gm = GmailMessage(id, thread, listOf("INBOX"), "s", at, 10, "text/plain", headers)
        saved[id] = account to gm
        store.saveFetched(account, listOf(Mapping.parse(account, gm)))
    }

    private fun msg(account: String, id: String) = store.messages(listOf(Ids.message(account, id))).single()
    private fun threadOf(account: String, id: String) = msg(account, id).threadId
    private fun conv(account: String, id: String) = store.thread(threadOf(account, id))!!.conversationOf

    /** Ada's plan, a reply, a reply to that, and another reply to the plan: all in Gmail's one thread g1. */
    private fun branch() {
        save(home, "a", "g1", 1 * day)
        save(home, "b", "g1", 2 * day, "Re: Plans for Friday", listOf("a"))
        save(home, "c", "g1", 3 * day, "Re: Plans for Friday", listOf("a", "b"))
        save(home, "d", "g1", 4 * day, "Re: Plans for Friday", listOf("a"))
    }

    @Test
    fun `a branch joined by headers moves with its replies, leaving the rest`() {
        branch()
        val split = assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "b"))).split
        assertEquals(Ids.message(home, "b"), split)
        val part = threadOf(home, "b")
        assertEquals(Splits.part(Ids.thread(home, "g1"), split), part)
        assertEquals(part, threadOf(home, "c"), "a reply to the message goes with it")
        assertEquals(Ids.thread(home, "g1"), threadOf(home, "a"))
        assertEquals(Ids.thread(home, "g1"), threadOf(home, "d"), "a reply to the start stays")
        assertNotEquals(conv(home, "a"), conv(home, "b"))
        // The part is a thread of its own: its own summary, Gmail's thread id still its provider id.
        val t = store.thread(part)!!
        assertEquals(2L, t.messageCount)
        assertEquals("g1", t.providerId)
        assertEquals(split, t.split)
        assertEquals(2L, store.thread(Ids.thread(home, "g1"))!!.messageCount)
        assertTrue(store.sharesProviderThread(t))
    }

    @Test
    fun `junk of two splits shares one row, and each goes back to its own side once it is no junk (#856)`() {
        branch()
        save(home, "e", "g1", 5 * day, "Re: Plans for Friday", listOf("a", "d"))
        store.splitOff(Ids.message(home, "b"))
        store.splitOff(Ids.message(home, "d"))
        val g1 = Ids.thread(home, "g1")
        val (b, d) = listOf("b", "d").map { Splits.part(g1, Ids.message(home, it)) }
        val junk = Splits.junk(g1)
        fun label(label: String, vararg ids: String) = store.setLabels(home, ids.associate { Ids.message(home, it) to setOf(label) })
        fun places() = listOf("a", "b", "c", "d", "e").map { threadOf(home, it) }
        label("SPAM", "c", "e")
        assertEquals(listOf(g1, b, junk, d, junk), places())
        // One side with nothing else left: its junk is the whole of it, the other's stays apart.
        label("SPAM", "b")
        assertEquals(listOf(g1, b, b, d, junk), places())
        assertEquals("spam", store.thread(b)!!.mailbox)
        label("INBOX", "b")
        assertEquals(listOf(g1, b, junk, d, junk), places())
        // Undone while its junk is apart, which then goes back where the rest of that side went.
        store.rejoin(Ids.message(home, "b"))
        assertEquals(listOf(g1, g1, junk, d, junk), places())
        label("INBOX", "c", "e")
        assertEquals(listOf(g1, g1, g1, d, d), places())
        assertNull(store.thread(junk))
        assertEquals(conv(home, "d"), conv(home, "e"))
        assertNotEquals(conv(home, "a"), conv(home, "d"))
    }

    @Test
    fun `a message of a split's side in both Spam and the Trash is apart while that side holds good mail, whatever the other holds (#856)`() {
        branch()
        store.splitOff(Ids.message(home, "b"))
        val g1 = Ids.thread(home, "g1")
        val part = Splits.part(g1, Ids.message(home, "b"))
        fun label(id: String, vararg labels: String) = store.setLabels(home, mapOf(Ids.message(home, id) to labels.toSet()))
        fun places() = listOf("a", "b", "c", "d").map { threadOf(home, it) }
        // All of the side so: on its own already, though the other side is good.
        store.setLabels(home, listOf("b", "c").associate { Ids.message(home, it) to setOf("SPAM", "TRASH") })
        assertEquals(listOf(g1, part, part, g1), places())
        // One of it in Spam alone: in Junk, not hidden with the one in the Trash.
        label("c", "SPAM")
        assertEquals(listOf(g1, part, Splits.junk(g1), g1), places())
        assertEquals("trash" to "spam", store.thread(part)!!.mailbox to store.thread(Splits.junk(g1))!!.mailbox)
        // Good mail on that side.
        label("c", "INBOX")
        assertEquals(listOf(g1, Splits.binned(g1), part, g1), places())
        label("b", "INBOX")
        assertEquals(listOf(g1, part, part, g1), places())
        assertNull(store.thread(Splits.binned(g1)))
    }

    @Test
    fun `a split made in the junk of a conversation never brings the rest of it into that conversation (#856)`() {
        branch()
        store.setLabels(home, mapOf(Ids.message(home, "b") to setOf("SPAM"), Ids.message(home, "c") to setOf("SPAM")))
        val g1 = Ids.thread(home, "g1")
        val junk = Splits.junk(g1)
        val part = Splits.part(g1, Ids.message(home, "c"))
        assertEquals(setOf(Ids.message(home, "a"), Ids.message(home, "b")), store.conversationStarts(store.threadsById(listOf(g1, junk))))
        assertIs<MailStore.SplitResult.Refused>(store.splitOff(Ids.message(home, "b")))
        val told = assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "c"))).threads
        assertTrue(told.containsAll(listOf(junk, part)))
        assertEquals(listOf(junk, part), listOf("b", "c").map { threadOf(home, it) })
        assertEquals(2L, store.thread(g1)!!.messageCount)
        assertEquals(3, listOf("a", "b", "c").map { conv(home, it) }.toSet().size)
        // No junk: the one goes back, the other stays where the person moved it.
        store.setLabels(home, mapOf(Ids.message(home, "b") to setOf("INBOX"), Ids.message(home, "c") to setOf("INBOX")))
        assertEquals(listOf(g1, part), listOf("b", "c").map { threadOf(home, it) })
        // Junk again, and the split undone: with the junk, not the conversation.
        store.setLabels(home, mapOf(Ids.message(home, "c") to setOf("SPAM")))
        assertEquals(part, threadOf(home, "c"))
        store.rejoin(Ids.message(home, "c"))
        assertEquals(junk, threadOf(home, "c"))
    }

    @Test
    fun `junk of a split's side, in the Trash, goes back to that side from there, or where the split's Undo put it (#856)`() {
        branch()
        store.splitOff(Ids.message(home, "b"))
        val g1 = Ids.thread(home, "g1")
        val part = Splits.part(g1, Ids.message(home, "b"))
        fun label(id: String, label: String) = store.setLabels(home, mapOf(Ids.message(home, id) to setOf(label)))
        fun binned(vararg ids: String) = ids.forEach { label(it, "SPAM"); label(it, "TRASH") }
        binned("c", "d")
        assertEquals(listOf(g1, part, Splits.binned(g1), Splits.binned(g1)), listOf("a", "b", "c", "d").map { threadOf(home, it) })
        label("c", "INBOX")
        label("d", "INBOX")
        assertEquals(listOf(g1, part, part, g1), listOf("a", "b", "c", "d").map { threadOf(home, it) })
        // The split undone meanwhile: still no part of the conversation, until it is out of the Trash.
        binned("c")
        store.rejoin(Ids.message(home, "b"))
        assertEquals(listOf(g1, g1, Splits.binned(g1), g1), listOf("a", "b", "c", "d").map { threadOf(home, it) })
        label("c", "INBOX")
        assertEquals(listOf(g1, g1, g1, g1), listOf("a", "b", "c", "d").map { threadOf(home, it) })
    }

    @Test
    fun `a split message that is junk and deleted leaves no thread behind, its answers back in the conversation (#856)`() {
        branch()
        store.splitOff(Ids.message(home, "b"))
        store.setLabels(home, mapOf(Ids.message(home, "b") to setOf("SPAM")))
        val g1 = Ids.thread(home, "g1")
        assertEquals(Splits.junk(g1), threadOf(home, "b"))
        store.deleteMessages(listOf(Ids.message(home, "b")))
        assertEquals(setOf(g1), listOf("a", "c", "d").map { threadOf(home, it) }.toSet())
        assertEquals(setOf(g1), store.withParts(setOf(g1)).getValue(g1))
    }

    @Test
    fun `a message joined only by its subject is split on its own`() {
        save(work, "p", "inbox.1.1", 1 * day)
        save(work, "q", "inbox.1.2", 2 * day, "Re: Plans for Friday")
        save(work, "r", "inbox.1.3", 3 * day, "Re: Plans for Friday", listOf("p"))
        assertEquals(conv(work, "p"), conv(work, "q"), "joined by subject")
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(work, "q")))
        assertNotEquals(conv(work, "p"), conv(work, "q"))
        assertEquals(conv(work, "p"), conv(work, "r"), "what answers the start by headers stays with it")
        assertEquals(1L, store.thread(threadOf(work, "q"))!!.messageCount)
        assertNull(store.thread(Ids.thread(work, "inbox.1.2")), "the provider's thread, left empty, goes")
        // A copy in Sent: the same message, which the conversation would show once, goes with it.
        save(work, "q-copy", "sent.1.9", 2 * day + 1, "Re: Plans for Friday", messageId = "q")
        assertEquals(conv(work, "q"), conv(work, "q-copy"))
    }

    @Test
    fun `a reply with no headers that only shares the subject doesn't follow the split-off message (#473)`() {
        branch()
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "b")))
        // Gmail's thread stands.
        save(home, "x", "g1", 5 * day, "Re: Plans for Friday")
        assertEquals(conv(home, "a"), conv(home, "x"))
        assertNotEquals(conv(home, "b"), conv(home, "x"))
        // On IMAP nothing says which: a conversation of its own.
        save(work, "p", "inbox.1.1", 1 * day)
        save(work, "q", "inbox.1.2", 2 * day, "Re: Plans for Friday", listOf("p"))
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(work, "q")))
        save(work, "y", "inbox.1.3", 3 * day, "Re: Plans for Friday")
        assertEquals(3, listOf("p", "q", "y").map { conv(work, it) ?: threadOf(work, it) }.toSet().size)
    }

    @Test
    fun `a new reply to the split-off message lands in its new conversation, wherever Gmail puts it`() {
        branch()
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "b")))
        val part = threadOf(home, "b")
        save(home, "e", "g1", 5 * day, "Re: Plans for Friday", listOf("a", "b", "c"))
        assertEquals(part, threadOf(home, "e"))
        // Gmail split it into a thread of its own (a subject change): it still follows.
        save(home, "f", "g2", 6 * day, "Friday, changed", listOf("a", "b"))
        assertEquals(Splits.part(Ids.thread(home, "g2"), Ids.message(home, "b")), threadOf(home, "f"))
        assertEquals(conv(home, "b"), conv(home, "f"))
        // And one to the start stays with the start, though Gmail's thread is the same.
        save(home, "g", "g1", 7 * day, "Re: Plans for Friday", listOf("a"))
        assertEquals(Ids.thread(home, "g1"), threadOf(home, "g"))
        assertEquals(conv(home, "a"), conv(home, "g"))
        assertNotEquals(conv(home, "a"), conv(home, "b"))
    }

    @Test
    fun `a rebuild and a resync keep the split`() {
        branch()
        save(work, "b", "inbox.1.1", 2 * day, "Re: Plans for Friday", listOf("a"))
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "b")))
        val part = threadOf(home, "b")
        store.clearConversationsForTest()
        store.joinStoredConversations(home)
        store.joinStoredConversations(work)
        store.joinStoredSubjects(home)
        assertNotEquals(conv(home, "a"), conv(home, "b"))
        assertEquals(conv(home, "b"), conv(home, "c"))
        // Every message fetched again, oldest first or not: the split names the message.
        for ((account, gm) in saved.values.reversed()) store.saveFetched(account, listOf(Mapping.parse(account, gm)))
        store.saveStubs(home, saved.values.filter { it.first == home }.map { (_, gm) -> MessageNode(id = Ids.message(home, gm.id), account = home, providerId = gm.id, threadId = Ids.thread(home, gm.threadId)) })
        assertEquals(part, threadOf(home, "b"))
        assertEquals(part, threadOf(home, "c"))
        assertNotEquals(conv(home, "a"), conv(home, "b"))
        // Per account: the other account's copy of the reply stays in its own conversation with the start.
        assertEquals(conv(home, "a"), conv(work, "b"))
    }

    @Test
    fun `undo rejoins, for a branch and for a subject`() {
        branch()
        val before = conv(home, "a")
        val split = assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "b"))).split
        save(home, "e", "g1", 5 * day, "Re: Plans for Friday", listOf("a", "b"))
        val changed = store.rejoin(split)!!
        assertTrue(Splits.part(Ids.thread(home, "g1"), split) in changed)
        for (id in listOf("a", "b", "c", "d", "e")) {
            assertEquals(Ids.thread(home, "g1"), threadOf(home, id), id)
            assertEquals(before, conv(home, id), id)
        }
        assertNull(store.thread(Splits.part(Ids.thread(home, "g1"), split)), "the part, left empty, goes")
        assertNull(store.rejoin(split), "undone already")

        save(work, "p", "inbox.1.1", 1 * day)
        save(work, "q", "inbox.1.2", 2 * day, "Re: Plans for Friday")
        val s = assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(work, "q"))).split
        store.rejoin(s)
        assertEquals(Ids.thread(work, "inbox.1.2"), threadOf(work, "q"))
        assertEquals(conv(work, "p"), conv(work, "q"))
    }

    @Test
    fun `undo leaves the conversation the rest is joined to whole, with its other threads`() {
        // Ada's plan answers an earlier message in Gmail's thread g0: g0 and g1 are one conversation, under g0's id.
        save(home, "w", "g0", 0)
        save(home, "a", "g1", 1 * day, "Re: Plans for Friday", listOf("w"))
        // A reply whose mail app kept only the last of its References, as some do.
        save(home, "b", "g1", 2 * day, "Re: Plans for Friday", listOf("a"))
        save(home, "c", "g1", 3 * day, "Re: Plans for Friday", listOf("a"))
        assertEquals(conv(home, "w"), conv(home, "a"))
        val split = assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "b"))).split
        assertEquals(conv(home, "w"), conv(home, "a"))
        assertNotEquals(conv(home, "a"), conv(home, "b"))
        store.rejoin(split)
        for (id in listOf("a", "b", "c")) assertEquals(conv(home, "w"), conv(home, id), id)
    }

    @Test
    fun `the first message and an only message are refused, a later one inside a split is not`() {
        branch()
        val first = assertIs<MailStore.SplitResult.Refused>(store.splitOff(Ids.message(home, "a")))
        assertTrue("starts" in first.why)
        save(home, "z", "g9", 9 * day, "Something else")
        assertIs<MailStore.SplitResult.Refused>(store.splitOff(Ids.message(home, "z")))
        assertIs<MailStore.SplitResult.Refused>(store.splitOff(Ids.message(home, "nothing")))
        assertTrue(store.splitsOf(listOf(home)).isEmpty())
        // Nested: c out of b's new conversation; undoing b leaves c's.
        val b = assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "b"))).split
        assertIs<MailStore.SplitResult.Refused>(store.splitOff(Ids.message(home, "b")), "b starts its own conversation now")
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "c")))
        assertEquals(3, setOf(conv(home, "a"), conv(home, "b"), conv(home, "c")).size)
        store.rejoin(b)
        assertEquals(conv(home, "a"), conv(home, "b"))
        assertNotEquals(conv(home, "a"), conv(home, "c"))
    }

    @Test
    fun `a split whose message is deleted on the server is forgotten, its part's messages back in their thread`() {
        branch()
        val split = assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "b"))).split
        val part = threadOf(home, "b")
        store.deleteMessages(listOf(Ids.message(home, "b")))
        assertTrue(store.splitsOf(listOf(home)).isEmpty(), "no Split left naming a message that is gone")
        assertEquals(Ids.thread(home, "g1"), threadOf(home, "c"), "the reply goes back to Gmail's thread")
        assertEquals(conv(home, "a"), conv(home, "c"))
        assertNull(store.thread(part), "the part, left empty, goes")
        assertNull(store.rejoin(split))
    }

    @Test
    fun `a reply dated before what it answers still lands on its side, in one batch`() {
        branch()
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "b")))
        val part = threadOf(home, "b")
        // A clock-skewed reply to e, fetched with e, dated before it: e answers b, so both go to b's part.
        fun gm(id: String, at: Long, refs: List<String>) = GmailMessage(
            id, "g1", listOf("INBOX"), "s", at, 10, "text/plain",
            mapOf("from" to "Ada <ada@example.org>", "to" to "me@example.com", "subject" to "Re: Plans for Friday", "message-id" to "<$id@x>",
                "in-reply-to" to "<${refs.last()}@x>", "references" to refs.joinToString(" ") { "<$it@x>" }),
        )
        store.saveFetched(home, listOf(gm("e", 6 * day, listOf("a", "b")), gm("f", 5 * day, listOf("e"))).map { Mapping.parse(home, it) })
        assertEquals(part, threadOf(home, "e"))
        assertEquals(part, threadOf(home, "f"), "the skewed reply follows its parent, not the date order")
    }

    @Test
    fun `the first message is the one that answers nothing, not the oldest date`() {
        // A reply with no date (a stub-like copy) and one whose clock ran slow: neither starts the conversation.
        save(home, "a", "g1", 5 * day)
        val undated = Mapping.parse(home, GmailMessage("u", "g1", listOf("INBOX"), "s", 0, 10, "text/plain",
            mapOf("from" to "Ada <ada@example.org>", "to" to "me@example.com", "subject" to "Re: Plans for Friday", "message-id" to "<u@x>", "in-reply-to" to "<a@x>", "references" to "<a@x>")))
        store.saveFetched(home, listOf(undated.copy(node = undated.node.copy(at = null))))
        save(home, "k", "g1", 1 * day, "Re: Plans for Friday", listOf("a"))
        assertEquals(conv(home, "a"), conv(home, "u"))
        assertIs<MailStore.SplitResult.Refused>(store.splitOff(Ids.message(home, "a")), "a answers nothing: it starts the conversation")
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "k")), "dated first, but a reply")
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "u")), "undated, a reply")
    }

    @Test
    fun `the starts the app is told are the messages splitOff refuses, across the conversation's threads`() {
        // Ada's plan, a reply with a slow clock, an undated reply, and a reply in another provider thread (g2).
        save(home, "a", "g1", 5 * day)
        save(home, "k", "g1", 1 * day, "Re: Plans for Friday", listOf("a"))
        val undated = Mapping.parse(home, GmailMessage("u", "g1", listOf("INBOX"), "s", 0, 10, "text/plain",
            mapOf("from" to "Ada <ada@example.org>", "to" to "me@example.com", "subject" to "Re: Plans for Friday", "message-id" to "<u@x>", "in-reply-to" to "<a@x>", "references" to "<a@x>")))
        store.saveFetched(home, listOf(undated.copy(node = undated.node.copy(at = null))))
        save(home, "o", "g2", 6 * day, "Re: Plans for Friday", listOf("a"))
        // The same plan in the work account, held there as a copy with the reply: one conversation, a start in each.
        save(work, "wa", "w1", 5 * day, messageId = "a")
        save(work, "wk", "w1", 1 * day, "Re: Plans for Friday", listOf("a"), messageId = "k")
        assertEquals(conv(home, "a"), conv(home, "o"))
        assertEquals(conv(home, "a"), conv(work, "wa"))
        val starts = setOf(Ids.message(home, "a"), Ids.message(work, "wa"))
        // Asked for one thread only, the conversation's other threads are counted too.
        assertEquals(starts, store.conversationStarts(listOf(store.thread(threadOf(home, "o"))!!)))
        for (id in starts) assertIs<MailStore.SplitResult.Refused>(store.splitOff(id), id)
        for (id in listOf(Ids.message(home, "k"), Ids.message(work, "wk"))) assertIs<MailStore.SplitResult.Done>(store.splitOff(id), id)
    }

    @Test
    fun `with no message answering nothing, an undated one is not the first`() {
        // Each names one the account doesn't hold: all are roots, and the oldest dated starts the conversation.
        save(home, "a", "g1", 2 * day, "Re: Plans for Friday", listOf("gone"))
        val undated = Mapping.parse(home, GmailMessage("u", "g1", listOf("INBOX"), "s", 0, 10, "text/plain",
            mapOf("from" to "Ada <ada@example.org>", "to" to "me@example.com", "subject" to "Re: Plans for Friday", "message-id" to "<u@x>", "in-reply-to" to "<gone@x>", "references" to "<gone@x>")))
        store.saveFetched(home, listOf(undated.copy(node = undated.node.copy(at = null))))
        assertIs<MailStore.SplitResult.Refused>(store.splitOff(Ids.message(home, "a")))
        assertIs<MailStore.SplitResult.Done>(store.splitOff(Ids.message(home, "u")))
    }

    @Test
    fun `a reply to a split-off message that is junk now, or to junk answering it, still follows the split (#856)`() {
        branch()
        store.splitOff(Ids.message(home, "b"))
        val part = conv(home, "b")
        // c, an answer to b, is junk: each side and the junk is a thread.
        store.setLabels(home, mapOf(Ids.message(home, "c") to setOf("SPAM")))
        val junk = Splits.junk(Ids.thread(home, "g1"))
        assertEquals(junk, threadOf(home, "c"))
        // In a thread of its own at Gmail.
        save(home, "e", "g2", 5 * day, "Re: Plans for Friday", listOf("a", "b", "c"))
        assertEquals(part, conv(home, "e"))
        assertNotEquals(conv(home, "a"), conv(home, "e"))
        // The split's own message in the junk part (an older Mail had it with the rest).
        store.asBeforeJunkApart(Ids.message(home, "b"), junk)
        save(home, "f", "g3", 6 * day, "Re: Plans for Friday", listOf("a", "b"))
        assertEquals(Splits.part(Ids.thread(home, "g3"), Ids.message(home, "b")), threadOf(home, "f"))
    }

    @Test
    fun `signing out forgets the account's splits`() {
        branch()
        store.splitOff(Ids.message(home, "b"))
        store.removeAccount(home)
        assertTrue(store.splitsOf(listOf(home)).isEmpty())
    }
}
