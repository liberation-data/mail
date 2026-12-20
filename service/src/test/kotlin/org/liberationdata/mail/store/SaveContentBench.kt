package org.liberationdata.mail.store

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.search.FileDoc
import org.liberationdata.mail.search.SearchIndex
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.Test

/**
 * Not part of the normal run: `MAIL_BENCH=10000 ./gradlew test --tests '*SaveContentBench*'`. What it costs to store
 * bodies and files (the HTML and files on the disk, [MailStore.saveContent], the search index) one message at a time
 * against several, over a made-up store of about that many messages. MAIL_BENCH_DIR: where, on a disk (not in memory);
 * the system's temporary folder without it.
 */
class SaveContentBench {
    private val account = Ids.account("a@example.com")
    private val rnd = Random(5)
    /** Milliseconds spent on each part: files, the store, the search index. */
    private val parts = DoubleArray(3)
    private val words = (0 until 5000).map { buildString { repeat(rnd.nextInt(3, 10)) { append('a' + rnd.nextInt(26)) } } }

    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `storing bodies one at a time against several`() {
        val total = System.getenv("MAIL_BENCH")?.toIntOrNull()
        assumeTrue(total != null, "MAIL_BENCH not set")
        val dir = System.getenv("MAIL_BENCH_DIR")?.let { Files.createTempDirectory(Path.of(it), "bench") } ?: Files.createTempDirectory("bench")
        try {
            MailStore(dir.resolve("mail.db")).use { store -> SearchIndex(dir.resolve("search.db")).use { run(store, it, ContentFiles(dir), total!!) } }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun run(store: MailStore, index: SearchIndex, files: ContentFiles, total: Int) {
        store.saveAccount(AccountNode(id = account, provider = "gmail", email = "a@example.com"))
        // Conversations of 1 to 6, and one of 300.
        var t = 0
        var left = 0
        (0 until total).map { n ->
            if (left == 0) { t++; left = if (n == 300) 300 else rnd.nextInt(1, 7) }
            left--
            Mapping.parse(account, GmailMessage("m$n", "t$t", listOf("INBOX"), "words", 1_600_000_000_000L + n * 60_000L, 1000, "multipart/mixed", mapOf("from" to "P${n % 900} <p${n % 900}@example.org>", "to" to "a@example.com", "subject" to "Subject $t", "message-id" to "<$n@example.org>")))
        }.chunked(500).forEach { store.saveFetched(account, it) }
        // Most of the store has its bodies already; what is timed comes on top, the groups taking turns.
        save(store, index, files, store.unbodied(account, total * 6 / 10), 200)
        val sizes = listOf(40, 1, 5)
        val times = sizes.associateWith { mutableListOf<Double>() }
        val most = sizes.associateWith { mutableListOf<Double>() }
        val per = total / 10 / sizes.size / 40 * 40
        repeat(3) {
            for (size in sizes) {
                parts.fill(0.0)
                val each = save(store, index, files, store.unbodied(account, per), size)
                times.getValue(size) += each.sum() / per
                println("BENCH   $size: " + listOf("files", "store", "index").zip(parts.toList()).joinToString { (what, ms) -> "$what ${"%.2f".format(ms / per)}" })
                most.getValue(size) += each.sorted()[each.size * 95 / 100]
            }
        }
        for (size in sizes) println("BENCH $size at a time: ${times.getValue(size).map { "%.2f".format(it) }} ms a message, a group's 95th of 100 ${most.getValue(size).map { "%.1f".format(it) }} ms")
        val long = store.messagesOf(listOf("m300").map { store.messages(listOf(Ids.message(account, it))).single().threadId }).filter { it.bodyFetched == null }
        if (long.isNotEmpty()) println("BENCH a conversation of 300, one at a time: ${"%.2f".format(save(store, index, files, long, 1).sum() / long.size)} ms a message (${long.size})")
    }

    /** Stores made-up bodies for [messages], [size] at a time; each group's milliseconds. */
    private fun save(store: MailStore, index: SearchIndex, files: ContentFiles, messages: List<MessageNode>, size: Int): List<Double> = messages.chunked(size).map { group ->
        val made = group.map { m ->
            val text = (0 until rnd.nextInt(30, 600)).joinToString(" ") { words[rnd.nextInt(words.size)] }
            Triple(m, text, "<html><body>" + text.split(' ').joinToString("") { "<p style=\"margin:0\">$it</p>" } + "</body></html>")
        }
        val t0 = System.nanoTime()
        val contents = made.map { (m, text, html) ->
            val file = if (m.id.hashCode() % 8 == 0) files.saveFile("${m.id}:a:1", ByteArray(60_000)) else null
            val body = BodyNode(m.id, m.threadId, account, m.at, m.subject, m.fromEmail, text, plain = true, htmlFile = files.saveHtml(m.id, html), fetchedAt = m.at)
            MailStore.Content(m.id, m.threadId, body, listOfNotNull(file?.let { AttachmentNode("${m.id}:a:1", m.id, account, m.threadId, m.at, "1", name = "notes.pdf", mimeType = "application/pdf", size = 60_000, listed = true, localPath = it) }))
        }
        val t1 = System.nanoTime()
        store.saveContent(contents)
        val t2 = System.nanoTime()
        index.index(contents.mapNotNull { it.body })
        index.indexFiles(contents.flatMap { c -> c.attachments.map { FileDoc(it.id, c.messageId, c.threadId, it.name!!, c.body?.subject, c.body?.sender) } })
        val t3 = System.nanoTime()
        for ((i, ns) in listOf(t1 - t0, t2 - t1, t3 - t2).withIndex()) parts[i] += ns / 1e6
        (t3 - t0) / 1e6
    }
}
