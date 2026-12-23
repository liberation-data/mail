package org.liberationdata.mail.gmail

import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Each message sent once, however often, and whenever, it is asked for. */
class OnceOutboxTest {
    private val request = SendRequest(to = "tess@example.org", subject = "Hi", text = "Hello", html = "<p>Hello</p>", sendId = "0b5b1a52-6c6e-4c1f")
    private val sends = Collections.synchronizedList(mutableListOf<SendRequest>())

    /** An inner outbox that answers from [outcomes] in turn (an exception is thrown), "sent1" once they run out. */
    private fun inner(vararg outcomes: Any, gate: CountDownLatch? = null) = object : Outbox {
        val left = outcomes.toMutableList()
        override fun send(account: String, request: SendRequest): String {
            sends += request
            gate?.await(5, TimeUnit.SECONDS)
            val next = synchronized(left) { if (left.isEmpty()) "sent1" else left.removeAt(0) }
            if (next is Exception) throw next
            return next as String
        }
    }

    @Test
    fun `a retry after it was sent gives the same message, and sends nothing`() {
        val once = OnceOutbox(inner(), find = { _, _, _ -> error("not needed") })
        assertEquals("sent1", once.send("a", request))
        assertEquals("sent1", once.send("a", request.copy(text = "Edited")))
        assertEquals(1, sends.size)
    }

    @Test
    fun `a retry while it is still being sent waits for that send, and doesn't send`() {
        val gate = CountDownLatch(1)
        val once = OnceOutbox(inner(gate = gate), find = { _, _, _ -> error("not needed") })
        val pool = Executors.newFixedThreadPool(2)
        val first = pool.submit<String> { once.send("a", request) }
        while (sends.isEmpty()) Thread.sleep(5)
        val retry = pool.submit<String> { once.send("a", request) }
        Thread.sleep(100)
        gate.countDown()
        assertEquals("sent1", first.get(5, TimeUnit.SECONDS))
        assertEquals("sent1", retry.get(5, TimeUnit.SECONDS))
        assertEquals(1, sends.size)
        pool.shutdown()
    }

    @Test
    fun `a retry that waits too long for the first is uncertain, and still doesn't send`() {
        val gate = CountDownLatch(1)
        val once = OnceOutbox(inner(gate = gate), find = { _, _, _ -> error("not needed") }, wait = Duration.ofMillis(50))
        val pool = Executors.newSingleThreadExecutor()
        val first = pool.submit<String> { once.send("a", request) }
        while (sends.isEmpty()) Thread.sleep(5)
        assertFailsWith<SendUncertainException> { once.send("a", request) }
        gate.countDown()
        first.get(5, TimeUnit.SECONDS)
        assertEquals(1, sends.size)
        pool.shutdown()
    }

    @Test
    fun `after a send that surely failed, it may be sent again`() {
        val once = OnceOutbox(inner(SendRefusedException("Add someone to send this to, in To or Cc."), SendTooSlowException()), find = { _, _, _ -> error("not needed") })
        assertFailsWith<SendRefusedException> { once.send("a", request) }
        assertFailsWith<SendTooSlowException> { once.send("a", request) }
        assertEquals("sent1", once.send("a", request))
        assertEquals(3, sends.size)
    }

    @Test
    fun `after a lost answer it is looked for in Gmail, never sent blind`() {
        val looked = mutableListOf<Pair<String, String>>()
        var found: String? = null
        val once = OnceOutbox(inner(SendUncertainException("lost")), find = { account, r, _ -> looked += account to r.sendId!!; Look(found) })
        assertFailsWith<SendUncertainException> { once.send("a", request) }
        // Not in Gmail (yet): still uncertain, and not sent again.
        assertTrue(assertFailsWith<SendUncertainException> { once.send("a", request) }.looked)
        assertEquals(1, sends.size)
        // Gmail has it: it was sent.
        found = "gm42"
        assertEquals("gm42", once.send("a", request))
        assertEquals(1, sends.size)
        assertEquals(listOf("a" to "0b5b1a52-6c6e-4c1f", "a" to "0b5b1a52-6c6e-4c1f"), looked)
    }

