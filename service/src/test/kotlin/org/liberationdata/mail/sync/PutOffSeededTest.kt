package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.MessageContent
import org.liberationdata.mail.gmail.MimeAttachment
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * The background's rounds over hours of a made-up clock, by chance: messages and files that come at once, sometimes or
 * never; the server up, down, up for the sync alone, or limiting the rate; openings, Get new mail, restarts. Then it works
 * again, and all that can come does within an hour and two minutes, and two more for each that never does; and no round
 * asks for more that fails than [Run.mostFailed] says, nor any hour for one more than fourteen times (seven waits in its
 * first hour, each failure tried once more when nothing was heard from the server before the next round).
 * MAIL_SEEDS runs more.
 */
class PutOffSeededTest {
    private val dir: Path = Files.createTempDirectory("put-off-seeds-test")

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() = dir.deleteRecursively()

    @Test
    fun `whatever fails and however long, all that can come does, and the server isn't asked again and again`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            for (seed in 1L..(System.getenv("MAIL_SEEDS")?.toLong() ?: 5)) try {
                Run(seed, store).check()
            } catch (e: Throwable) {
                throw AssertionError("seed $seed: ${e.message}", e)
            }
        }
    }

    private enum class Server { UP, DOWN, SYNC_ALONE, RATE }

    private inner class Run(private val seed: Long, private val store: MailStore) {
        private val random = Random(seed)
        private val email = "seed$seed@example.com"
        private val acct = Ids.account(email)
        private val files = ContentFiles(dir.resolve("seed$seed"))
        private val minute = 60_000L
        private val start = 1_000L * 86_400_000
        private val clock = AtomicLong(start)
        /** How often of ten each fails: never, sometimes, always. Files under their own names. */
        private val fails = HashMap<String, Int>()
        private val messages = List(5 + random.nextInt(25)) { "g$it" } + List(if (random.nextInt(4) == 0) random.nextInt(60) else random.nextInt(9)) { "b$it" }
        private val never: Int
        private val concurrency = 1 + random.nextInt(4)
        @Volatile private var server = Server.UP
        private val failed = AtomicInteger()
        private val worked = AtomicInteger()
        /** When each was asked for and failed. */
        private val times = Collections.synchronizedMap(HashMap<String, MutableList<Long>>())
        private var nextSync = 0L

        init {
            for (m in messages) {
                fails[m] = if (m.startsWith("b")) 10 else if (random.nextInt(4) == 0) 3 + random.nextInt(5) else 0
                fails["file $m"] = listOf(0, 0, 0, 5, 10)[random.nextInt(5)]
            }
            never = fails.values.count { it == 10 }
        }

        private fun ask(what: String) {
            sync()
            val works = when (server) {
                Server.UP -> synchronized(random) { random.nextInt(10) } >= fails.getValue(what)
                else -> false
            }
            // As long as the tries within one request take.
            clock.addAndGet(if (works) 300 else if (server == Server.RATE) 2 * minute else 4_000)
            if (works) worked.incrementAndGet()
            else {
                failed.incrementAndGet()
                times.getOrPut(what) { Collections.synchronizedList(mutableListOf()) } += clock.get()
                throw IOException("lost")
            }
        }

        private val source = object : ContentSource {
            override fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent {
                ask(m.providerId)
                return MessageContent("Words", null, listOf(MimeAttachment(partId = "1", name = "x.bin", mimeType = "application/x", size = 4, contentId = null, inline = false, attachmentId = "a", data = null)))
            }

            override fun download(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray {
                ask("file ${m.providerId}")
                return byteArrayOf(1)
            }
        }

        private fun new() = ContentFetcher(source, store, files, null, concurrency = concurrency, batch = 40, log = {}, clock = clock::get, download = { Download.RECENT }, freeSpace = { Long.MAX_VALUE })
        private var fetcher = new()

        private fun sync() = synchronized(this) {
            if (clock.get() < nextSync) return@synchronized
            nextSync = clock.get() + 2 * minute
            if (server == Server.UP || server == Server.SYNC_ALONE) fetcher.serverAnswered()
        }

        /** The most that may fail in one round in which [worked] came: four in a row, and those asked beside the fourth, before each that came and after. */
        private fun mostFailed(worked: Int) = (worked + 1) * (PutOff.DOWN + concurrency - 1)

        private fun round() {
            sync()
            failed.set(0)
            worked.set(0)
            runCatching { fetcher.runOnce(acct) }.onFailure { check(it is IOException) { "$it" } }
            check(failed.get() <= mostFailed(worked.get())) { "${failed.get()} failed in a round where ${worked.get()} came, $concurrency at once" }
        }

        private fun left(): List<String> = store.unbodied(acct, 1000).map { it.providerId }.filter { fails.getValue(it) < 10 } +
            store.filesToPreload(acct, 0, 1000).map { "file " + it.messageId.substringAfterLast(':') }.filter { fails.getValue(it) < 10 }

        fun check() {
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = email))
            store.saveFetched(acct, messages.shuffled(random).mapIndexed { i, it ->
                Mapping.parse(acct, GmailMessage(it, "t$it", listOf("INBOX"), "s", start - i, 100, "multipart/mixed", mapOf("from" to "Ada <ada@example.org>", "subject" to "S")))
            })
            repeat(random.nextInt(150)) {
                if (random.nextInt(12) == 0) server = Server.entries[random.nextInt(4)]
                round()
                when (random.nextInt(30)) {
                    0 -> runCatching { fetcher.bodiesNow(messages.shuffled(random).take(1 + random.nextInt(4)).map { Ids.message(acct, it) }) }
                    1 -> fetcher.retryNow()
                    2 -> { fetcher.close(); fetcher = new() }
                    // Woken by new mail before its minute is up.
                    3 -> clock.addAndGet(random.nextInt(60_000) - minute)
                }
                clock.addAndGet(minute)
            }
            // From here the server works, and what came sometimes comes.
            server = Server.UP
            fails.replaceAll { _, f -> if (f < 10) 0 else f }
            times.clear()
            val from = clock.get()
            val bound = (62 + 2 * never) * minute
            while (left().isNotEmpty()) {
                check(clock.get() - from <= bound) { "still waiting after ${(clock.get() - from) / minute} min, $never never come: ${left()}" }
                round()
                clock.addAndGet(minute)
            }
            val took = (clock.get() - from) / minute
            repeat(180) { round(); clock.addAndGet(minute) }
            val most = times.values.maxOfOrNull { all -> all.maxOf { t -> all.count { it in t until t + 60 * minute } } } ?: 0
            if (System.getenv("MAIL_SEEDS") != null) println("seed $seed: never $never, took $took min, one asked $most times in an hour")
            check(most <= 14) { "one was asked for $most times within an hour" }
            fetcher.close()
            store.removeAccount(acct)
        }
    }
}
