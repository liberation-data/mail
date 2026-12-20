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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Bodies fetched in the background, opened, answered in any order, signed out of at any moment, by chance: each is
 * answered only when the test says, so nothing here waits on a clock. MAIL_SEEDS runs more.
 */
class ContentFetcherSeededTest {
    private val dir: Path = Files.createTempDirectory("content-seeds-test")

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() = dir.deleteRecursively()

    @Test
    fun `whatever comes when, each message is fetched once at a time, everyone is answered, and nothing is left behind`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            for (seed in 1L..(System.getenv("MAIL_SEEDS")?.toLong() ?: 25)) try {
                Run(seed, store).check()
            } catch (e: Throwable) {
                throw AssertionError("seed $seed: ${e.message}", e)
            }
        }
    }

    /** A message asked for, answered when the test gets to it. */
    private class Asked(val id: String) {
        val answer = CompletableFuture<() -> MessageContent?>()
    }

    private class Opener(val ids: List<String>, val thread: Thread) {
        @Volatile var failed: Throwable? = null
    }

    private inner class Run(seed: Long, private val store: MailStore) {
        private val random = Random(seed)
        private val email = "seed$seed@example.com"
        private val acct = Ids.account(email)
        private val files = ContentFiles(dir.resolve("seed$seed"))
        private val messages = List(1 + random.nextInt(14)) { "s${seed}m$it" }
        private val ids = messages.map { Ids.message(acct, it) }
        private val wrong = Collections.synchronizedList(mutableListOf<String>())
        private val fetching = ConcurrentHashMap.newKeySet<String>()
        private val asked = Collections.synchronizedList(mutableListOf<Asked>())
        private val openers = mutableListOf<Opener>()
        /** A whole batch is lost with one that fails (#183), what it had on the disk too: only some seeds have any. */
        private val failures = random.nextInt(4) == 0
        /** Gmail's calls end with an interrupt, an IMAP server's don't. */
        private val interruptible = random.nextBoolean()
        @Volatile private var stopped = false

        private val source = object : ContentSource {
            override fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent? {
                if (!fetching.add(m.id)) wrong += "${m.id} fetched twice at once"
                val mine = Asked(m.id).also(asked::add)
                try {
                    while (true) try {
                        return mine.answer.get()()
                    } catch (e: InterruptedException) {
                        if (interruptible) throw e
                    }
                } finally {
                    asked -= mine
                    fetching -= m.id
                }
            }

            override fun download(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray? = null
        }
        private val fetcher = ContentFetcher(source, store, files, null, concurrency = 1 + random.nextInt(4), batch = 1 + random.nextInt(8), log = {}, download = { Download.OPENED })
        private val run = Thread { fetcher.run({ acct }, { stopped }) }.apply { isDaemon = true }

        private fun open() {
            val some = ids.shuffled(random).take(1 + random.nextInt(ids.size))
            lateinit var it: Opener
            it = Opener(some, Thread {
                try {
                    fetcher.bodiesNow(some)
                    val without = store.messages(some).filter { m -> m.bodyFetched == null }
                    if (without.isNotEmpty() && !stopped) wrong += "opened with no body: ${without.map { m -> m.id }}"
                } catch (e: Throwable) {
                    it.failed = e
                }
            }.apply { isDaemon = true })
            openers += it
            it.thread.start()
        }

        private fun answer() {
            val one = synchronized(asked) { if (asked.isEmpty()) null else asked[random.nextInt(asked.size)] } ?: return
            val what = random.nextInt(12)
            one.answer.complete {
                when {
                    what == 0 -> null
                    what == 1 -> throw ContentRefusedException("no")
                    what == 2 && failures -> throw IOException("lost")
                    else -> MessageContent("Words", "<p>Words</p>", listOf(MimeAttachment(partId = "1", name = "note.txt", mimeType = "text/plain", size = 4, contentId = null, inline = false, attachmentId = null, data = "note".toByteArray())))
                }
            }
        }

        private fun until(what: String, done: () -> Boolean) {
            val end = System.nanoTime() + 20_000_000_000
            while (!done()) {
                check(System.nanoTime() < end) { what }
                answer()
                Thread.sleep(0, 200_000)
            }
        }

        fun check() {
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = email))
            store.saveFetched(acct, messages.mapIndexed { i, it ->
                Mapping.parse(acct, GmailMessage(it, "t$it", listOf("INBOX"), "s", 1_000_000L + i, 100, "multipart/mixed", mapOf("from" to "Ada <ada@example.org>", "subject" to "S")))
            })
            run.start()
            repeat(random.nextInt(30)) {
                when (random.nextInt(5)) {
                    0 -> open()
                    1 -> fetcher.wake()
                    2 -> Thread.sleep(random.nextInt(3).toLong())
                    else -> answer()
                }
            }
            if (random.nextInt(3) == 0) {
                // Left alone, all of it comes.
                until("mail never fetched") { fetcher.wake(); store.unbodied(acct, 1).isEmpty() }
                until("an opener waits for ever") { openers.none { it.thread.isAlive } }
            }
            stopped = true
            fetcher.wake()
            repeat(random.nextInt(4)) { answer() }
            if (random.nextBoolean()) open()
            // As AccountRun.stop: it has had its time by now, so it isn't in the middle of handing out its batch.
            until("the run neither waits nor ends") { run.state == Thread.State.WAITING || run.state == Thread.State.TIMED_WAITING || run.state == Thread.State.TERMINATED }
            fetcher.close()
            if (random.nextBoolean()) open()
            if (random.nextBoolean()) files.delete(store.removeAccount(acct))
            until("someone waits for ever after closing") { !run.isAlive && openers.none { it.thread.isAlive } }
            until("a fetch never ends") { fetching.isEmpty() }

            check(wrong.isEmpty()) { wrong.toString() }
            for (o in openers) if (o.failed != null) check(failures || o.failed is SyncStoppedException || o.failed is java.util.concurrent.RejectedExecutionException) { "an opener was told ${o.failed}" }
            files.delete(store.removeAccount(acct))
            if (failures) return
            // A conversation being opened as Mail is signed out of may leave its files (#184).
            val leaves = openers.filter { it.failed != null }.flatMap { it.ids }.toSet()
            files.delete(leaves.flatMap { listOf(files.saveHtml(it, ""), files.saveFile("$it:a:1", ByteArray(0))) })
            val left = Files.walk(files.root).use { all -> all.filter(Files::isRegularFile).map { it.toString() }.toList() }
            check(left.isEmpty()) { "left behind: $left" }
        }
    }
}
