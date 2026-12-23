package org.liberationdata.mail.search

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import kotlin.test.Test

/**
 * Not part of the normal run: `MAIL_SEARCH_BENCH=20000 ./gradlew test --tests '*SearchPagesBench*'`. A made-up
 * mailbox where every message holds the word searched for (two messages a thread), then the time of a page of 60
 * threads at the start, deeper down and at the end, as GET /api/search gives them (#285).
 */
class SearchPagesBench {
    @Test
    fun `pages of a search that matches every message`() {
        val asked = System.getenv("MAIL_SEARCH_BENCH")?.toIntOrNull()
        assumeTrue(asked != null)
        val n = asked!!
        val dir = Files.createTempDirectory("search-bench")
        val store = MailStore(dir.resolve("mail.db"))
        val index = SearchIndex(dir.resolve("search.db"))
        val acct = Ids.account("me@example.com")
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com", phase = "ready", historyId = "1"))
        val now = 1_800_000_000_000L
        val words = listOf("plan", "notes", "draft", "meeting", "report", "budget", "travel", "lunch")
        val t0 = System.nanoTime()
        for (part in (0 until n).chunked(500)) {
            store.saveFetched(acct, part.map { i ->
                Mapping.parse(acct, GmailMessage("m$i", "t${i / 2}", listOf("INBOX"), "", now - i * 3_600_000L, 100, "text/plain",
                    mapOf("from" to "Person $i <p${i % 300}@example.org>", "to" to "me@example.com", "subject" to "About ${words[i % words.size]}")))
            })
            index.index(part.map { i ->
                BodyNode(Ids.message(acct, "m$i"), Ids.thread(acct, "t${i / 2}"), acct, now - i * 3_600_000L, "About ${words[i % words.size]}", "Person $i",
                    "Quill " + (0..(i % 40)).joinToString(" ") { words[(it + i) % words.size] } + " quill".repeat(i % 5), true)
            })
        }
        println("BENCH made $n messages in ${(System.nanoTime() - t0) / 1_000_000} ms")
        val search = MailSearch(store, index)
        fun ms(f: () -> Unit): Long = System.nanoTime().let { s -> f(); (System.nanoTime() - s) / 1_000_000 }
        repeat(2) { search.find(setOf(acct), "quill", Narrow(), 61, now = now) } // warm
        println("BENCH index.ranking of $n, and its first 500: ${ms { index.ranking("quill", now).next(500) }} ms")
        println("BENCH index.ranking of $n, all read: ${ms { index.ranking("quill", now).next(n) }} ms")
        println("BENCH index.search (BM25 alone), first 500: ${ms { index.search("quill", 500) }} ms")
        val threads = n / 2
        // Scrolled to the end, a page after a page, as the window asks: each page goes on from the one before.
        val times = (0 until threads step 60).map { offset -> ms { search.find(setOf(acct), "quill", Narrow(), 61, offset = offset, now = now) } }
        println("BENCH scrolled through ${times.size} pages of 60: first ${times.first()} ms, mean ${times.average().toLong()} ms, slowest ${times.max()} ms, all ${times.sum()} ms")
        // A page asked for by a search no longer kept (the service started again): read from the start.
        for (offset in listOf(600, threads / 2, threads - 60)) {
            println("BENCH page of 60 at thread $offset of $threads, not kept: ${ms { MailSearch(store, index).find(setOf(acct), "quill", Narrow(), 61, offset = offset, now = now) }} ms")
        }
        println("BENCH every thread in one page: ${ms { MailSearch(store, index).find(setOf(acct), "quill", Narrow(), threads + 1, now = now) }} ms")
        index.close()
        store.close()
    }
}