    @Test
    fun `a lookup that fails after a lost answer is still uncertain, never a sure failure`() {
        val once = OnceOutbox(inner(SendUncertainException("lost")), find = { _, _, _ -> throw java.io.IOException("Gmail unreachable") })
        assertFailsWith<SendUncertainException> { once.send("a", request) }
        assertEquals("Gmail couldn't be asked just now", assertFailsWith<SendUncertainException> { once.send("a", request) }.message)
        assertEquals(1, sends.size)
    }

    @Test
    fun `one that may have gone and isn't found is sent when the person asks for it all the same, once for each time`() {
        val once = OnceOutbox(inner(SendUncertainException("lost"), SendUncertainException("lost again")), find = { _, _, _ -> Look() })
        // Asked for before anything was lost, it means nothing: the first try sends, and is the only one.
        assertFailsWith<SendUncertainException> { once.send("a", request.copy(anyway = true)) }
        assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true)) }
        assertEquals(1, sends.size)
        // Lost again: the person's word was for that try only.
        assertFalse(assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true, anyway = true)) }.looked)
        assertTrue(assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true)) }.looked)
        assertEquals(2, sends.size)
        assertEquals(Delivered("sent1"), once.deliver("a", request.copy(retry = true, anyway = true)))
        assertEquals(3, sends.size)
    }

    @Test
    fun `asked for all the same, it is still looked for first, and not sent when it is found, or can't be looked for`() {
        var lookup: () -> String? = { "gm42" }
        val once = OnceOutbox(inner(SendUncertainException("lost")), find = { _, _, _ -> Look(lookup()) })
        assertFailsWith<SendUncertainException> { once.send("a", request) }
        lookup = { throw java.io.IOException("Gmail unreachable") }
        assertFalse(assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true, anyway = true)) }.looked)
        lookup = { "gm42" }
        assertEquals(Delivered("gm42", already = true), once.deliver("a", request.copy(retry = true, anyway = true)))
        assertEquals(1, sends.size)
    }

    @Test
    fun `a retry this service knows nothing of is looked for before it is sent`() {
        var found: String? = "gm42"
        val once = OnceOutbox(inner(), find = { _, _, _ -> Look(found) })
        assertEquals("gm42", once.send("a", request.copy(retry = true)))
        assertEquals(0, sends.size)
        // Not in Gmail: its list may lag, so the person is asked; a first try isn't looked for.
        found = null
        val other = request.copy(sendId = "7c1d2e3f-0a9b-4c8d", retry = true)
        repeat(2) { assertTrue(assertFailsWith<SendUncertainException> { once.send("a", other) }.looked) }
        assertEquals(0, sends.size)
        assertEquals("sent1", once.send("a", other.copy(anyway = true)))
        assertEquals(1, sends.size)
        val first = OnceOutbox(inner(), find = { _, _, _ -> error("a first try isn't looked for") })
        assertEquals("sent1", first.send("a", request))
    }

    @Test
    fun `a retry this service knows nothing of, not ruled out by looking, is sent only when the person says so`() {
        for (look in listOf(Look(whole = false), Look(copyGone = true))) {
            sends.clear()
            val once = OnceOutbox(inner(NotSentException("Nothing was sent: no.")), find = { _, _, _ -> look })
            repeat(2) {
                val e = assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true)) }
                assertTrue(e.looked && e.message!!.startsWith("Mail keeps nothing of an earlier try, which may have gone. "), e.message)
            }
            assertEquals(0, sends.size)
            // Turned down, the earlier try may still have gone: asked again.
            assertTrue(assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true, anyway = true)) }.looked)
            assertTrue(assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true)) }.looked)
            assertEquals(Delivered("sent1"), once.deliver("a", request.copy(retry = true, anyway = true)))
            assertEquals(2, sends.size)
        }
    }

    @Test
    fun `it is looked for since its first try, however often it was tried since, or in the last 30 days`() {
        var now = Duration.ofDays(100).toMillis()
        val since = mutableListOf<Long>()
        val lost = Array<Any>(2) { SendUncertainException("lost") }
        val outcomes = OnceOutbox.Outcomes(clock = { now })
        val left = object : Outbox {
            val from = inner(*lost)
            override fun send(account: String, request: SendRequest) = outcomes.leaving(account, request).let { from.send(account, request) }
        }
        val once = OnceOutbox(left, find = { _, _, at -> since += at; Look() }, clock = { now }, outcomes = outcomes)
        val first = now
        assertFailsWith<SendUncertainException> { once.send("a", request) }
        now += 60_000
        assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true, anyway = true)) }
        now += 60_000
        assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true)) }
        assertEquals(listOf(first, first), since)
        // Nothing kept of the first try, and the next one's answer lost too: either may have gone, so the search still goes back to the first.
        since.clear()
        val unknown = request.copy(sendId = "7c1d2e3f-0a9b-4c8d", retry = true)
        val again = OnceOutbox(object : Outbox {
            override fun send(account: String, request: SendRequest): String = outcomes.leaving(account, request).let { throw SendUncertainException("lost") }
        }, find = { _, _, at -> since += at; Look() }, clock = { now }, outcomes = outcomes)
        val month = now - Duration.ofDays(30).toMillis()
        assertFailsWith<SendUncertainException> { again.send("a", unknown.copy(anyway = true)) }
        now += Duration.ofDays(2).toMillis()
        assertFailsWith<SendUncertainException> { again.send("a", unknown) }
        assertEquals(listOf(month, month), since)
    }

    @Test
    fun `it says whether an earlier try had sent it, or this request did`() {
        val once = OnceOutbox(inner(), find = { _, _, _ -> Look() })
        assertEquals(Delivered("sent1"), once.deliver("a", request))
        assertEquals(Delivered("sent1", already = true), once.deliver("a", request))
        // Looked for and found; looked for, not found, and sent now as the person asks.
        // Nothing is known of what that try said: what is there now may not have gone.
        assertEquals(Delivered("gm42", already = true, edited = true), OnceOutbox(inner(), find = { _, _, _ -> Look("gm42") }).deliver("a", request.copy(retry = true)))
        assertEquals(Delivered("sent1"), OnceOutbox(inner(), find = { _, _, _ -> Look() }).deliver("a", request.copy(retry = true, anyway = true)))
        // An answer lost, then found.
        val lost = OnceOutbox(inner(SendUncertainException("lost")), find = { _, _, _ -> Look("gm43") })
        assertFailsWith<SendUncertainException> { lost.deliver("a", request) }
        assertEquals(Delivered("gm43", already = true), lost.deliver("a", request))
    }

    @Test
    fun `a retry whose lookup failed is looked for again, and asked about when Gmail hasn't it`() {
        var lookup: () -> String? = { throw java.io.IOException("Gmail unreachable") }
        val once = OnceOutbox(inner(), find = { _, _, _ -> Look(lookup()) })
        assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true)) }
        assertEquals(0, sends.size)
        // Nothing was sent by that try: the next retry is where it was before, a retry with no outcome kept.
        lookup = { null }
        assertTrue(assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true)) }.looked)
        assertEquals("sent1", once.send("a", request.copy(retry = true, anyway = true)))
        assertEquals(1, sends.size)
    }

    @Test
    fun `a send that can't start soon after it was asked for isn't started, so it can't go after the app gave up`() {
        var now = 0L
        // The lookup is slow (Gmail backing off): by its end the app's wait is mostly gone.
        val once = OnceOutbox(inner(), find = { _, _, _ -> now += 20_000; Look() }, clock = { now })
        assertEquals(SendTooSlowException::class, assertFailsWith<SendUncertainException> { once.send("a", request.copy(retry = true, anyway = true)) }.cause!!::class)
        assertEquals(0, sends.size)
        // This try surely didn't go: the next may.
        assertEquals("sent1", OnceOutbox(inner(), find = { _, _, _ -> Look() }, clock = { now }).send("a", request.copy(retry = true, anyway = true)))
        assertEquals(1, sends.size)
    }

    @Test
    fun `a retry that waited out a first send that failed doesn't start late`() {
        val gate = CountDownLatch(1)
        val now = java.util.concurrent.atomic.AtomicLong()
        val once = OnceOutbox(inner(SendTooSlowException(), gate = gate), find = { _, _, _ -> Look() }, clock = { now.get() })
        val pool = Executors.newSingleThreadExecutor()
        val first = pool.submit<String> { once.send("a", request) }
        while (sends.isEmpty()) Thread.sleep(5)
        val retry = Executors.newSingleThreadExecutor().submit<String> { once.send("a", request.copy(retry = true)) }
        Thread.sleep(100)
        now.addAndGet(40_000)
        gate.countDown()
        assertFailsWith<java.util.concurrent.ExecutionException> { first.get(5, TimeUnit.SECONDS) }
        val e = assertFailsWith<java.util.concurrent.ExecutionException> { retry.get(5, TimeUnit.SECONDS) }
        assertEquals(SendTooSlowException::class, e.cause!!::class)
        assertEquals(1, sends.size)
        pool.shutdown()
    }

    @Test
    fun `messages are told apart by their send id, and are forgotten after 30 days`() {
        var now = 0L
        val once = OnceOutbox(inner("s1", "s2", "s3"), find = { _, _, _ -> Look() }, clock = { now }, outcomes = OnceOutbox.Outcomes(clock = { now }))
        assertEquals("s1", once.send("a", request))
        assertEquals("s2", once.send("a", request.copy(sendId = "7c1d2e3f-0a9b-4c8d")))
        now += Duration.ofDays(30).toMillis() + 1
        assertEquals("s3", once.send("a", request))
    }

    @Test
    fun `one that may have gone from one account isn't sent from another until the person says so, nor one that went`() {
        val once = OnceOutbox(inner(SendUncertainException("lost")), find = { _, _, _ -> Look() })
        assertFailsWith<SendUncertainException> { once.send("gmail:a@example.org", request) }
        // Edited, with another From.
        val asked = assertFailsWith<SendUncertainException> { once.send("gmail:b@example.org", request.copy(retry = true)) }
        assertTrue(asked.looked)
        assertEquals("The connection was lost, or Mail stopped, as it was being sent. It may have gone from a@example.org: look in that account's Sent", asked.message)
        assertEquals(1, sends.size)
        assertEquals("sent1", once.send("gmail:b@example.org", request.copy(retry = true, anyway = true)))
        assertEquals(Delivered("sent1", already = true, edited = true), once.deliver("gmail:a@example.org", request.copy(retry = true)))
        assertEquals(2, sends.size)
    }

    @Test
    fun `one turned down from one account is sent from another with nothing asked`() {
        val once = OnceOutbox(inner(NotSentException("no")), find = { _, _, _ -> error("not needed") })
        assertFailsWith<NotSentException> { once.send("gmail:a@example.org", request) }
        assertEquals("sent1", once.send("gmail:b@example.org", request.copy(retry = true)))
    }

    @Test
    fun `a changed Bcc is a change, and the same Bcc isn't, and no Bcc hashes as before Mail sent one (#254)`() {
        val withBcc = request.copy(bcc = "boss@example.com")
        assertTrue(withBcc.digest("a") != request.digest("a"))
        // Nor is one from an alias the one from the account (#275), and the same as its Bcc is not.
        assertTrue(request.copy(fromAddress = "x@example.com").digest("a") !in setOf(request.digest("a"), request.copy(bcc = "x@example.com").digest("a")))
        assertEquals(withBcc.digest("a"), withBcc.copy(bcc = " boss@example.com ").digest("a"))
        assertTrue(withBcc.digest("a") != withBcc.copy(bcc = "ana@example.com").digest("a"))
        assertEquals(request.digest("a"), request.copy(bcc = "  ").digest("a"))
        assertEquals(org.liberationdata.mail.store.SendNode.digestOf(request.sendId!!, "a", request.to, "", request.subject, request.html), request.digest("a"))
        // Not a file of the same words: a Bcc is a part of its own.
        assertTrue(withBcc.digest("a") != request.copy(attachments = listOf("boss@example.com")).digest("a"))
        val once = OnceOutbox(inner(), find = { _, _, _ -> Look() })
        once.send("a", withBcc)
        assertEquals(Delivered("sent1", already = true), once.deliver("a", withBcc.copy(retry = true)))
        assertEquals(Delivered("sent1", already = true, edited = true), once.deliver("a", request.copy(retry = true)))
        assertEquals(1, sends.size)
    }

    @Test
    fun `it says whether the message was changed since the try that went`() {
        val changes = listOf(request.copy(to = "kai@example.org"), request.copy(cc = "kai@example.org"), request.copy(subject = "Hi again"), request.copy(html = "<p>Hello!</p>"), request.copy(bcc = "kai@example.org"))
        val once = OnceOutbox(inner(), find = { _, _, _ -> Look() })
        once.send("a", request)
        for (changed in changes) assertEquals(Delivered("sent1", already = true, edited = true), once.deliver("a", changed), changed.toString())
        assertEquals(Delivered("sent1", already = true, edited = true), once.deliver("b", request))
        assertEquals(Delivered("sent1", already = true), once.deliver("a", request.copy(to = " tess@example.org ", retry = true)))
        // Found by looking, after its answer was lost.
        var found: String? = null
        val lost = OnceOutbox(inner(SendUncertainException("lost"), SendUncertainException("lost")), find = { _, _, _ -> Look(found) })
        assertFailsWith<SendUncertainException> { lost.send("a", request) }
        // Two versions may each have gone: whichever is found, the other's words may not have.
        assertFailsWith<SendUncertainException> { lost.send("a", changes[3].copy(anyway = true)) }
        found = "gm1"
        repeat(2) { assertEquals(Delivered("gm1", already = true, edited = true), lost.deliver("a", changes[3])) }
        assertEquals(3, sends.size)
    }

    @Test
    fun `asked for from another account, or changed, while it is still being sent, it isn't sent beside that, nor said to have gone as it is now`() {
        for ((account, changed) in listOf("b" to request, "a" to request.copy(html = "<p>Changed</p>"))) {
            sends.clear()
            val gate = CountDownLatch(1)
            val outcomes = OnceOutbox.Outcomes()
            fun once() = OnceOutbox(inner(gate = gate), find = { _, _, _ -> Look() }, outcomes = outcomes)
            val pool = Executors.newFixedThreadPool(2)
            val first = pool.submit<Delivered> { once().deliver("a", request) }
            while (sends.isEmpty()) Thread.sleep(5)
            val second = pool.submit<Delivered> { once().deliver(account, changed.copy(retry = true)) }
            Thread.sleep(100)
            gate.countDown()
            assertEquals(Delivered("sent1"), first.get(5, TimeUnit.SECONDS))
            assertEquals(Delivered("sent1", already = true, edited = true), second.get(5, TimeUnit.SECONDS))
            assertEquals(1, sends.size)
            pool.shutdown()
        }
    }

    @Test
    fun `a request with no send id isn't guarded`() {
        val once = OnceOutbox(inner("s1", "s2"), find = { _, _, _ -> Look() })
        assertEquals("s1", once.send("a", request.copy(sendId = null)))
        assertEquals("s2", once.send("a", request.copy(sendId = null)))
    }
}
