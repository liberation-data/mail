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
 * Bodies fetched in the background, opened, answered in any order, failing, signed out of at any moment, by chance: each is
 * answered only when the test says, and the clock those that failed wait by is the test's. At the end no file is left that
 * the store doesn't know, whatever happened. MAIL_SEEDS runs more.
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
        /** Of twelve answers, how many are failures: none, some, or most (a server that is down). */
        private val failures = listOf(0, 1, 3, 9)[random.nextInt(4)]
        /** Messages that fail whenever the background asks, and never come. */
        private val bad = ids.filter { random.nextInt(8) == 0 }.toSet()
        private val clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000)
        /** Gmail's calls end with an interrupt, an IMAP server's don't. */
        private val interruptible = random.nextBoolean()
        @Volatile private var stopped = false
        @Volatile private var closed = false

        private val source = object : ContentSource {
            override fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent? {
                if (!fetching.add(m.id)) wrong += "${m.id} fetched twice at once"
                val mine = Asked(m.id)
                try {
                    // Throws in a thread that was just interrupted: the store's connections are handed out by a pool.
                    if (store.messages(listOf(m.id)).any { it.bodyFetched != null }) wrong += "${m.id} fetched though it is stored"
                    asked += mine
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
        private val fetcher = ContentFetcher(source, store, files, null, concurrency = 1 + random.nextInt(4), batch = 1 + random.nextInt(8), log = {}, clock = clock::get, download = { Download.OPENED })
        private val run = Thread { fetcher.run({ acct }, { stopped }) }.apply { isDaemon = true }

        private fun open() {
            val some = ids.shuffled(random).take(1 + random.nextInt(ids.size))
            lateinit var it: Opener
            it = Opener(some, Thread {
                try {
                    fetcher.bodiesNow(some)
                    val without = store.messages(some).filter { m -> m.bodyFetched == null }
                    if (without.isNotEmpty() && !stopped && !closed) wrong += "opened with no body: ${without.map { m -> m.id }}"
                } catch (e: Throwable) {
                    it.failed = e
                }
            }.apply { isDaemon = true })
            openers += it
            it.thread.start()
        }

        private fun answer(failures: Int = this.failures) {
            val one = synchronized(asked) { if (asked.isEmpty()) null else asked[random.nextInt(asked.size)] } ?: return
            val what = random.nextInt(12)
            one.answer.complete {
                when {
                    one.id in bad -> throw IOException("never")
                    what < failures -> throw IOException("lost")
                    what == 10 -> null
                    what == 11 -> throw ContentRefusedException("no")
                    else -> MessageContent("Words", "<p>Words</p>", listOf(MimeAttachment(partId = "1", name = "note.txt", mimeType = "text/plain", size = 4, contentId = null, inline = false, attachmentId = null, data = "note".toByteArray())))
                }
            }
        }

        private fun until(what: String, works: Boolean = false, done: () -> Boolean) {
            val end = System.nanoTime() + 20_000_000_000
            while (!done()) {
                check(System.nanoTime() < end) { what }
                answer(if (works) 0 else failures)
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
                when (random.nextInt(6)) {
                    5 -> clock.addAndGet(random.nextInt(200_000).toLong())
                    0 -> open()
                    1 -> fetcher.wake()
                    2 -> Thread.sleep(random.nextInt(3).toLong())
                    else -> answer()
                }
            }
            if (random.nextInt(3) == 0) {
                // Left alone, all of it comes: the rest though the bad ones never do, and once the server works, what had failed as well.
                until("mail never fetched", works = true) {
                    clock.addAndGet(20_000)
                    fetcher.wake()
                    store.unbodied(acct, 20).all { it.id in bad }
                }
                until("an opener waits for ever") { openers.none { it.thread.isAlive } }
            }
            stopped = true
            fetcher.wake()
            repeat(random.nextInt(4)) { answer() }
            if (random.nextBoolean()) open()
            if (random.nextBoolean()) Thread.sleep(0, random.nextInt(1_000_000))
            fetcher.close()
            // From here nothing is written, whatever still comes in: the account's mail goes at once.
            val stored = store.messages(ids).associate { it.id to it.bodyFetched }
            if (random.nextBoolean()) answer()
            check(store.messages(ids).associate { it.id to it.bodyFetched } == stored) { "stored after closing" }
            files.delete(store.removeAccount(acct))
            closed = true
            if (random.nextBoolean()) open()
            // Nobody waits for what hasn't been answered; what is, comes to nothing.
            val end = System.nanoTime() + 20_000_000_000
            while (run.isAlive || openers.any { it.thread.isAlive }) {
                check(System.nanoTime() < end) { "someone waits for ever after closing" }
                Thread.sleep(0, 200_000)
            }
            until("a fetch never ends") { fetching.isEmpty() }

            check(wrong.isEmpty()) { wrong.toString() }
            for (o in openers) o.failed?.let { check(it is SyncStoppedException || (it is IOException && (failures > 0 || o.ids.any(bad::contains)))) { "an opener was told $it" } }
            check(store.bodies(ids).isEmpty() && store.attachmentsOf(ids).isEmpty() && store.account(acct) == null) { "some of it is stored again" }
            // What was being written to the disk for an answer too late is taken away by whoever wrote it.
            fun left() = Files.walk(files.root).use { all -> all.filter(Files::isRegularFile).map { it.toString() }.toList() }
            until("left behind: ${left()}") { left().isEmpty() }
        }
    }
}
