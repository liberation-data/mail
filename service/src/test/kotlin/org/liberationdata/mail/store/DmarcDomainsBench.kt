package org.liberationdata.mail.store

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random
import kotlin.test.Test

/**
 * Not part of the normal run: `MAIL_DMARC_BENCH=<a scratch folder> ./gradlew test --tests '*DmarcDomainsBench*'`.
 * Builds there, once, a store of made-up Gmail mail (`MAIL_DMARC_BENCH_MESSAGES`, 100,000 by default, in one account),
 * two thirds of it passing DMARC for one of 2,000 domains, then times what the sync asks after each round for sender
 * pictures: the account's DMARC domains and its pictures kept.
 */
class DmarcDomainsBench {
    @Test
    fun `dmarc domains in a big store`() {
        val dir = System.getenv("MAIL_DMARC_BENCH")?.let(Path::of)
        assumeTrue(dir != null, "MAIL_DMARC_BENCH not set")
        Files.createDirectories(dir!!)
        val file = dir.resolve("mail.db")
        val fresh = !Files.exists(file)
        val a = Ids.account("a@example.com")
        MailStore(file).use { store ->
            if (fresh) build(store, a, System.getenv("MAIL_DMARC_BENCH_MESSAGES")?.toIntOrNull() ?: 100_000)
            repeat(5) { round ->
                val t = System.nanoTime()
                val domains = store.dmarcDomains(a)
                val kept = store.pictures(a)
                println("BENCH dmarc domains + pictures, round $round: ${(System.nanoTime() - t) / 1_000_000} ms (${domains.size} domains, ${kept.size} kept)")
            }
        }
    }

    private fun build(store: MailStore, a: String, total: Int) {
        val rnd = Random(7)
        store.saveAccount(AccountNode(id = a, provider = "gmail", email = Ids.emailOf(a)))
        val batch = ArrayList<org.liberationdata.mail.gmail.ParsedMessage>()
        for (n in 0 until total) {
            val d = "brand${rnd.nextInt(2000)}.example"
            val auth = if (rnd.nextInt(3) == 0) null else "mx.google.com; dmarc=pass header.from=$d"
            val headers = mapOf("from" to "News <news@$d>", "to" to "a@example.com", "subject" to "Subject $n", "message-id" to "<$n@mail.example>")
            batch += Mapping.parse(a, GmailMessage("m$n", "t${n / 5}", listOf("INBOX"), "snippet $n", 1_600_000_000_000L + n * 60_000L, 1000, "text/plain", headers, authResults = auth))
            if (batch.size == 500) { store.saveFetched(a, batch); batch.clear() }
        }
        if (batch.isNotEmpty()) store.saveFetched(a, batch)
    }
}
