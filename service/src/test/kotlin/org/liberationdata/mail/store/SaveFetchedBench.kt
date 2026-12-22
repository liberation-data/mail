package org.liberationdata.mail.store

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.accounts.AccountEntry
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.search.FileDoc
import org.liberationdata.mail.search.SearchIndex
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.Test

/**
 * Not part of the normal run: `MAIL_BENCH=40000 ./gradlew test --tests '*SaveFetchedBench*'`. Builds a store of about
 * that many messages (made up: three accounts, Gmail- and IMAP-shaped, replies by In-Reply-To and References, people,
 * labels), then times [MailStore.saveFetched] of batches of 200 for a new IMAP account, as its first sync does.
 *
 * MAIL_BENCH_KEEP=<dir> (an empty or new directory) keeps the store there instead, as the service finds one: each
 * message given a body and some a file (saved as the content fetch does, 200 at a time), the search index
 * (search.db) and accounts.json listing the three accounts, so `MAIL_DB=<dir>/mail.db mail-service serve --no-sync`
 * shows it with nobody signed in. For measuring the service over a big mailbox (docs/DESKTOP.md, the service's memory).
 */
class SaveFetchedBench {
    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `saveFetched of 200 for a new account in a big store`() {
        val total = System.getenv("MAIL_BENCH")?.toIntOrNull()
        assumeTrue(total != null, "MAIL_BENCH not set")
        val keep = System.getenv("MAIL_BENCH_KEEP")?.let(Path::of)
        val dir = keep?.also { Files.createDirectories(it) } ?: Files.createTempDirectory("bench")
        try {
            MailStore(dir.resolve("mail.db")).use { store ->
                run(store, total!!)
                if (keep != null) content(store, dir)
            }
        } finally {
            if (keep == null) dir.deleteRecursively()
        }
    }

    /** A body for every message of the three accounts and a file for one in twelve, indexed; and accounts.json. */
    private fun content(store: MailStore, dir: Path) {
        val rnd = Random(11)
        val words = (0 until 5000).map { w -> buildString { repeat(rnd.nextInt(3, 10)) { append('a' + rnd.nextInt(26)) } } }
        val emails = listOf("a@example.com", "b@example.com", "c@example.net")
        val t0 = System.nanoTime()
        var n = 0
        SearchIndex(dir.resolve("search.db")).use { index ->
            for (email in emails) {
                val account = Ids.account(email, if (email.endsWith(".net")) "imap" else "gmail")
                while (true) {
                    val todo = store.unbodied(account, 200)
                    if (todo.isEmpty()) break
                    val contents = todo.map { m ->
                        val text = (0 until rnd.nextInt(30, 400)).joinToString(" ") { words[rnd.nextInt(words.size)] }
                        val body = BodyNode(m.id, m.threadId, account, m.at, m.subject, m.fromEmail, text, plain = true, fetchedAt = m.at)
                        val picture = rnd.nextBoolean()
                        val files = if (rnd.nextInt(12) == 0) listOf(AttachmentNode(
                            id = "${m.id}:f1", messageId = m.id, account = account, threadId = m.threadId, at = m.at, partId = "1",
                            name = if (picture) "IMG_${n}.jpg" else "${words[rnd.nextInt(words.size)]}-$n.pdf",
                            mimeType = if (picture) "image/jpeg" else "application/pdf", size = 100_000L + rnd.nextInt(2_000_000), listed = true,
                        )) else emptyList()
                        n++
                        MailStore.Content(m.id, m.threadId, body, files)
                    }
                    store.saveContent(contents)
                    index.index(contents.mapNotNull { it.body })
                    index.indexFiles(contents.flatMap { c -> c.attachments.map { FileDoc(it.id, c.messageId, c.threadId, it.name!!, c.body?.subject, c.body?.sender) } })
                }
            }
            println("BENCH content: $n bodies, ${index.fileCount()} files, ${(System.nanoTime() - t0) / 1_000_000} ms")
        }
        AccountList(dir.resolve("accounts.json")).save(emails.map { AccountEntry(it, provider = if (it.endsWith(".net")) "imap" else "gmail") })
    }

