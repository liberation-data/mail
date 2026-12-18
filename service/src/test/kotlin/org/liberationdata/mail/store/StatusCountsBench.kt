package org.liberationdata.mail.store

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ParsedMessage
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random
import kotlin.test.Test

/**
 * Not part of the normal run: `MAIL_STATUS_BENCH=<a scratch folder> ./gradlew test --tests '*StatusCountsBench*'`.
 * Builds there, once, a store of made-up mail (two accounts, 50,000 messages and 10,000 threads each, a fifth of them
 * with bodies and a tenth with a file), then times the counts GET /api/sync/status makes for both accounts.
 * `MAIL_STATUS_BENCH_MESSAGES` changes the size.
 */
class StatusCountsBench {
    @Test
    fun `status counts in a big store`() {
        val dir = System.getenv("MAIL_STATUS_BENCH")?.let(Path::of)
        assumeTrue(dir != null, "MAIL_STATUS_BENCH not set")
        Files.createDirectories(dir!!)
        val file = dir.resolve("mail.db")
        val fresh = !Files.exists(file)
        val accounts = listOf(Ids.account("a@example.com"), Ids.account("b@example.com"))
        val opened = System.nanoTime()
        MailStore(file).use { store ->
            println("BENCH opened (schema enforced) in ${ms(opened)} ms")
            if (fresh) build(store, accounts, System.getenv("MAIL_STATUS_BENCH_MESSAGES")?.toIntOrNull() ?: 100_000)
            repeat(3) { round ->
                val t = System.nanoTime()
                val shared = store.sharedCounts()
                val each = accounts.map { store.stored(it, shared) }
                println("BENCH status counts, both accounts, round $round: ${ms(t)} ms (${each.map { it.counts.messages to it.counts.threads }})")
            }
            val t = System.nanoTime()
            accounts.forEach { store.account(it) }
            println("BENCH light status (accounts only): ${ms(t)} ms")
        }
    }

    private fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    private fun build(store: MailStore, accounts: List<String>, total: Int) {
        val rnd = Random(11)
        val people = (0 until 3000).map { "Person $it <p$it@example${it % 40}.org>" }
        val t0 = System.nanoTime()
        var n = 0
        for (a in accounts) {
            store.saveAccount(AccountNode(id = a, provider = "gmail", email = Ids.emailOf(a)))
            val batch = ArrayList<ParsedMessage>()
            var t = 0
            var made = 0
            while (made < total / accounts.size) {
                val size = rnd.nextInt(1, 10)  // five a thread, on average
                for (k in 0 until size) {
                    val labels = buildList {
                        add(listOf("INBOX", "INBOX", "SENT", "TRASH", "DRAFT")[rnd.nextInt(5)])
                        if (rnd.nextInt(5) == 0) add("UNREAD")
                        if (rnd.nextInt(10) == 0) add("STARRED")
                        if (rnd.nextInt(4) == 0) add("CATEGORY_PROMOTIONS")
                    }
                    val headers = mapOf("from" to people[rnd.nextInt(people.size)], "to" to people[rnd.nextInt(people.size)], "subject" to "Subject $t", "message-id" to "<$a.$t.$k@mail.example>")
                    batch += Mapping.parse(a, GmailMessage("m$t.$k", "t$t", labels, "snippet $n", 1_600_000_000_000L + n * 60_000L, 1000, "text/plain", headers))
                    made++; n++
                    if (batch.size == 500) { save(store, a, batch, rnd); batch.clear() }
                }
                t++
            }
            if (batch.isNotEmpty()) save(store, a, batch, rnd)
            println("BENCH built $a: $made messages, $t threads, ${ms(t0)} ms so far")
        }
    }

    private fun save(store: MailStore, a: String, batch: List<ParsedMessage>, rnd: Random) {
        store.saveFetched(a, batch)
        val contents = batch.filter { rnd.nextInt(5) == 0 }.map { p ->
            val m = p.node
            val body = BodyNode(m.id, m.threadId, a, m.at, m.subject, m.fromEmail, "text of ${m.id}", true)
            val files = if (rnd.nextInt(2) == 0) listOf(AttachmentNode("${m.id}:a:1", m.id, a, m.threadId, m.at, "1", null, "f.pdf", "application/pdf", 3, inline = false, listed = true)) else emptyList()
            MailStore.Content(m.id, m.threadId, body, files)
        }
        store.saveContent(contents)
    }
}
