package org.liberationdata.mail.search

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The mail search, narrowed by the service (#135), over a temp store of made-up mail. */
class MailSearchTest {
    private val dir = Files.createTempDirectory("mail-search-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val index = SearchIndex(dir.resolve("search.db"))
    private val acct = Ids.account("me@example.com")
    private val work = Ids.account("work@example.com")
    private val other = Ids.account("other@example.com")
    private val ada = "ada@example.org"
    private val bo = "bo@example.net"

    /** A message in [thread], indexed, with [files] (name to MIME type). */
    private fun mail(id: String, thread: String, at: Long, from: String, text: String, vararg files: Pair<String, String>, labels: List<String> = listOf("INBOX"), account: String = acct) {
        store.saveFetched(account, listOf(Mapping.parse(account, GmailMessage(id, thread, labels, "snippet", at, 100, "multipart/mixed", mapOf("from" to from, "to" to "me@example.com", "subject" to "About $thread")))))
        val m = Ids.message(account, id)
        val t = Ids.thread(account, thread)
        val body = BodyNode(m, t, account, at, "About $thread", from, text, true)
        val attachments = files.mapIndexed { i, (name, type) -> AttachmentNode("$m:a:$i", m, account, t, at, "$i", null, name, type, 3, inline = false, listed = true) }
        store.saveContent(listOf(MailStore.Content(m, t, body, attachments)))
        index.index(listOf(body))
        index.indexFiles(attachments.map { FileDoc(it.id, m, t, it.name!!, "About $thread", from) })
    }

    init {
        for (a in listOf(acct, work, other)) store.saveAccount(AccountNode(id = a, provider = "gmail", email = Ids.emailOf(a), phase = "ready", historyId = "1"))
        mail("a1", "bills", 1000, ada, "The invoice for spring", "Invoice_01.pdf" to "application/pdf", labels = listOf("INBOX", "UNREAD"))
        mail("a2", "bills", 2000, bo, "Thanks, paid", "receipt.jpg" to "image/jpeg")
        mail("b1", "trip", 3000, bo, "An invoice for the trip", labels = listOf("INBOX", "STARRED"))
        mail("c1", "lunch", 4000, ada, "Lunch, and the invoice", "menu.txt" to "text/plain", labels = listOf("UNREAD", "STARRED"))
        // Never found: in the Trash or Spam (a thread, or one message of a live one), or another account's.
        mail("x1", "binned", 5000, ada, "An old invoice", "Invoice_02.pdf" to "application/pdf", labels = listOf("TRASH", "UNREAD", "STARRED"))
        mail("x2", "junk", 5100, ada, "Your invoice!", "Invoice_03.pdf" to "application/pdf", labels = listOf("SPAM", "UNREAD", "STARRED"))
        mail("x3", "trip", 5200, ada, "The wrong invoice", "Invoice_04.pdf" to "application/pdf", labels = listOf("TRASH", "UNREAD"))
        mail("o1", "theirs", 6000, ada, "Their invoice", "Invoice_05.pdf" to "application/pdf", labels = listOf("INBOX", "UNREAD", "STARRED"), account = other)
        // A second account shown.
        mail("w1", "payroll", 2500, ada, "Payroll", "payroll.pdf" to "application/pdf", account = work)
    }

    @AfterTest
    fun close() {
        index.close()
        store.close()
    }

    private val search = MailSearch(store, index)

    /** The threads found, by their short names, in order. */
    private fun found(words: String, narrow: Narrow, limit: Int = 50, by: MailSearch = search, accounts: Set<String> = setOf(acct), files: Boolean = false) =
        by.find(accounts, words, narrow, limit, files).map { it.thread.id.substringAfterLast(':') }

    @Test
    fun `with words alone, the threads that hold them, best first, outside the Trash, Spam and other accounts`() {
        assertEquals(setOf("bills", "trip", "lunch"), found("invoice", Narrow()).toSet())
        assertEquals(emptyList(), found("", Narrow()))
        val scores = search.find(setOf(acct), "invoice", Narrow(), 50).map { it.score }
        assertEquals(scores.sortedDescending(), scores)
        assertTrue(search.find(setOf(acct), "invoice", Narrow(), 50).all { "invoice" in it.passage!! })
    }

    @Test
    fun `each filter alone, with words`() {
        assertEquals(setOf("bills", "lunch"), found("invoice", Narrow(from = setOf(ada))).toSet())
        assertEquals(setOf("trip", "lunch"), found("invoice", Narrow(since = 3000)).toSet())
        // The end isn't in the span.
        assertEquals(listOf("bills"), found("invoice", Narrow(until = 3000)))
        assertEquals(setOf("bills", "lunch"), found("invoice", Narrow(unread = true)).toSet())
        assertEquals(setOf("trip", "lunch"), found("invoice", Narrow(flagged = true)).toSet())
        assertEquals(listOf("bills"), found("invoice", Narrow(kind = HasFile.PDF)))
        assertEquals(setOf("bills", "lunch"), found("invoice", Narrow(kind = HasFile.ATTACHMENT)).toSet())
        assertEquals(emptyList(), found("invoice", Narrow(kind = HasFile.PHOTO)))
    }

    @Test
    fun `each filter alone, with no words, newest first`() {
        assertEquals(listOf("lunch", "bills"), found("", Narrow(from = setOf(ada))))
        assertEquals(listOf("lunch", "trip", "bills"), found("", Narrow(since = 2000)))
        assertEquals(listOf("bills"), found("", Narrow(until = 3000)))
        assertEquals(listOf("lunch", "bills"), found("", Narrow(unread = true)))
        assertEquals(listOf("lunch", "trip"), found("", Narrow(flagged = true)))
        assertEquals(listOf("bills"), found("", Narrow(kind = HasFile.PDF)))
        assertEquals(listOf("bills"), found("", Narrow(kind = HasFile.PHOTO)))
        assertEquals(listOf("lunch", "bills"), found("", Narrow(kind = HasFile.ATTACHMENT)))
    }

    @Test
    fun `filters together, the sender, the date and the kind met by one message`() {
        for (words in listOf("", "invoice")) {
            assertEquals(listOf("lunch"), found(words, Narrow(unread = true, flagged = true)), words)
            assertEquals(listOf("lunch"), found(words, Narrow(from = setOf(ada), since = 2000, unread = true, flagged = true, kind = HasFile.ATTACHMENT)), words)
            // bills: Ada wrote at 1000, with the PDF; Bo at 2000, with the photo.
            assertEquals(listOf("bills"), found(words, Narrow(from = setOf(ada), until = 2000, kind = HasFile.PDF)), words)
            assertEquals(emptyList(), found(words, Narrow(from = setOf(ada), since = 2000, until = 3000)), words)
            assertEquals(emptyList(), found(words, Narrow(from = setOf(bo), kind = HasFile.PDF)), words)
            assertEquals(emptyList(), found(words, Narrow(since = 1500, kind = HasFile.PDF)), words)
        }
        assertEquals(listOf("trip", "bills"), found("", Narrow(from = setOf(bo, "nobody@example.org"))))
    }

    @Test
    fun `what is found names the messages that match, and for words the files`() {
        val bills = search.find(setOf(acct), "", Narrow(until = 3000), 50).single()
        assertEquals(Ids.message(acct, "a2"), bills.messageId)
        assertEquals(listOf("a2", "a1").map { Ids.message(acct, it) }, bills.messages.toList())
        val pdf = search.find(setOf(acct), "invoice", Narrow(kind = HasFile.PDF), 50).single()
        assertEquals(setOf("${Ids.message(acct, "a1")}:a:0"), pdf.files)
        // Files with no kind, as an older window asks: any listed file.
        assertEquals(setOf("bills", "lunch"), found("invoice", Narrow(), files = true).toSet())
    }

    @Test
    fun `every account shown, together, and only those`() {
        val both = setOf(acct, work)
        assertEquals(listOf("lunch", "payroll", "bills"), found("", Narrow(from = setOf(ada)), accounts = both))
        assertEquals(listOf("payroll", "bills"), found("", Narrow(kind = HasFile.PDF), accounts = both))
        assertEquals(listOf("payroll"), found("payroll", Narrow(from = setOf(ada)), accounts = both))
        assertEquals(listOf("theirs"), found("", Narrow(unread = true), accounts = setOf(other)))
    }

    @Test
    fun `narrowed before the limit - the oldest match is found, whatever matches the words better`() {
        for (i in 1..30) mail("n$i", "more$i", 10_000L + i, bo, "invoice invoice invoice")
        assertEquals(listOf("bills"), found("invoice", Narrow(until = 2000), limit = 1))
        assertEquals(listOf("more30", "more29"), found("", Narrow(from = setOf(bo)), limit = 2))
        assertEquals(listOf("bills"), found("", Narrow(until = 2500), limit = 2))
        assertEquals(2, found("", Narrow(flagged = true), limit = 2).size)
        // The index's best matches looked through are capped: of the dates asked for, as it knows them.
        val few = MailSearch(store, index, candidates = 5)
        assertEquals(listOf("bills"), found("invoice", Narrow(until = 2000), by = few))
        assertEquals(listOf("bills"), found("invoice", Narrow(until = 2000), by = few, files = true))
        assertEquals(emptyList(), found("invoice", Narrow(from = setOf(ada), unread = true), by = few))
    }

    @Test
    fun `a match deleted while its search is paged is left out, and those after it still come (#361)`() {
        for (i in 1..9) mail("d$i", "heron$i", 10_000L + i, bo, "heron")
        val by = MailSearch(store, index, batch = 2)
        val all = by.find(setOf(acct), "heron", Narrow(), 50, now = 20_000).map { it.thread.id }
        assertEquals(9, all.size)
        assertEquals(all.take(2), by.find(setOf(acct), "heron", Narrow(), 2, now = 20_000).map { it.thread.id })
        // A whole batch of them, too: none read isn't the end.
        val gone = all.slice(listOf(2, 3, 6))
        index.removeMessages((1..9).filter { Ids.thread(acct, "heron$it") in gone }.map { Ids.message(acct, "d$it") })
        assertEquals(all.drop(2) - gone.toSet(), by.find(setOf(acct), "heron", Narrow(), 50, offset = 2, now = 20_000).map { it.thread.id })
    }

    @Test
    fun `a message indexed after the last was deleted isn't taken for it by a search being paged (#361)`() {
        for (i in 1..4) mail("d$i", "heron$i", 10_000L - i, bo, "heron")
        // The last indexed is the last found.
        val first = search.find(setOf(acct), "heron", Narrow(), 2, now = 20_000).map { it.thread.id }
        assertEquals(listOf("heron1", "heron2").map { Ids.thread(acct, it) }, first)
        // Read a match at a time, so the rest are still to be read.
        val by = MailSearch(store, index, batch = 1)
        by.find(setOf(acct), "heron", Narrow(), 2, now = 20_000)
        index.removeMessages(listOf(Ids.message(acct, "d4")))
        mail("late", "unrelated", 11_000, bo, "Nothing of it")
        assertEquals(listOf(Ids.thread(acct, "heron3")), by.find(setOf(acct), "heron", Narrow(), 50, offset = 2, now = 20_000).map { it.thread.id })
    }

    @Test
    fun `a ranking of thousands of matches keeps each, in order (#361)`() {
        index.index((1..2500).map { BodyNode("k$it", "t$it", acct, it.toLong(), "Hello", "Ada", "kestrel", true) })
        val ranking = index.ranking("kestrel", 3000)
        // Alike in words: the newer first.
        val hits = ranking.next(3000)!!
        assertEquals((2500 downTo 1).map { "k$it" }, hits.map { it.messageId })
        assertEquals(hits.map { it.score }.sortedDescending(), hits.map { it.score })
        assertEquals(null, ranking.next(1))
    }

    /** Noon on a day of 2026 (or another year), epoch millis. */
    private fun day(month: Int, day: Int, year: Int = 2026) = Instant.parse("%d-%02d-%02dT12:00:00Z".format(year, month, day)).toEpochMilli()

    /** November 2026, as the page asks for "for November". */
    private val november = Narrow(since = day(11, 1), until = day(12, 1), names = listOf("november", "nov", "2026 11"))

    @Test
    fun `a month's name finds what names it and came around then, before what only came in it (#6)`() {
        mail("n1", "came", day(11, 20), ada, "Your heron bill")
        mail("n2", "names", day(12, 3), ada, "The heron bill for November")
        mail("n3", "short", day(12, 4), ada, "Heron bill, 30 Nov 2026")
        mail("n4", "lastyear", day(12, 3, 2025), ada, "The heron bill for November")
        mail("n5", "december", day(12, 28), ada, "The heron bill for December")
        mail("n6", "nextyear", day(11, 28, 2027), ada, "The heron bill for November")
        mail("n7", "sender", day(12, 5), "\"Nov November\" <nov@example.org>", "Another heron bill")
        // Only its file says so.
        mail("n8", "attached", day(12, 6), ada, "Your heron bill", "Bill_2026-11.pdf" to "application/pdf")
        mail("n9", "otherfile", day(12, 7), ada, "Your heron bill", "Bill_2026-12.pdf" to "application/pdf")
        val now = day(12, 30)
        fun of(narrow: Narrow, words: String = "heron bill") = search.find(setOf(acct), words, narrow, 50, now = now).map { it.thread.id.substringAfterLast(':') }
        assertEquals(setOf("names", "short", "attached"), of(november).take(3).toSet())
        assertEquals(listOf("came"), of(november).drop(3))
        assertEquals(listOf("came"), of(november.copy(names = emptyList())))
        // With a sender too, whose mail is read by its own dates.
        assertEquals(setOf("names", "short", "attached", "came"), of(november.copy(from = setOf(ada))).toSet())
        // No words: the mail that came in it.
        assertEquals(listOf("came"), of(november, ""))
    }

    @Test
    fun `a month's name finds files by their own names, and by their messages' words (#6)`() {
        mail("f1", "filed", day(12, 3), ada, "Here it is", "Heron_2026-11.pdf" to "application/pdf")
        mail("f2", "told", day(12, 4), ada, "The one for November", "heron.pdf" to "application/pdf")
        mail("f3", "arrived", day(11, 9), ada, "Here it is", "heron.pdf" to "application/pdf")
        mail("f4", "neither", day(12, 6), ada, "Here it is", "heron_2026-12.pdf" to "application/pdf")
        val got = search.find(setOf(acct), "heron", november.copy(kind = HasFile.PDF), 50, files = true).map { it.thread.id.substringAfterLast(':') }
        assertEquals(setOf("filed", "told"), got.take(2).toSet())
        assertEquals(listOf("arrived"), got.drop(2))
    }

    @Test
    fun `a month's names that are no words, or hold a query's own, are nothing but names (#6)`() {
        mail("q1", "came", day(11, 20), ada, "Your heron bill")
        mail("q2", "names", day(12, 3), ada, "The heron bill for November")
        fun of(files: Boolean, vararg names: String) = found("heron", november.copy(names = names.toList()), files = files).toSet()
        val odd = arrayOf("", "?!", "\"", "\" OR NEAR(", "x".repeat(5000), "word ".repeat(500))
        assertEquals(setOf("came"), of(false, *odd))
        assertEquals(setOf("came", "names"), of(false, *odd, "\"November\""))
        assertEquals(emptySet(), of(true, *odd))
    }

    @Test
    fun `with names, only one end of the times may be given (#6)`() {
        mail("e1", "came", day(11, 20), ada, "Your heron bill")
        mail("e2", "names", day(12, 3), ada, "The heron bill for November")
        mail("e3", "early", day(10, 20), ada, "The heron bill for November")
        mail("e4", "other", day(12, 3), ada, "Another heron bill")
        assertEquals(setOf("came", "names", "early", "other"), found("heron", november.copy(until = null)).toSet())
        assertEquals(setOf("came", "names", "early"), found("heron", november.copy(since = null)).toSet())
    }

    @Test
    fun `newest first with words, by each thread's newest match, a page at a time (#7)`() {
        mail("s1", "often", 1_000, ada, "heron heron heron heron", "heron.pdf" to "application/pdf")
        mail("s2", "again", 2_000, ada, "heron heron", "a.pdf" to "application/pdf")
        mail("s3", "once", 3_000, ada, "a heron, among many other words of a longer message", "b.pdf" to "application/pdf")
        mail("s4", "again", 4_000, ada, "the heron once more, in a longer message of many words", "c.pdf" to "application/pdf")
        fun of(narrow: Narrow, limit: Int, offset: Int = 0, files: Boolean = false) =
            search.find(setOf(acct), "heron", narrow, limit, files, offset, now = 5_000, newest = true).map { it.thread.id.substringAfterLast(':') }
        assertEquals(listOf("again", "once", "often"), of(Narrow(), 50))
        assertEquals(listOf("again", "once"), of(Narrow(), 2))
        assertEquals(listOf("often"), of(Narrow(), 2, offset = 2))
        assertEquals(listOf("again", "once", "often"), of(Narrow(from = setOf(ada)), 50))
        assertEquals(listOf("again", "once", "often"), of(Narrow(kind = HasFile.PDF), 50, files = true))
        assertEquals("often", found("heron", Narrow()).first())
        // Mail that comes meanwhile moves no later page.
        for (files in listOf(false, true)) {
            fun page(offset: Int) = search.find(setOf(acct), "heron", Narrow(), 1, files, offset, now = 6_000, newest = true).map { it.thread.id.substringAfterLast(':') }
            val first = page(0)
            mail("n$files", "new$files", 9_000, ada, "heron", "n.pdf" to "application/pdf")
            assertEquals(listOf("again", "once", "often"), (first + page(1) + page(2) + page(3)).filterNot { it.startsWith("new") }, "files: $files")
        }
    }

    @Test
    fun `newest first, a narrowed search and files look through the newest matches, not the best (#7)`() {
        for (i in 1..6) mail("e$i", "heron$i", i * 1000L, ada, "heron ".repeat(8 - i) + "word ".repeat(i * 5), "heron$i.pdf" to "application/pdf", labels = listOf("INBOX", "UNREAD"))
        val few = MailSearch(store, index, candidates = 2)
        for ((narrow, files) in listOf(Narrow(unread = true) to false, Narrow() to true, Narrow(kind = HasFile.PDF) to false, Narrow(unread = true) to true)) {
            assertEquals(listOf("heron6", "heron5"), few.find(setOf(acct), "heron", narrow, 50, files, newest = true).map { it.thread.id.substringAfterLast(':') }, "$narrow $files")
            assertEquals(2, few.count(setOf(acct), "heron", narrow, 50, files), "$narrow $files")
        }
    }

    @Test
    fun `the Trash too, when asked, but never Spam nor a trashed message of a conversation that isn't there (#7)`() {
        mail("in", "in", 1_000, ada, "heron", "a.pdf" to "application/pdf", labels = listOf("INBOX", "UNREAD"))
        mail("binned", "binned", 2_000, ada, "heron", "b.pdf" to "application/pdf", labels = listOf("TRASH", "UNREAD"))
        mail("spam", "spam", 3_000, ada, "heron", "c.pdf" to "application/pdf", labels = listOf("SPAM", "UNREAD"))
        mail("part1", "part", 4_000, ada, "heron", "d.pdf" to "application/pdf", labels = listOf("TRASH", "UNREAD"))
        mail("part2", "part", 500, ada, "other", labels = listOf("INBOX"))
        fun of(words: String, narrow: Narrow, files: Boolean) = search.find(setOf(acct), words, narrow, 50, files, newest = true).map { it.thread.id.substringAfterLast(':') }.filter { it in setOf("in", "binned", "spam", "part") }
        for (files in listOf(false, true)) for (narrow in listOf(Narrow(), Narrow(unread = true), Narrow(from = setOf(ada), since = 900))) {
            assertEquals(listOf("in"), of("heron", narrow, files), "$narrow $files")
            assertEquals(listOf("binned", "in"), of("heron", narrow.copy(trash = true), files), "$narrow $files")
            assertEquals(2, search.count(setOf(acct), "heron", narrow.copy(trash = true), 50, files), "$narrow $files")
        }
        // With no words: by the thread's mark, the message's time, and the file.
        for (narrow in listOf(Narrow(unread = true), Narrow(since = 900), Narrow(kind = HasFile.PDF))) {
            assertEquals(listOf("in"), of("", narrow, false), "$narrow")
            assertEquals(listOf("binned", "in"), of("", narrow.copy(trash = true), false), "$narrow")
        }
        assertEquals(emptyList<String>(), of("", Narrow(trash = true), false))
    }

    @Test
    fun `a search in Junk finds what is there alone, by words, with none, and each match of them (#850)`() {
        mail("in", "in", 1_000, ada, "heron", "a.pdf" to "application/pdf", labels = listOf("INBOX", "UNREAD"))
        mail("binned", "binned", 2_000, ada, "heron", "b.pdf" to "application/pdf", labels = listOf("TRASH", "UNREAD"))
        mail("both", "both", 2_500, ada, "heron", "b.pdf" to "application/pdf", labels = listOf("TRASH", "SPAM", "UNREAD"))
        // Junk of a conversation that isn't there: on its own (#856).
        mail("part1", "part", 2_600, ada, "heron", "p.pdf" to "application/pdf", labels = listOf("SPAM", "UNREAD"))
        mail("part2", "part", 500, ada, "other", labels = listOf("INBOX"))
        for (i in 1..3) mail("spam$i", "spam$i", 3_000L + i, ada, "heron", "c$i.pdf" to "application/pdf", labels = listOf("SPAM", "UNREAD"))
        val spam = listOf("spam3", "spam2", "spam1", "part:s:junk")
        val junk = Narrow(junk = true)
        fun of(words: String, narrow: Narrow, files: Boolean = false) = search.find(setOf(acct), words, narrow, 50, files, newest = true).map { it.thread.id.substringAfter(":t:") }.filter { it in setOf("in", "binned", "both", "part") + spam }
        for (files in listOf(false, true)) for (narrow in listOf(junk, junk.copy(unread = true), junk.copy(from = setOf(ada)))) {
            assertEquals(spam, of("heron", narrow, files), "$narrow $files")
            assertEquals(4, search.count(setOf(acct), "heron", narrow, 50, files), "$narrow $files")
        }
        for (narrow in listOf(junk.copy(unread = true), junk.copy(since = 900), junk.copy(kind = HasFile.PDF))) assertEquals(spam, of("", narrow), "$narrow")
        assertEquals(emptyList<String>(), of("", junk))
        // The files of everyone else's mail, better matches or not, don't use up what is looked at.
        for (i in 1..6) mail("more$i", "more$i", 9_000L + i, ada, "heron", "heron$i.pdf" to "application/pdf", labels = listOf("INBOX"))
        assertEquals(spam.toSet(), search.find(setOf(acct), "heron", junk, 4, files = true).map { it.thread.id.substringAfter(":t:") }.toSet())
        // Nor do they where more than are looked through match better: every match in Junk is found, narrowed or not.
        val few = MailSearch(store, index, candidates = 2, batch = 2, lookUp = 1)
        for (files in listOf(false, true)) for (narrow in listOf(junk, junk.copy(unread = true), junk.copy(from = setOf(ada)), junk.copy(since = 900))) {
            assertEquals(spam.toSet(), few.find(setOf(acct), "heron", narrow, 50, files).map { it.thread.id.substringAfter(":t:") }.toSet(), "$narrow $files")
        }
        // Binned, it is found with the Trash only, and not as its conversation.
        store.setLabels(acct, mapOf(Ids.message(acct, "part1") to setOf("TRASH", "UNREAD")))
        for ((narrow, found) in listOf(Narrow(trash = true) to setOf("part:s:junk-binned"), Narrow() to emptySet(), junk to emptySet())) {
            assertEquals(found, search.find(setOf(acct), "heron", narrow, 50, newest = true).map { it.thread.id.substringAfter(":t:") }.filter { it.startsWith("part") }.toSet(), "$narrow")
        }
    }

    @Test
    fun `with the Trash too, every match of the words is still found, not only the newest or best few (#7)`() {
        for (i in 1..6) mail("t$i", "heron$i", i * 1000L, ada, "heron", "heron$i.pdf" to "application/pdf", labels = listOf(if (i == 1) "TRASH" else "INBOX"))
        val few = MailSearch(store, index, candidates = 2)
        for (newest in listOf(true, false)) assertEquals(6, few.find(setOf(acct), "heron", Narrow(trash = true), 50, newest = newest).size, "newest: $newest")
        assertEquals(6, few.count(setOf(acct), "heron", Narrow(trash = true), 50))
        assertEquals(6, few.find(setOf(acct), "heron", Narrow(trash = true), 50, files = true).size)
    }

    @Test
    fun `a conversation in the Trash that was Spam too is found there each way, but not by a message only in Spam (#7)`() {
        mail("both", "both", 9_000, ada, "heron", "a.pdf" to "application/pdf", labels = listOf("TRASH", "SPAM", "UNREAD"))
        mail("mixed1", "mixed", 9_100, bo, "heron", labels = listOf("TRASH"))
        mail("mixed2", "mixed", 9_200, bo, "egret", labels = listOf("SPAM"))
        val trash = Narrow(trash = true)
        assertEquals(setOf("both", "mixed"), found("heron", trash).toSet())
        assertEquals(emptyList(), found("egret", trash))
        assertEquals(listOf("both"), found("heron", trash.copy(unread = true)))
        assertEquals(listOf("both"), found("heron", trash, files = true))
        assertEquals("both", found("", trash.copy(unread = true)).first())
        assertEquals("both", found("", trash.copy(from = setOf(ada))).first())
        assertEquals("both", found("", trash.copy(kind = HasFile.PDF)).first())
        for (words in listOf("heron", "")) assertTrue(found(words, Narrow(since = 9_000)).isEmpty(), words)
    }

    @Test
    fun `newest first with a month's names, mail that names it is in its own place (#7)`() {
        val day = 24L * 60 * 60 * 1000
        mail("in", "in", 100 * day, ada, "heron")
        mail("after", "after", 120 * day, ada, "heron for november")
        mail("not", "not", 121 * day, ada, "heron")
        val november = Narrow(since = 90 * day, until = 110 * day, names = listOf("november"))
        assertEquals(listOf("after", "in"), search.find(setOf(acct), "heron", november, 50, newest = true).map { it.thread.id.substringAfterLast(':') })
        assertEquals(2, search.count(setOf(acct), "heron", november, 50))
    }

    @Test
    fun `a count makes no passages, and leaves the searches being scrolled where they were (#7)`() {
        for (i in 1..9) mail("d$i", "heron$i", 10_000L + i, bo, "heron")
        var ranked = 0
        val watched = object : Search by index {
            override fun ranking(query: String, now: Long, since: Long?, until: Long?, names: List<String>, newest: Boolean): Ranking = index.ranking(query, now, since, until, names, newest).also { ranked++ }
            override fun passages(query: String, messageIds: Collection<String>): Map<String, String> = if (query == "invoice") error("not for a count") else index.passages(query, messageIds)
        }
        val by = MailSearch(store, watched)
        fun page(offset: Int) = by.find(setOf(acct), "heron", Narrow(), 3, offset = offset, now = 20_000)
        page(0)
        for (most in 1..6) assertEquals(minOf(most, 3), by.count(setOf(acct), "invoice", Narrow(), most))
        ranked = 0
        page(3)
        assertEquals(0, ranked)
    }

    @Test
    fun `newest first, an old unread or a rare sender's match is found and counted under any number of newer ones (#7)`() {
        mail("o1", "old", 10, ada, "heron", "heron.pdf" to "application/pdf", labels = listOf("INBOX", "UNREAD"))
        for (i in 1..12) mail("n$i", "newer$i", 9_000L + i, bo, "heron", "heron.pdf" to "application/pdf")
        // Looked up as they come, by their ids read first, and the one after the other.
        for (lookUp in listOf(100, 0, 4)) {
            val few = MailSearch(store, index, candidates = 3, batch = 2, lookUp = lookUp)
            for (narrow in listOf(Narrow(unread = true), Narrow(from = setOf(ada)), Narrow(from = setOf(ada), unread = true))) for (files in listOf(false, true)) {
                assertEquals(listOf("old"), few.find(setOf(acct), "heron", narrow, 50, files, now = 20_000, newest = true).map { it.thread.id.substringAfterLast(':') }, "$lookUp $narrow $files")
                assertEquals(1, few.count(setOf(acct), "heron", narrow, 50, files), "$lookUp $narrow $files")
            }
            assertEquals(0, few.count(setOf(acct), "heron", Narrow(from = setOf(bo), unread = true), 50), "$lookUp")
        }
    }

    @Test
    fun `newest first, what is in the Trash takes no match's place, whichever way they are read (#7)`() {
        mail("o1", "kept", 10, ada, "heron", "heron.pdf" to "application/pdf", labels = listOf("INBOX", "UNREAD"))
        for (i in 1..6) mail("x$i", "kept", 9_000L + i, ada, "heron", "heron.pdf" to "application/pdf", labels = listOf("TRASH", "UNREAD"))
        for (lookUp in listOf(100, 0, 4)) {
            val few = MailSearch(store, index, candidates = 3, batch = 2, lookUp = lookUp)
            for (narrow in listOf(Narrow(unread = true), Narrow(from = setOf(ada)))) for (files in listOf(false, true)) {
                assertEquals(listOf("kept"), few.find(setOf(acct), "heron", narrow, 50, files, now = 20_000, newest = true).map { it.thread.id.substringAfterLast(':') }, "$lookUp $narrow $files")
            }
        }
    }

    @Test
    fun `newest first, the unread of every account shown, a page at a time, each in the conversation it is in now (#7)`() {
        for (i in 1..9) mail("d$i", "heron$i", 10_000L - i, bo, "heron", labels = if (i % 2 == 0) listOf("INBOX") else listOf("INBOX", "UNREAD"), account = if (i % 3 == 0) work else acct)
        mail("e1", "moved", 8_000, bo, "heron")
        mail("e2", "moved", 8_001, bo, "heron", labels = listOf("INBOX", "UNREAD"))
        mail("t1", "theirs", 9_990, bo, "heron", labels = listOf("INBOX", "UNREAD"), account = other)
        store.splitOff(Ids.message(acct, "e2"))
        val expected = listOf("d1", "d3", "d5", "d7", "d9", "e2")
        for (lookUp in listOf(100, 0, 4)) {
            val by = MailSearch(store, index, batch = 2, lookUp = lookUp)
            fun page(limit: Int, offset: Int) = by.find(setOf(acct, work), "heron", Narrow(unread = true), limit, offset = offset, now = 20_000, newest = true).map { it.messageId.substringAfterLast(':') }
            assertEquals(expected, page(50, 0), "$lookUp")
            assertEquals(expected, page(2, 0) + page(2, 2) + page(2, 4) + page(2, 6), "$lookUp")
            assertEquals(6, by.count(setOf(acct, work), "heron", Narrow(unread = true), 50), "$lookUp")
        }
    }

    @Test
    fun `a page whose read failed is read from the start when asked again, none left out (#361)`() {
        for (i in 1..9) mail("d$i", "heron$i", 10_000L + i, bo, "heron")
        var fails = false
        val failing = object : Search by index {
            override fun ranking(query: String, now: Long, since: Long?, until: Long?, names: List<String>, newest: Boolean): Ranking {
                val all = index.ranking(query, now, since, until, names, newest)
                return Ranking { n -> all.next(n).also { if (fails) throw IllegalStateException("the disk") } }
            }
        }
        // Newest first and narrowed too, where matches passed over are read as well.
        for ((narrow, newest) in listOf(Narrow() to false, Narrow() to true, Narrow(from = setOf(bo)) to true)) {
            val by = MailSearch(store, failing, batch = 2)
            fun page(limit: Int, offset: Int = 0) = by.find(setOf(acct), "heron", narrow, limit, offset = offset, now = 20_000, newest = newest).map { it.thread.id }
            val all = page(50)
            assertEquals(all.take(2), page(2))
            fails = true
            assertFailsWith<IllegalStateException> { page(50, 2) }
            fails = false
            assertEquals(all.drop(2), page(50, 2), "$narrow $newest")
        }
    }

    @Test
    fun `a page after the first gives its threads as they are now, without those gone or that no longer match (#361)`() {
        for (i in 1..9) mail("d$i", "heron$i", 10_000L - i, bo, "heron", labels = listOf("INBOX", "UNREAD"))
        val cases = listOf("" to Narrow(unread = true), "" to Narrow(from = setOf(bo), unread = true), "" to Narrow(since = 9000, unread = true), "heron" to Narrow(unread = true))
        // All nine are read for the first page, or two at a time, so the others not yet when they change.
        val searches = listOf(search, MailSearch(store, index, batch = 2))
        for (by in searches) {
            val firsts = cases.map { (words, narrow) -> by.find(setOf(acct), words, narrow, 2, now = 20_000).map { it.thread.id } }
            assertEquals(List(cases.size) { listOf("heron1", "heron2").map { Ids.thread(acct, it) } }, firsts)
        }
        // Since then: one read, one deleted, one flagged.
        store.setLabels(acct, mapOf(Ids.message(acct, "d3") to setOf("INBOX"), Ids.message(acct, "d6") to setOf("INBOX", "UNREAD", "STARRED")))
        store.deleteMessages(listOf(Ids.message(acct, "d4")))
        for (by in searches) for ((words, narrow) in cases) {
            fun page(offset: Int) = by.find(setOf(acct), words, narrow, 3, offset = offset, now = 20_000).map { it.thread.id.substringAfterLast(':') to it.thread.flagged }
            // Asked for twice, it is the same page, and the next follows on from it.
            repeat(2) { assertEquals(listOf("heron5" to false, "heron6" to true, "heron7" to false), page(2), "'$words' $narrow") }
            assertEquals(listOf("heron8", "heron9"), page(5).map { it.first }.filter { it.startsWith("heron") }, "'$words' $narrow")
        }
    }

    @Test
    fun `pages of one search asked for at the same time are each as they are one after another (#361)`() {
        for (i in 1..60) mail("d$i", "heron$i", 10_000L - i, bo, "heron", labels = listOf("INBOX", "UNREAD"))
        for ((words, narrow) in listOf("" to Narrow(unread = true), "" to Narrow(since = 9000), "heron" to Narrow())) {
            val by = MailSearch(store, index, batch = 3)
            val all = search.find(setOf(acct), words, narrow, 1000, now = 20_000).map { it.thread.id }
            by.find(setOf(acct), words, narrow, 5, now = 20_000)
            val pages = (5 until 60 step 5).toList().parallelStream().map { by.find(setOf(acct), words, narrow, 5, offset = it, now = 20_000).map { f -> f.thread.id } }.toList()
            assertEquals(all.drop(5).take(55), pages.flatten(), "'$words' $narrow")
        }
    }

    @Test
    fun `a sender with more mail than is read at once still narrows the words, without their ids (#361)`() {
        for (files in listOf(false, true)) for (by in listOf(search, MailSearch(store, index, scan = 1))) {
            assertEquals(setOf("bills", "lunch"), found("invoice", Narrow(from = setOf(ada)), by = by, files = files).toSet(), "$files")
        }
    }

    @Test
    fun `a thread's older matches are named with its newest, though a page of threads comes between (#361)`() {
        mail("old", "album", 10_000, bo, "The first", "first.jpg" to "image/jpeg")
        for (i in 1..70) mail("e$i", "each$i", 10_000L + i, bo, "One", "one.jpg" to "image/jpeg")
        mail("new", "album", 20_000, bo, "The last", "last.jpg" to "image/jpeg")
        for (narrow in listOf(Narrow(kind = HasFile.PHOTO), Narrow(since = 9000), Narrow(from = setOf(bo), since = 9000))) {
            val album = search.find(setOf(acct), "", narrow, 2).first()
            assertEquals(listOf("new", "old").map { Ids.message(acct, it) }, album.messages.toList(), "$narrow")
        }
    }

    @Test
    fun `words with no letter or digit find nothing, narrowed or not`() {
        for (narrow in listOf(Narrow(), Narrow(since = 1), Narrow(kind = HasFile.PDF))) assertEquals(emptyList(), found("?!", narrow))
    }

    @Test
    fun `passages are made for the threads given, each its best message's, and for none found by a file's name (#361)`() {
        for (i in 1..9) mail("p$i", "heron$i", 10_000L + i, bo, "The heron of day $i", "plan$i.pdf" to "application/pdf")
        mail("pn", "byname", 10_100, bo, "Nothing of it", "heron.pdf" to "application/pdf")
        val asked = ArrayList<String>()
        val counted = object : Search by index {
            override fun passages(query: String, messageIds: Collection<String>) = index.passages(query, messageIds).also { asked += messageIds }
        }
        val by = MailSearch(store, counted, batch = 3)
        val page = by.find(setOf(acct), "heron", Narrow(), 2, offset = 3, now = 20_000)
        assertEquals(page.map { it.messageId }, asked)
        for (f in page) assertEquals("The heron of day ${f.messageId.substringAfterLast('p')}", f.passage)
        asked.clear()
        val (named, said) = by.find(setOf(acct), "heron", Narrow(), 50, files = true).partition { it.thread.id.endsWith("byname") }
        assertEquals(listOf(null), named.map { it.passage })
        assertEquals(9, said.count { it.passage!!.startsWith("The heron of day ") })
        assertEquals(said.map { it.messageId }, asked)
    }

    @Test
    fun `messages are read a batch at a time until the limit or the end, of the newest ids up to the cap`() {
        for (batch in 1..4) {
            val by = MailSearch(store, index, batch = batch)
            assertEquals(listOf("lunch", "bills"), found("", Narrow(from = setOf(ada)), by = by), "$batch")
            assertEquals(listOf("lunch", "trip"), found("", Narrow(since = 1500), limit = 2, by = by), "$batch")
            assertEquals(listOf("lunch", "bills"), found("", Narrow(kind = HasFile.ATTACHMENT), by = by), "$batch")
            assertEquals(listOf("lunch"), found("", Narrow(since = 3000, kind = HasFile.ATTACHMENT), by = by), "$batch")
            assertEquals(listOf("bills"), found("", Narrow(from = setOf(ada), unread = true, until = 4000, kind = HasFile.PDF), limit = 1, by = by), "$batch")
        }
        // Newest first: x3, x2 and x1, in the Trash and Spam, are read too, then c1.
        assertEquals(emptyList(), found("", Narrow(from = setOf(ada)), by = MailSearch(store, index, batch = 2, scan = 3)))
        assertEquals(listOf("lunch"), found("", Narrow(from = setOf(ada)), by = MailSearch(store, index, batch = 2, scan = 4)))
        assertEquals(listOf("lunch"), found("", Narrow(kind = HasFile.ATTACHMENT), by = MailSearch(store, index, batch = 2, scan = 4)))
    }

    private val day = 86_400_000L

    @Test
    fun `recent mail rises - the newest from the person named is on the first page, though hundreds match the name better`() {
        val now = System.currentTimeMillis()
        // Three years ago, 300 messages that say the name over and over; yesterday, a short one from that person.
        for (i in 1..300) mail("q$i", "quill$i", now - 3 * 365 * day - i * day, bo, "Quill said quill, and Quill again: the quill notes, quill")
        mail("wren", "latest", now - day, "Wren Quill <wren@example.org>", "See you on Friday")
        val wren = Ids.message(acct, "wren")
        assertTrue(index.search("quill", 1000).indexOfFirst { it.messageId == wren } >= 30, "on its words alone it ranks below the first 30")
        assertEquals("latest", found("quill", Narrow(), limit = 30).first())
    }

    @Test
    fun `one score - the words' relevance over one plus the months since, so of two alike the newer comes first`() {
        val now = 1_800_000_000_000L
        mail("old", "older", now - 2 * MailSearch.MONTH, bo, "The heron report")
        mail("new", "newer", now - MailSearch.MONTH / 2, bo, "The heron report")
        val words = index.search("heron", 10).associate { it.messageId to it.score }
        val found = search.find(setOf(acct), "heron", Narrow(), 10, now = now)
        assertEquals(listOf("newer", "older"), found.map { it.thread.id.substringAfterLast(':') })
        assertEquals(words.getValue(Ids.message(acct, "new")) / 1.5, found[0].score, 1e-9)
        assertEquals(words.getValue(Ids.message(acct, "old")) / 3.0, found[1].score, 1e-9)
    }

    @Test
    fun `every match, a page at a time - each thread once across the pages, none left out, in the order of one long page`() {
        val now = 1_800_000_000_000L
        // 120 threads of three messages each, at times far apart, so one thread's messages rank far apart too; one in the
        // Trash, and one of another account's, never found.
        for (t in 1..120) for (k in 0..2) mail("h$t-$k", "heron$t", now - (k * 120L + t) * day, ada, "heron " + "word ".repeat((t + k) % 9))
        mail("hx", "heronbin", now, ada, "heron", labels = listOf("TRASH"))
        mail("ho", "herontheirs", now, ada, "heron", account = other)
        for (by in listOf(search, MailSearch(store, index, batch = 7))) {
            val all = by.find(setOf(acct), "heron", Narrow(), 1000, now = now).map { it.thread.id }
            assertEquals(120, all.size)
            assertEquals(all, all.distinct())
            for (size in listOf(1, 25, 60)) {
                val pages = generateSequence(0) { it + size }.map { by.find(setOf(acct), "heron", Narrow(), size, offset = it, now = now) }.takeWhile { it.isNotEmpty() }.toList()
                assertTrue(pages.dropLast(1).all { it.size == size })
                assertEquals(all, pages.flatten().map { it.thread.id }, "pages of $size")
            }
            // Each page read again from the start, as when the search that went before isn't kept: the same threads.
            val afresh = (0 until 120 step 25).flatMap { MailSearch(store, index, batch = 7).find(setOf(acct), "heron", Narrow(), 25, offset = it, now = now) }
            assertEquals(all, afresh.map { it.thread.id })
        }
        // Pages read on from where the page before stopped are the mail as it was then; a first page is the mail as it is now.
        val before = search.find(setOf(acct), "heron", Narrow(), 1000, now = now).map { it.thread.id }
        val first = search.find(setOf(acct), "heron", Narrow(), 10, now = now)
        mail("hy", "heronlate", now, ada, "heron heron heron")
        assertEquals(before.drop(10).take(10), search.find(setOf(acct), "heron", Narrow(), 10, offset = 10, now = now).map { it.thread.id })
        assertEquals("heronlate", search.find(setOf(acct), "heron", Narrow(), 10, now = now).first().thread.id.substringAfterLast(':'))
        assertTrue(first.none { it.thread.id.endsWith("heronlate") })
        // Without words too, and narrowed: a page after a page.
        val newest = search.find(setOf(acct), "", Narrow(from = setOf(ada)), 1000).map { it.thread.id }
        assertEquals(newest, (0 until newest.size step 50).flatMap { search.find(setOf(acct), "", Narrow(from = setOf(ada)), 50, offset = it).map { f -> f.thread.id } })
        val narrowed = search.find(setOf(acct), "heron", Narrow(since = now - 100 * day), 1000, now = now).map { it.thread.id }
        assertEquals(narrowed, (0 until narrowed.size step 30).flatMap { search.find(setOf(acct), "heron", Narrow(since = now - 100 * day), 30, offset = it, now = now).map { f -> f.thread.id } })
    }

    @Test
    fun `threads with files, a page at a time - by name and by the words of their messages, each thread once (#285)`() {
        for (t in 1..40) mail("f$t", "heronfile$t", 10_000L + t, ada, "heron " + "word ".repeat(t % 7), "heron_$t.pdf" to "application/pdf")
        for ((files, narrow) in listOf(true to Narrow(), false to Narrow(kind = HasFile.PDF))) {
            val all = search.find(setOf(acct), "heron", narrow, 1000, files = files).map { it.thread.id }
            assertEquals(40, all.size)
            assertEquals(all, (0 until 40 step 7).flatMap { search.find(setOf(acct), "heron", narrow, 7, files = files, offset = it).map { f -> f.thread.id } }, "$narrow")
        }
    }

    @Test
    fun `with no words, pages hold each thread once, though a thread's latest message isn't the one that matches`() {
        mail("r1", "revived", 500, ada, "A question")
        mail("r2", "revived", 9000, bo, "An answer, much later")
        val narrow = Narrow(from = setOf(ada))
        val all = found("", narrow)
        assertEquals(setOf("revived", "lunch", "bills"), all.toSet())
        assertEquals(all, all.indices.flatMap { search.find(setOf(acct), "", narrow, 1, offset = it).map { f -> f.thread.id.substringAfterLast(':') } })
    }

    @Test
    fun `every search, a page at a time, gives the threads of one long page - each once, none skipped (#285)`() {
        // More of each kind, some at the same time as each other, across two accounts shown.
        for (t in 1..9) {
            val labels = listOf("INBOX") + (if (t % 2 == 0) listOf("UNREAD") else emptyList()) + (if (t % 3 == 0) listOf("STARRED") else emptyList())
            mail("p$t", "paged$t", 1500L + (t / 2) * 100, if (t % 2 == 0) ada else bo, "An invoice, page $t", "Invoice_p$t.pdf" to "application/pdf", labels = labels, account = if (t % 4 == 0) work else acct)
        }
        val shown = setOf(acct, work)
        val narrows = listOf(
            Narrow(unread = true), Narrow(flagged = true), Narrow(unread = true, flagged = true), Narrow(from = setOf(ada)),
            Narrow(since = 1500), Narrow(kind = HasFile.PDF), Narrow(kind = HasFile.ATTACHMENT, from = setOf(ada)),
            Narrow(from = setOf(ada), unread = true), Narrow(kind = HasFile.PDF, flagged = true),
        )
        for (by in listOf(search, MailSearch(store, index, batch = 2, scan = 40))) {
            for (words in listOf("", "invoice")) for (narrow in narrows + listOf(Narrow())) for (files in listOf(false, true)) {
                if (words.isEmpty() && narrow == Narrow()) continue
                val all = by.find(shown, words, narrow, 1000, files = files, now = 10_000).map { it.thread.id }
                assertEquals(all, all.distinct(), "$words $narrow $files")
                for (size in listOf(1, 2)) {
                    val paged = (0 until all.size + size step size).flatMap { by.find(shown, words, narrow, size, files = files, offset = it, now = 10_000).map { f -> f.thread.id } }
                    assertEquals(all, paged, "'$words' $narrow files=$files pages of $size")
                }
            }
        }
    }

    @Test
    fun `a message moved to a conversation of its own is found there`() {
        store.splitOff(Ids.message(acct, "a2"))
        val paid = search.find(setOf(acct), "paid", Narrow(from = setOf(bo)), 50).single()
        assertEquals(store.messages(listOf(Ids.message(acct, "a2"))).single().threadId, paid.thread.id)
        assertTrue(paid.thread.id != Ids.thread(acct, "bills"))
    }

    @Test
    fun `the parameters - addresses in any case, ISO times, and a value that can't be read is refused`() {
        val june = Instant.parse("2026-06-01T00:00:00Z").toEpochMilli()
        assertEquals(
            Narrow(setOf(ada, bo), june, june + 1, unread = true, flagged = true, kind = HasFile.PHOTO),
            Narrow.of(mapOf("from" to "ADA@example.org, $bo,", "since" to "2026-06-01T00:00:00.000Z", "until" to "2026-06-01T00:00:00.001Z", "unread" to "1", "flagged" to "1", "kind" to "photo")),
        )
        assertEquals(listOf("june", "2026 06"), Narrow.of(mapOf("since" to "2026-06-01T00:00:00Z", "until" to "2026-07-01T00:00:00Z", "names" to "june, 2026 06,?!,")).names)
        assertEquals(Narrow.NOTHING, Narrow.of(mapOf("q" to "kiwi", "from" to "")))
        assertEquals(Narrow(junk = true), Narrow.of(mapOf("q" to "kiwi", "junk" to "1")))
        assertEquals(Narrow.MOST_SENDERS, Narrow.of(mapOf("from" to (1..130).joinToString(",") { "p$it@example.org" })).from.size)
        for ((name, value) in listOf("since" to "June", "until" to "", "unread" to "0", "flagged" to "true", "kind" to "document", "from" to "Ada", "names" to "june")) {
            assertFailsWith<IllegalArgumentException>("$name=$value") { Narrow.of(mapOf(name to value)) }
        }
    }

    @Test
    fun `with no words each read finds an account's nodes by index, never by a scan of every node of the label`() {
        val params = mapOf("accounts" to listOf(acct, work), "from" to listOf(ada), "since" to 0L, "until" to 9000L, "before" to "", "n" to 10, "ids" to listOf("t"), "spans" to listOf(0L, 1L))
        val reads = listOf(
            MailStore.NEWEST_FILES to "Attachmentaccount",
            MailStore.newestMessageIdsCypher(false) to "Messageaccount",
            MailStore.newestMessageIdsCypher(true) to "MessageaccountfromEmail",
            MailStore.MESSAGES_IN_SPANS to "MessageaccounttimeSpan",
            MailStore.FILES_IN_SPANS to "AttachmentaccounttimeSpan",
            MailStore.SENT_IN_SPANS to "MessageaccounttimeSpan",
            MailStore.SENT_WITHIN to "Messageaccount",
            MailStore.MESSAGE_IDS_IN to "MessagethreadId",
            MailStore.markedThreadsCypher(unread = true, flagged = false) to "Threadaccountunread",
            MailStore.markedThreadsCypher(unread = true, flagged = false, trash = true) to "Threadaccountunread",
            MailStore.markedThreadsCypher(unread = true, flagged = false, junk = true) to "Threadaccountunread",
            MailStore.markedThreadsCypher(unread = false, flagged = false, junk = true) to "Threadaccountmailbox",
            MailStore.markedThreadsCypher(unread = false, flagged = true) to "Threadaccountflagged",
            MailStore.markedThreadsCypher(unread = true, flagged = true) to "Threadaccountflagged",
        )
        for ((q, name) in reads) {
            val plan = store.planOf(q, params)
            assertTrue(plan.any { it.trim().startsWith("SEARCH") && "USING INDEX" in it && name in it }, "$q\n${plan.joinToString("\n")}")
            assertTrue(plan.none { it.trim().startsWith("SCAN") && "VIRTUAL TABLE" !in it }, "$q\n${plan.joinToString("\n")}")
        }
    }

    @Test
    fun `the index names each account whose messages or files are in it, and none for an id of no account`() = SearchIndex(Files.createTempDirectory(dir, "accounts").resolve("search.db")).use { index ->
        // One account's message, another's file only, and a message and a file of ids naming no account.
        val m = Ids.message(acct, "m1")
        index.index(listOf(BodyNode(m, Ids.thread(acct, "t1"), acct, 1, "Hello", ada, "Some words", true), BodyNode("m9", "t9", acct, 1, "Loose", ada, "Loose words", true)))
        index.indexFiles(listOf(FileDoc("${Ids.message(work, "m2")}:a:0", Ids.message(work, "m2"), Ids.thread(work, "t2"), "plan.pdf", null, null), FileDoc("a9", "m9", "t9", "loose.pdf", null, null)))
        assertEquals(setOf(acct, work), index.accounts())
        // Those of no account stay as signing out of each leaves them.
        index.removeAccount(acct)
        index.removeAccount(work)
        assertEquals(emptySet(), index.accounts())
        assertEquals(1, index.search("loose", 10).size)
        assertEquals(1, index.searchFiles("loose", 10).size)
    }
}