    private fun run(store: MailStore, total: Int) {
        val rnd = Random(7)
        val people = (0 until 3000).map { "Person $it <p$it@example${it % 40}.org>" }
        val accounts = listOf(Ids.account("a@example.com"), Ids.account("b@example.com"), Ids.account("c@example.net", "imap"))
        for (a in accounts) store.saveAccount(AccountNode(id = a, provider = Ids.providerOf(a), email = Ids.emailOf(a)))
        val held = ArrayList<String>()  // Message-IDs stored, for the new account to answer
        val perAccount = total / accounts.size
        var n = 0
        val t0 = System.nanoTime()
        for (a in accounts) {
            val imap = a.startsWith("imap:")
            val batch = ArrayList<ParsedMessage>()
            var made = 0
            var t = 0
            while (made < perAccount) {
                val size = when (rnd.nextInt(100)) { in 0..64 -> 1; in 65..79 -> 2; in 80..92 -> rnd.nextInt(3, 6); else -> rnd.nextInt(6, 25) }
                val chain = ArrayList<String>()
                val subject = "Subject $a $t"
                // Some conversations are also held by another account (the same Message-IDs).
                val shared = held.isNotEmpty() && rnd.nextInt(100) < 5
                for (k in 0 until size) {
                    val mid = if (shared && k == 0) held[rnd.nextInt(held.size)] else "${a.substringAfter(':')}.$t.$k@mail.example"
                    val pid = "m$t.$k"
                    val headers = HashMap<String, String>()
                    headers["from"] = people[rnd.nextInt(people.size)]
                    headers["to"] = (0..rnd.nextInt(3)).joinToString(", ") { people[rnd.nextInt(people.size)] }
                    if (rnd.nextInt(4) == 0) headers["cc"] = (0..rnd.nextInt(2)).joinToString(", ") { people[rnd.nextInt(people.size)] }
                    headers["subject"] = if (k == 0) subject else "Re: $subject"
                    headers["message-id"] = "<$mid>"
                    if (chain.isNotEmpty()) {
                        headers["in-reply-to"] = "<${chain.last()}>"
                        headers["references"] = chain.takeLast(10).joinToString(" ") { "<$it>" }
                    }
                    chain += mid
                    val labels = buildList {
                        add(if (rnd.nextInt(10) < 6) "INBOX" else "SENT")
                        if (rnd.nextInt(5) == 0) add("UNREAD")
                        if (!imap && rnd.nextInt(4) == 0) add("CATEGORY_PROMOTIONS")
                        if (!imap && rnd.nextInt(20) == 0) add("Label_${rnd.nextInt(30)}")
                    }
                    val at = 1_600_000_000_000L + (n.toLong() * 60_000)
                    batch += Mapping.parse(a, GmailMessage(pid, if (imap) pid else "t$t", labels, "snippet $n", at, 1000, "text/plain", headers))
                    made++; n++
                    if (batch.size == 500) { store.saveFetched(a, batch); batch.clear() }
                }
                held += chain
                t++
            }
            if (batch.isNotEmpty()) store.saveFetched(a, batch)
            println("BENCH built $a: $made messages, ${(System.nanoTime() - t0) / 1_000_000} ms so far")
        }
        val c = accounts.map { store.counts(it) }
        println("BENCH store: messages ${c.sumOf { it.messages }}, threads ${c.sumOf { it.threads }}, people ${c.first().people}, edges ${store.count("MATCH ()-[e]->() RETURN count(e)", emptyMap())}")

        // The new IMAP account: each message its own thread; some answer or are mail already held.
        val fresh = Ids.account("new@example.org", "imap")
        store.saveAccount(AccountNode(id = fresh, provider = "imap", email = "new@example.org"))
        var u = 0
        repeat(5) { b ->
            val batch = (0 until 200).map {
                val pid = "inbox.1.${u++}"
                val headers = HashMap<String, String>()
                headers["from"] = people[rnd.nextInt(people.size)]
                headers["to"] = "new@example.org"
                headers["subject"] = "New $u"
                when (rnd.nextInt(3)) {
                    0 -> headers["message-id"] = "<${held[rnd.nextInt(held.size)]}>"
                    1 -> {
                        val p = held[rnd.nextInt(held.size)]
                        headers["message-id"] = "<new.$u@mail.example>"
                        headers["in-reply-to"] = "<$p>"
                        headers["references"] = "<$p>"
                    }
                    else -> headers["message-id"] = "<new.$u@mail.example>"
                }
                Mapping.parse(fresh, GmailMessage(pid, pid, listOf("INBOX"), null, 1_700_000_000_000L + u, 1000, "text/plain", headers))
            }
            val s = System.nanoTime()
            store.saveFetched(fresh, batch)
            println("BENCH new-account batch $b: ${(System.nanoTime() - s) / 1_000_000} ms")
        }
    }
}
