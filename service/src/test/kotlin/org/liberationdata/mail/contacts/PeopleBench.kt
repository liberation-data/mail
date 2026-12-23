package org.liberationdata.mail.contacts

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.random.Random
import kotlin.test.Test

/**
 * Not part of the normal run: `MAIL_PEOPLE_BENCH=60000 ./gradlew test --tests '*PeopleBench*'`. Times Compose's suggestions
 * over that many made-up messages with some 10,000 people, a few of them in much of the mail, as they are: reading who is
 * in it, the first answer, every letter of 40 names and addresses typed, and the answer just after new mail.
 */
class PeopleBench {
    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `who to write to in a big store`() {
        val total = System.getenv("MAIL_PEOPLE_BENCH")?.toIntOrNull()
        assumeTrue(total != null, "MAIL_PEOPLE_BENCH not set")
        val dir = Files.createTempDirectory("people-bench")
        try {
            MailStore(dir.resolve("mail.db")).use { run(it, total!!) }
        } finally {
            dir.deleteRecursively()
        }
    }

    private val acct = Ids.account("me@example.com")
    private val rnd = Random(7)
    private val sounds = listOf("an", "be", "co", "da", "el", "fi", "go", "ha", "im", "jo", "ka", "lu", "mé", "no", "ør", "pa", "ri", "sa", "to", "vi")
    private fun word(n: Int) = buildString { var k = n; repeat(3) { append(sounds[k % sounds.size]); k /= sounds.size } }.replaceFirstChar(Char::uppercase)
    private val people = (0 until 11_000).map { "${word(it)} ${word(it * 7 + 3)} <p$it.${word(it % 400).filter { c -> c.code < 128 }.lowercase()}@${word(it % 300).filter { c -> c.code < 128 }.lowercase()}.example>" }
    private fun someone() = people[(people.size * rnd.nextDouble().let { it * it }).toInt()]

    private fun message(id: Int, at: Long) = rnd.nextInt(6).let { kind ->
        val headers = mapOf("from" to if (kind == 0) "Me <me@example.com>" else someone(), "to" to if (kind == 0) "${someone()}, ${someone()}" else "me@example.com", "subject" to "About $id", "message-id" to "<$id@mail.example>")
        Mapping.parse(acct, GmailMessage("m$id", "t${id * 2 / 3}", listOf(if (kind == 0) "SENT" else "INBOX") + if (kind == 1) listOf("CATEGORY_UPDATES") else emptyList(), "", at, 1000, "text/plain", headers))
    }

    private fun <T> timed(what: String, block: () -> T): T {
        val t = System.nanoTime()
        return block().also { println("BENCH $what: ${(System.nanoTime() - t) / 1000 / 1000.0} ms") }
    }

    private fun run(store: MailStore, total: Int) {
        val now = System.currentTimeMillis()
        timed("$total messages stored") { (0 until total).map { message(it, now - (1 + it) * 40 * 60_000L) }.chunked(500).forEach { store.saveFetched(acct, it) } }
        val mail = MailContacts(store)
        println("BENCH ${timed("who is in the mail read") { mail.people(setOf(acct)) }.size} people")
        // The part of that which reads what the person calls those who never wrote back (#161).
        val silent = store.correspondents(acct).let { (heard, written) -> written.map { it.email } - heard.mapTo(HashSet()) { it.email } }
        timed("the names given to ${silent.size} who never wrote back") { store.namesGiven(acct, silent) }
        timed("the names given to everyone written to") { store.namesGiven(acct, store.correspondents(acct).second.map { it.email }) }
        // Oneself, who the received mail is all to: written to once, and never heard from.
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("self", "self", listOf("SENT"), "", now - 1, 1000, "text/plain", mapOf("from" to "Me <me@example.com>", "to" to "Me <me@example.com>", "subject" to "Note")))))
        timed("the names given to oneself") { store.namesGiven(acct, listOf("me@example.com")) }
        val book = ContactBook(listOf(mail))
        fun ask(typed: String) = book.suggest(typed, setOf(acct), setOf("me@example.com"))
        timed("first answer") { ask("a") }
        val typed = (0 until 40).flatMap { i -> people[i * 250].let { if (i % 2 == 0) it else it.substringAfter('<').trimEnd('>') }.let { p -> (1..minOf(12, p.length)).map { p.take(it) } } }
        val took = typed.map { t -> System.nanoTime().let { s -> ask(t); (System.nanoTime() - s) / 1e6 } }.sorted()
        println("BENCH ${took.size} letters typed: median %.2f ms, 95%% %.2f ms, worst %.2f ms".format(took[took.size / 2], took[took.size * 95 / 100], took.last()))
        val after = (0 until 20).map { i -> store.saveFetched(acct, listOf(message(total + i, now + i))); System.nanoTime().let { s -> ask("an"); (System.nanoTime() - s) / 1e6 } }.sorted()
        println("BENCH the answer just after new mail, 20 times: median %.2f ms, worst %.2f ms".format(after[10], after.last()))
        mail.close()
    }
}
