package org.liberationdata.mail.store

import org.liberationdata.mail.sync.ForgetContent
import org.liberationdata.mail.sync.deleteShortly
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The log of writes that keep the store to themselves (#665): what each line names, how its time is told apart, and that none of the mail is in it. */
class WriteTimesTest {
    private val dir = Files.createTempDirectory("write-times")
    private val log = CopyOnWriteArrayList<String>()
    private val acct = Ids.account("me@example.com")
    private val stores = ArrayList<MailStore>()

    private fun store(slow: Long) = MailStore(dir.resolve("mail${stores.size}.db"), readTimes = ReadTimes({}), writeTimes = WriteTimes({ log += it }, slowNanos = slow)).also { stores += it }
    private fun mail(vararg ids: Int) = ids.map { Mapping.parse(acct, GmailMessage("m$it", "t$it", listOf("INBOX"), "kiwi $it", 1000L * it, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "to" to "me@example.com", "subject" to "Kiwi $it"))) }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        stores.forEach { it.close() }
        dir.deleteRecursively()
    }

    @Test
    fun `a slow write says what it is, how its time went, and its slowest steps with their rows`() {
        val store = store(slow = 0)
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        log.clear()
        store.saveFetched(acct, mail(1, 2, 3))
        val line = log.single()
        assertTrue(
            Regex(
                """Slow write: WriteTimesTest\.a slow write says .* > saveFetched:\d+ held the store \d+ ms, after waiting \d+ ms for it; \d+ reads? \d+ ms \(\d+ rows\), \d+ writes \d+ ms \(\d+ rows\), """ +
                    """1 transaction \(\d+ ms to begin, \d+ ms to commit\); slowest: (\S.* > \w+:\d+ \d+ ms \(\d+ rows?\)(; )?){3}""",
            ).matches(line),
            line,
        )
        assertTrue("; 0 reads" !in line && " 0 writes" !in line, line)
        assertTrue(listOf("kiwi", "example", "ada", "@", "gmail:").none { it in line.lowercase().substringAfter("savefetched") }, line)
    }

    @Test
    fun `several transactions of one hold are one line, and those inside another aren't counted`() {
        val store = store(slow = 0)
        log.clear()
        store.alone {
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
            store.transaction { store.saveFetched(acct, mail(1)) }
        }
        assertEquals(1, log.size, "$log")
        assertTrue(", 2 transactions (" in log.single(), log.single())
    }

    @Test
    fun `nothing is said of a write that isn't slow`() {
        val store = store(slow = TimeUnit.HOURS.toNanos(1))
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        store.alone { store.saveFetched(acct, mail(1)) }
        assertEquals(emptyList(), log.toList())
    }

    @Test
    fun `two holds of one function are told apart by their lines, each said`() {
        val store = store(slow = 0)
        log.clear()
        store.alone { store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com")) }
        store.alone { store.saveFetched(acct, mail(1)) }
        assertEquals(2, log.map { Regex(""":(\d+) held the store""").find(it)!!.groupValues[1] }.distinct().size, "$log")
    }

    @Test
    fun `a line of the code goes with the function it is in, when that one is on the stack twice`() {
        val store = store(slow = 0)
        log.clear()
        store.askThenWrite({ }) { _, _ -> }
        assertTrue(Regex(""" > watchingLabels > askThenWrite:\d+ held the store """).containsMatchIn(log.single()), log.single())
    }

    @Test
    fun `what waits for the search index before the lock is taken says nothing of which write it is (#815)`() {
        val store = store(slow = 0)
        log.clear()
        val forget = ForgetContent(store, ContentFiles(dir.resolve("data")), null)
        store.deleteShortly(listOf("none"), forget) { store.alone(it) }
        assertTrue("deleteShortly > " in log.single() && "beside" !in log.single(), log.single())
    }

    @Test
    fun `a step is at the line that asked, not in the helper that ran it`() {
        val store = MailStore(dir.resolve("steps.db"), readTimes = ReadTimes({}), writeTimes = WriteTimes({ log += it }, slowNanos = 0, named = 1000)).also { stores += it }
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
        store.saveFetched(acct, mail(1))
        log.clear()
        store.setLabels(acct, mapOf(Ids.message(acct, "m1") to setOf("INBOX", "STARRED")))
        val line = log.single()
        assertTrue(Regex("""> setLabels:\d+ \d+ ms""").containsMatchIn(line), line)
        assertTrue(Regex("""\b(ids|pairs|rows|passIds|count|groups|setOnMessages):\d""").find(line) == null, line)
    }

    @Test
    fun `one that waited doesn't keep its own long hold soon after from being said`() {
        fun hold(ms: Long) = times.hold(lock) { pass(ms) }
        fun waiting(ms: Long) {
            lock.lock()
            val done = CountDownLatch(1)
            thread { hold(1); done.countDown() }
            while (!lock.hasQueuedThreads()) Thread.sleep(1)
            pass(ms)
            lock.unlock()
            assertTrue(done.await(60, TimeUnit.SECONDS))
        }
        waiting(3000)
        hold(1000)
        assertEquals(1, log.count { "after waiting 0 ms" in it }, "$log")
        assertEquals(2, log.size, "$log")
        // Neither half as long again.
        hold(1500)
        assertEquals(2, log.size, "$log")
        // Nor waits and holds by turns, each kept in mind through the other's line.
        waiting(3000)
        assertEquals(2, log.size, "$log")
        waiting(7000)
        assertEquals(3, log.size, "$log")
        hold(1000)
        assertEquals(3, log.size, "$log")
    }

    private val now = AtomicLong()
    private val times = WriteTimes({ log += it }, clock = now::get)
    private val lock = ReentrantLock()
    private fun another() = times.hold(lock) { pass(600) }
    private fun pass(ms: Long) = now.addAndGet(ms * 1_000_000)

    @Test
    fun `its reads, writes, beginning and commit are told apart, and one that fails is timed too`() {
        assertTrue(runCatching {
            times.hold(lock) {
                times.committing<Unit> { within ->
                    pass(5)
                    try {
                        within {
                            times.write(40) { pass(100) }
                            pass(7)
                            times.write(2) { pass(20) }
                            error("no")
                        }
                    } finally {
                        pass(900)
                    }
                }
            }
        }.isFailure)
        assertTrue(!lock.isLocked)
        assertTrue(" held the store 1032 ms, after waiting 0 ms for it; 0 reads 0 ms (0 rows), 2 writes 120 ms (42 rows), 1 transaction (5 ms to begin, 900 ms to commit); slowest: " in log.single(), log.single())
        assertTrue(Regex("""slowest: .* 100 ms \(40 rows\); .* 20 ms \(2 rows\)$""").containsMatchIn(log.single()), log.single())
    }

    @Test
    fun `one that can't begin says that is where its time went, and a log that fails hides nothing`() {
        val failing = WriteTimes({ log += it; error("no log") }, clock = now::get)
        val thrown = runCatching {
            failing.hold(lock) {
                failing.committing<Unit> {
                    pass(800)
                    error("no transaction")
                }
            }
        }.exceptionOrNull()
        assertEquals("no transaction", thrown?.message)
        assertTrue(!lock.isLocked)
        assertTrue(log.single().endsWith(", 1 transaction (800 ms to begin, 0 ms to commit)"), log.single())
    }

    private fun run() = times.hold(lock) { pass(600) }

    @Test
    fun `one from a function called run, as the sync's is, is named by it`() {
        this.run()
        assertTrue(Regex(""" > WriteTimesTest\.run:\d+ held the store 600 ms""").containsMatchIn(log.single()), log.single())
    }

    @Test
    fun `one that waited for the store says so, however short it is itself`() {
        lock.lock()
        val done = CountDownLatch(1)
        thread { times.hold(lock) { pass(1) }; done.countDown() }
        while (!lock.hasQueuedThreads()) Thread.sleep(1)
        pass(3000)
        lock.unlock()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertTrue(" held the store 1 ms, after waiting 3000 ms for it; " in log.single(), log.single())
    }

    @Test
    fun `one again and again is said once a minute, or when it is twice as slow, with how many weren't`() {
        fun hold(ms: Long) = times.hold(lock) { pass(ms) }
        hold(600)
        hold(700)
        hold(800)
        assertEquals(1, log.size, "$log")
        hold(1200)
        assertEquals(2, log.size, "$log")
        assertTrue(log[1].endsWith("; 2 more slow ones of it since its last line"), log[1])
        pass(60_000)
        hold(600)
        assertEquals(3, log.size, "$log")
        assertTrue("since its last line" !in log[2], log[2])
        // Another write's is its own.
        another()
        assertEquals(4, log.size, "$log")
    }
}
