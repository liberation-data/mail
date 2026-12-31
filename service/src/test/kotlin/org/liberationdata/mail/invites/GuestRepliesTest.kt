package org.liberationdata.mail.invites

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.MessageContent
import org.liberationdata.mail.gmail.MimeAttachment
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.OrganisedEventNode
import org.liberationdata.mail.sync.ContentFetcher
import org.liberationdata.mail.sync.ContentSource
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Guests' replies to an event organised here, counted as they arrive (#244), not only when a banner asks. */
class GuestRepliesTest {
    private val dir = Files.createTempDirectory("guest-replies-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val files = ContentFiles(dir.resolve("data"))
    private val json = jacksonObjectMapper()
    private val closing = mutableListOf<AutoCloseable>()

    @AfterTest
    fun stop() {
        closing.reversed().forEach { runCatching { it.close() } }
        store.close()
    }

    private val uid = "planning-1@example.org"
    /** 2026-01-01: more than three months ago, so no file is fetched ahead for its own sake. */
    private val sentAt = 1_767_225_600_000L

    private fun account(provider: String = "gmail"): String {
        val acct = Ids.account("ada.lovelace@example.org", provider)
        store.saveAccount(AccountNode(id = acct, provider = provider, email = "ada.lovelace@example.org"))
        return acct
    }

    private fun event(acct: String, guests: String = json.writeValueAsString(listOf(Guest("sushila.rao@example.com", "Sushila Rao"), Guest("bo@example.net", null)))) =
        OrganisedEventNode(OrganisedEventNode.idOf(acct, uid), acct, uid, 0, "", guests, "send-1", sentAt).also(store::saveOrganisedEvent)

    private fun guests(acct: String) = Organised(store, { null }).guests(store.organisedEvent(OrganisedEventNode.idOf(acct, uid))!!)
    private fun answers(acct: String) = guests(acct).map { it.answer }

    private fun attendee(email: String, partstat: String, extra: String = "") = "ATTENDEE;PARTSTAT=$partstat$extra;CN=Someone:mailto:$email"

    /** A METHOD:REPLY for [uid], with [attendees] (whole ATTENDEE lines). */
    private fun reply(vararg attendees: String, method: String = "REPLY", of: String = uid) = ICalendar.write(
        listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Example//Calendar//EN", "METHOD:$method", "BEGIN:VEVENT", "UID:$of", "SEQUENCE:0",
            "DTSTAMP:20260102T100000Z", "DTSTART:20260110T210000Z", "DTEND:20260110T220000Z", "ORGANIZER:mailto:ada.lovelace@example.org") +
            attendees.toList() + listOf("SUMMARY:Planning", "END:VEVENT", "END:VCALENDAR"),
    )

    /** A message the sync listed, its body not fetched yet. */
    private fun listed(acct: String, id: String, at: Long, from: String): String {
        val m = GmailMessage(id, "t-$id", listOf("INBOX"), "", at, 100, "multipart/mixed", mapOf("from" to from, "to" to "ada.lovelace@example.org", "subject" to "Accepted: Planning"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, m)))
        return Ids.message(acct, id)
    }

    /** A message stored with its calendar part, on disk or not, as an older Mail left it ([tell] false: no one told). */
    private fun stored(acct: String, id: String, at: Long, from: String, calendar: String, onDisk: Boolean = true, tell: Boolean = false): String {
        val mid = listed(acct, id, at, from)
        store.saveContent(listOf(MailStore.Content(mid, Ids.thread(acct, "t-$id"), null, listOf(
            AttachmentNode("$mid:a:0", mid, acct, Ids.thread(acct, "t-$id"), at, "0", "att-$id", "invite.ics", "text/calendar", calendar.length.toLong(), inline = false, listed = true,
                localPath = if (onDisk) files.saveFile("$mid:a:0", calendar.toByteArray()) else null),
        ))), tell = tell)
        return mid
    }

    private fun onDisk(a: AttachmentNode) = a.localPath?.let(files::file)

    private fun waitFor(what: () -> Boolean) {
        val until = System.currentTimeMillis() + 20_000
        while (!what()) {
            check(System.currentTimeMillis() < until) { "it never came" }
            Thread.sleep(5)
        }
    }

    private fun unread(acct: String) = store.repliesUnread(acct, 0, 10_000)

    @Test
    fun `a reply is counted as its body is stored, from Gmail, IMAP and Microsoft alike, its file fetched in the background's turn`() {
        for (provider in Ids.PROVIDERS.sorted()) {
            val acct = account(provider)
            event(acct)
            val mid = listed(acct, "r1", sentAt + 60_000, "Sushila Rao <sushila.rao@example.com>")
            val asked = Collections.synchronizedList(mutableListOf<Boolean>())
            // As each provider's content source gives it: a calendar part to fetch on its own, not in the message.
            val source = object : ContentSource {
                override fun fetch(m: MessageNode, urgent: () -> Boolean) =
                    MessageContent("Sushila accepted.", null, listOf(MimeAttachment("2", "invite.ics", "text/calendar", 400, "att-1", null, null, false)))
                override fun download(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray {
                    asked += urgent()
                    return reply(attendee("sushila.rao@example.com", "ACCEPTED")).toByteArray()
                }
            }
            ContentFetcher(source, store, files, null, concurrency = 1, log = {}).use { fetcher ->
                GuestReplies(store, Organised(store, { null }), open = { a -> onDisk(a) ?: fetcher.fileNow(a.id, urgent = false)?.second }, log = {}).use {
                    // No banner asks: the body stored is enough.
                    fetcher.runOnce(acct)
                    waitFor { answers(acct) == listOf("accepted", null) }
                    assertEquals(mid, guests(acct)[0].message, provider)
                    assertEquals(listOf(false), asked.toList(), "$provider: fetched behind anyone waiting, once")
                    waitFor { unread(acct).isEmpty() }
                }
            }
        }
    }

    @Test
    fun `a late reply counts however many calendar parts came after it, read once in batches, and a pass stopped goes on where it was`() {
        val acct = account()
        event(acct)
        // An older Mail's store: the reply, then more invitations than one look used to read (200), none read for replies.
        stored(acct, "r1", sentAt + 60_000, "Sushila Rao <sushila.rao@example.com>", reply(attendee("sushila.rao@example.com", "DECLINED")))
        for (i in 1..260) stored(acct, "other-$i", sentAt + 120_000 + i * 1000L, "someone@example.com", reply(attendee("ada.lovelace@example.org", "NEEDS-ACTION"), method = "REQUEST", of = "other-$i@example.com"))
        val organised = Organised(store, { null }, onDisk = ::onDisk)
        // A banner asks: one batch at most, the newest, and not the reply yet.
        organised.current(store.organisedEvent(OrganisedEventNode.idOf(acct, uid))!!)
        assertEquals(261 - Organised.BATCH, unread(acct).size)
        // Stopped before it began, and part way: what it read is marked, and the next goes on from there.
        assertEquals(0, organised.countReplies(acct, ::onDisk, stop = { true }))
        assertEquals(261 - Organised.BATCH, unread(acct).size)
        assertEquals(100, organised.countReplies(acct, ::onDisk, most = 100))
        assertEquals(261 - Organised.BATCH - 100, unread(acct).size)
        assertEquals(listOf(null, null), answers(acct))
        assertEquals(261 - Organised.BATCH - 100, organised.countReplies(acct, ::onDisk))
        assertEquals(listOf("declined", null), answers(acct))
        assertTrue(unread(acct).isEmpty())
        // Run again (the next start): nothing left to read.
        assertEquals(0, organised.countReplies(acct, ::onDisk))
    }

    @Test
    fun `the pass at start counts the replies an older Mail kept, and none before the first event organised`() {
        val acct = account()
        stored(acct, "before", sentAt - 3_600_000, "bo@example.net", reply(attendee("bo@example.net", "ACCEPTED")))
        // Without an event organised here, nothing is read at all.
        assertEquals(0, Organised(store, { null }).countReplies(acct, ::onDisk))
        event(acct)
        stored(acct, "r1", sentAt + 60_000, "bo@example.net", reply(attendee("bo@example.net", "TENTATIVE")))
        GuestReplies(store, Organised(store, { null }), open = ::onDisk, log = {}).also(closing::add).soon(acct)
        waitFor { answers(acct) == listOf(null, "tentative") }
        // The one from before the event isn't read, nor marked.
        waitFor { unread(acct).map { it.messageId } == listOf(Ids.message(acct, "before")) }
    }

    @Test
    fun `older stores - guests kept without the newer fields read as before`() {
        val acct = account()
        event(acct, guests = """[{"email":"sushila.rao@example.com","name":"Sushila Rao","answer":"accepted","at":1767225660000,"message":"m1"},{"email":"bo@example.net","name":null,"answer":null}]""")
        assertEquals(listOf(Guest("sushila.rao@example.com", "Sushila Rao", "accepted", 1767225660000, "m1"), Guest("bo@example.net", null)), guests(acct))
        stored(acct, "r1", sentAt + 60_000, "bo@example.net", reply(attendee("bo@example.net", "DECLINED")))
        Organised(store, { null }).countReplies(acct, ::onDisk)
        assertEquals(listOf("accepted", "declined"), answers(acct))
    }

    @Test
    fun `a guest whose domain has letters outside ASCII is known by it as DNS has it, and the other way round (#603)`() {
        val both = listOf("info@exämple.org", "info@xn--exmple-cua.org")
        for ((i, invited) in both.withIndex()) {
            val acct = account(listOf("gmail", "imap")[i])
            event(acct, json.writeValueAsString(listOf(Guest(invited, null), Guest("bo@example.net", null))))
            val answers = both[1 - i]
            stored(acct, "r1", sentAt + 60_000, answers, reply(attendee(answers, "ACCEPTED")))
            Organised(store, { null }).countReplies(acct, ::onDisk)
            assertEquals(listOf("accepted", null), answers(acct), invited)
            assertEquals(invited, guests(acct).first().email, "as invited")
        }
    }

    @Test
    fun `an answer counted in the background tells the window which event, so a banner already shown learns of it`() {
        val acct = account()
        event(acct)
        val told = Collections.synchronizedList(mutableListOf<Pair<Changes.Kind, Set<String>>>())
        closing += store.changes.listen { kind, ids -> if (kind == Changes.Kind.ANSWERS) told += kind to ids }
        val organised = Organised(store, { null })
        stored(acct, "r1", sentAt + 60_000, "bo@example.net", reply(attendee("bo@example.net", "ACCEPTED")))
        organised.countReplies(acct, ::onDisk)
        assertEquals(listOf(Changes.Kind.ANSWERS to setOf(OrganisedEventNode.idOf(acct, uid))), told.toList())
        // A reply that changes nothing (from someone not invited): no word.
        stored(acct, "r2", sentAt + 60_000, "someone@example.com", reply(attendee("someone@example.com", "ACCEPTED")))
        organised.countReplies(acct, ::onDisk)
        assertEquals(1, told.size)
    }

    @Test
    fun `a reply whose file can't be had now is left unread, tried again later, and counted once it comes`() {
        val acct = account()
        event(acct)
        val mid = stored(acct, "r1", sentAt + 60_000, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "ACCEPTED")), onDisk = false)
        val organised = Organised(store, { null })
        val failed = mutableListOf<String>()
        assertEquals(1, organised.countReplies(acct, open = { null }, failed = { failed += it }))
        assertEquals(listOf(mid), failed)
        assertEquals(1, unread(acct).size)
        // Waiting: not tried in this pass.
        assertEquals(0, organised.countReplies(acct, open = { error("not tried") }, wait = { it == mid }))
        // A part its provider won't give is nothing to read, ever: marked, not tried again and again.
        store.markFileFailed("$mid:a:0")
        assertEquals(1, organised.countReplies(acct, open = { null }))
        assertTrue(unread(acct).isEmpty())
        assertEquals(listOf(null, null), answers(acct))

        // One that does come later is counted.
        val late = stored(acct, "r2", sentAt + 120_000, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "TENTATIVE")), onDisk = false)
        val retryAfter = 50L
        var fetched = false
        GuestReplies(store, organised, open = { a -> if (!fetched) { fetched = true; null } else files.file(files.saveFile(a.id, reply(attendee("sushila.rao@example.com", "TENTATIVE")).toByteArray())) }, retryMillis = retryAfter, log = {})
            .also(closing::add).soon(acct)
        waitFor { answers(acct) == listOf("tentative", null) }
        assertEquals(late, guests(acct)[0].message)
    }

    @Test
    fun `a file that never comes is tried again less and less often, never given up`() {
        val acct = account()
        event(acct)
        stored(acct, "r1", sentAt + 60_000, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "ACCEPTED")), onDisk = false)
        // Waits go by this clock, moved on here only between passes; the passes come by themselves (no one asks again
        // here), by the real one. So a slow machine only makes it slower, never tried a different number of times.
        val r = 10L
        val now = AtomicLong(0)
        val tries = Collections.synchronizedList(mutableListOf<Long>())
        val triedIn = AtomicInteger()
        lateinit var replies: GuestReplies
        replies = GuestReplies(store, Organised(store, { null }), open = { triedIn.set(replies.passes); tries += now.get(); null },
            retryMillis = r, clock = now::get, log = {}).also(closing::add)
        replies.soon(acct)
        /** The pass that tried last (noted before its try is) is over, its wait written down, so the clock may move. */
        fun settled(n: Int) { waitFor { tries.size == n }; waitFor { replies.passes > triedIn.get() } }
        settled(1)
        // Twice as long each time (r, 2r, 4r, 8r, 16r), then no longer than the longest, and on and on.
        val waits = listOf(1L, 2, 4, 8, 16, 16, 16, 16).map { it * r }
        for ((i, wait) in waits.withIndex()) {
            val due = tries.last() + wait
            // Not a moment before its wait is up: a whole pass begun after the clock moved passes it over.
            now.set(due - 1)
            val p = replies.passes
            waitFor { replies.passes >= p + 2 }
            assertEquals(i + 1, tries.size, "tried before its wait of $wait was up")
            now.set(due)
            settled(i + 2)
        }
        assertEquals(waits.runningFold(0L, Long::plus), tries.toList())
        assertEquals(1, unread(acct).size)
    }

    @Test
    fun `one passed over while it waits gets a pass of its own when its wait is up, though nothing else asks`() {
        val acct = account()
        event(acct)
        stored(acct, "r1", sentAt + 60_000, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "ACCEPTED")), onDisk = false)
        // The wait goes by this clock; the passes asked again by the real one.
        var now = 0L
        val tries = Collections.synchronizedList(mutableListOf<Long>())
        GuestReplies(store, Organised(store, { null }), open = { a -> tries += now; if (now == 0L) null else files.file(files.saveFile(a.id, reply(attendee("sushila.rao@example.com", "ACCEPTED")).toByteArray())) },
            retryMillis = 40, clock = { now }, log = {}).also(closing::add).soon(acct)
        waitFor { tries.size == 1 }
        // Its retry comes while it still waits (another's, sooner, would do the same), and passes it over.
        Thread.sleep(300)
        assertEquals(1, tries.size)
        now = 1_000
        waitFor { answers(acct) == listOf("accepted", null) }
    }

    @Test
    fun `a pass whose files keep failing (no connection, the provider down) stops after a few, not one try for every part`() {
        val acct = account()
        event(acct)
        for (i in 1..12) stored(acct, "r$i", sentAt + 60_000 + i * 1000L, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "ACCEPTED")), onDisk = false)
        val tries = Collections.synchronizedList(mutableListOf<String>())
        GuestReplies(store, Organised(store, { null }), open = { a -> tries += a.id; null }, log = {}).also(closing::add).soon(acct)
        waitFor { tries.size >= GuestReplies.DOWN }
        Thread.sleep(300)
        assertEquals(GuestReplies.DOWN, tries.size)
        assertEquals(12, unread(acct).size)
    }

    @Test
    fun `a file that can't be had, step by step - its wait doubles to the most, a new reply is read meanwhile, it is read once it comes, then forgotten`() {
        val acct = account()
        event(acct)
        // Waits go by this clock; the retry passes, by the real one, are a minute off, so only those asked here come.
        val r = 60_000L
        val now = AtomicLong(0)
        val gives = AtomicBoolean(false)
        val r1 = stored(acct, "r1", sentAt + 60_000, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "ACCEPTED")), onDisk = false)
        val tries = Collections.synchronizedList(mutableListOf<String>())
        val triedIn = AtomicInteger()
        lateinit var replies: GuestReplies
        replies = GuestReplies(store, Organised(store, { null }), open = { a ->
            // Before the try is seen: whoever sees it reads this one's pass, not the last's.
            triedIn.set(replies.passes)
            tries += a.messageId
            onDisk(a) ?: if (gives.get()) files.file(files.saveFile(a.id, reply(attendee("sushila.rao@example.com", "ACCEPTED")).toByteArray())) else null
        }, retryMillis = r, clock = now::get, log = {}).also(closing::add)
        fun pass(at: Long, tried: Boolean) {
            now.set(at)
            val before = tries.size
            replies.soon(acct)
            // Tried: its pass over, its wait written down by this clock, before the next moves it.
            if (tried) { waitFor { tries.size == before + 1 }; waitFor { replies.passes > triedIn.get() } }
            else { Thread.sleep(150); assertEquals(before, tries.size, "tried at ${at / r}r") }
        }
        // Fails: 1r, then 2r, 4r, 8r and 16r, each passed over until it is due.
        pass(0, tried = true)
        var due = 0L
        for (wait in listOf(1L, 2, 4, 8, 16)) {
            due += wait * r
            pass(due - 1, tried = false)
            pass(due, tried = true)
        }
        // Then no longer than the longest: 16r, not 32r.
        due += 16 * r
        pass(due - 1, tried = false)
        pass(due, tried = true)
        assertEquals(1, replies.waiting)
        // A new reply while it waits is read at once, as its body is stored; the one waiting isn't tried for it.
        now.set(due + r)
        val r2 = stored(acct, "r2", sentAt + 120_000, "bo@example.net", reply(attendee("bo@example.net", "TENTATIVE")), tell = true)
        waitFor { answers(acct) == listOf(null, "tentative") }
        assertEquals(listOf(r2), tries.drop(tries.lastIndexOf(r1) + 1))
        // Its file comes: read when its wait is up.
        due += 16 * r
        gives.set(true)
        pass(due, tried = true)
        waitFor { answers(acct) == listOf("accepted", "tentative") }
        assertTrue(unread(acct).isEmpty())
        // Remembered a longest wait more, then forgotten.
        pass(due + 16 * r - 1, tried = false)
        assertEquals(1, replies.waiting)
        now.set(due + 16 * r)
        replies.soon(acct)
        waitFor { replies.waiting == 0 }
    }

    @Test
    fun `a pass ended by failures in a row - the rest are tried in the next, and one it passed over, due sooner, has its own pass then`() {
        val acct = account()
        event(acct)
        val r = 60_000L
        val now = AtomicLong(0)
        val tries = Collections.synchronizedList(mutableListOf<String>())
        // Only the newest at first: it fails and waits r.
        val newest = stored(acct, "a", sentAt + 600_000, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "ACCEPTED")), onDisk = false)
        val replies = GuestReplies(store, Organised(store, { null }), open = { a -> tries += a.messageId; null }, retryMillis = r, clock = now::get, log = {}).also(closing::add)
        replies.soon(acct)
        waitFor { tries.size == 1 }
        // Older ones turn up unread (as at start, from an older Mail), a little before the newest is due: it's passed over,
        // four fail, the pass ends.
        val older = (1..8).map { i -> stored(acct, "o$i", sentAt + 60_000 + i * 1000L, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "ACCEPTED")), onDisk = false) }.reversed()
        now.set(r - 50)
        replies.soon(acct)
        waitFor { tries.size == 1 + GuestReplies.DOWN }
        assertEquals(older.take(GuestReplies.DOWN), tries.drop(1))
        // Its wait is up: a pass comes for it then, not a whole retry later, and goes on with those not tried yet (its own
        // failure the first of the next four in a row).
        now.set(r)
        waitFor { tries.size == 1 + 2 * GuestReplies.DOWN }
        assertEquals(listOf(newest) + older.drop(GuestReplies.DOWN).take(GuestReplies.DOWN - 1), tries.drop(1 + GuestReplies.DOWN))
    }

    @Test
    fun `a delegate isn't counted - a guest passing it on, or the one they passed it to answering - and who it went to is kept`() {
        val acct = account()
        event(acct)
        val organised = Organised(store, { null }, onDisk = ::onDisk)
        fun banner(mid: String) = organised.reply(store.messages(listOf(mid)).single(), store.attachmentsOf(listOf(mid))[mid].orEmpty())?.second
        // Sushila passes it on: no answer of hers, and who to.
        val passed = stored(acct, "r1", sentAt + 60_000, "sushila.rao@example.com",
            reply(attendee("sushila.rao@example.com", "DELEGATED", ";DELEGATED-TO=\"mailto:kai@example.com\""), "ATTENDEE;PARTSTAT=NEEDS-ACTION;CN=Kai Lee;DELEGATED-FROM=\"mailto:sushila.rao@example.com\":mailto:kai@example.com"))
        organised.countReplies(acct, ::onDisk)
        assertEquals(listOf(null, null), answers(acct))
        assertEquals(Party("kai@example.com", "Kai Lee"), guests(acct)[0].delegate)
        assertEquals(ReplyJson("sushila.rao@example.com", "Someone", null, passedTo = PartyJson("kai@example.com", "Kai Lee")), banner(passed))
        // Kai accepts for her: shown as Kai's, counted for no one.
        val forHer = stored(acct, "r2", sentAt + 120_000, "Kai Lee <kai@example.com>",
            reply("ATTENDEE;PARTSTAT=ACCEPTED;CN=Kai Lee;DELEGATED-FROM=\"mailto:sushila.rao@example.com\":mailto:kai@example.com"))
        organised.countReplies(acct, ::onDisk)
        assertEquals(listOf(null, null), answers(acct))
        assertEquals(ReplyJson("kai@example.com", "Kai Lee", "accepted", answeredFor = PartyJson("sushila.rao@example.com", "Sushila Rao")), banner(forHer))
        // The From rule still: Kai's line From someone else says nothing, and nor does a delegate of no guest's.
        val forged = stored(acct, "r3", sentAt + 180_000, "mallory@example.com",
            reply("ATTENDEE;PARTSTAT=ACCEPTED;DELEGATED-FROM=\"mailto:bo@example.net\":mailto:kai@example.com"))
        val stranger = stored(acct, "r4", sentAt + 240_000, "kai@example.com",
            reply("ATTENDEE;PARTSTAT=ACCEPTED;DELEGATED-FROM=\"mailto:mallory@example.com\":mailto:kai@example.com"))
        organised.countReplies(acct, ::onDisk)
        assertNull(banner(forged))
        assertNull(banner(stranger))
        assertNull(guests(acct)[1].delegate)
        // Her own answer after: it counts, and who it was passed to stays known.
        stored(acct, "r5", sentAt + 300_000, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "ACCEPTED")))
        organised.countReplies(acct, ::onDisk)
        assertEquals(listOf("accepted", null), answers(acct))
        assertEquals("kai@example.com", guests(acct)[0].delegate?.email)
    }

    @Test
    fun `an answer Zoho Calendar sends for a guest, from its own address, counts for the one it names (#804)`() {
        val acct = account()
        event(acct)
        val organised = Organised(store, { null }, onDisk = ::onDisk)
        fun banner(mid: String) = organised.reply(store.messages(listOf(mid)).single(), store.attachmentsOf(listOf(mid))[mid].orEmpty())?.second
        val organiser = "ATTENDEE;PARTSTAT=ACCEPTED:mailto:ada.lovelace@example.org"
        // Named by the guest as invited, not by the service, where the reply gives no name.
        val hers = stored(acct, "z1", sentAt + 60_000, "Zoho Calendar <noreply@zohocalendar.com>", reply("ATTENDEE;PARTSTAT=ACCEPTED:mailto:sushila.rao@example.com", organiser, attendee("bo@example.net", "NEEDS-ACTION")))
        organised.countReplies(acct, ::onDisk)
        assertEquals(listOf("accepted", null), answers(acct))
        assertEquals(ReplyJson("sushila.rao@example.com", "Sushila Rao", "accepted"), banner(hers))
        // By region, an address under it.
        stored(acct, "z2", sentAt + 120_000, "noreply@eu-sender.zohocalendar.com", reply(attendee("bo@example.net", "DECLINED")))
        organised.countReplies(acct, ::onDisk)
        assertEquals(listOf("accepted", "declined"), answers(acct))
        // Two that answer: whose it is can't be told. Nor from another at Zoho's domain, one that only ends like it, or another guest.
        val none = listOf(
            stored(acct, "z3", sentAt + 180_000, "noreply@zohocalendar.com", reply(attendee("sushila.rao@example.com", "DECLINED"), attendee("bo@example.net", "ACCEPTED"))),
            stored(acct, "z4", sentAt + 240_000, "someone@zohocalendar.com", reply(attendee("bo@example.net", "ACCEPTED"))),
            stored(acct, "z5", sentAt + 300_000, "noreply@notzohocalendar.com", reply(attendee("bo@example.net", "ACCEPTED"))),
            stored(acct, "z6", sentAt + 360_000, "sushila.rao@example.com", reply(attendee("bo@example.net", "ACCEPTED"))),
            // Nor for someone who isn't invited.
            stored(acct, "z7", sentAt + 420_000, "noreply@zohocalendar.com", reply(attendee("kai@example.com", "ACCEPTED"))),
            // Nor where each of its answers is another guest's.
            stored(acct, "z8", sentAt + 480_000, "noreply@zohocalendar.com", reply(attendee("sushila.rao@example.com", "DECLINED")).replace("END:VCALENDAR",
                "BEGIN:VEVENT\r\nUID:$uid\r\nRECURRENCE-ID:20260117T210000Z\r\n${attendee("bo@example.net", "ACCEPTED")}\r\nEND:VEVENT\r\nEND:VCALENDAR")),
        )
        organised.countReplies(acct, ::onDisk)
        assertEquals(listOf("accepted", "declined"), answers(acct))
        for (m in none) assertNull(banner(m), m)
        // Passed on: as in a reply of the guest's own, the one it went to not having answered.
        stored(acct, "z9", sentAt + 540_000, "NoReply@ZohoCalendar.com", reply(attendee("bo@example.net", "DELEGATED", ";DELEGATED-TO=\"mailto:kai@example.com\""), attendee("kai@example.com", "NEEDS-ACTION")))
        organised.countReplies(acct, ::onDisk)
        assertEquals(listOf("accepted", "declined"), answers(acct))
        assertEquals("kai@example.com", guests(acct)[1].delegate?.email)
    }

    /** A file fetch that doesn't heed the interrupt (a blocking socket read): it goes on until [release] opens. */
    private fun deaf(release: java.util.concurrent.CountDownLatch, opened: java.util.concurrent.CountDownLatch): (AttachmentNode) -> java.nio.file.Path? = {
        opened.countDown()
        while (true) {
            try {
                release.await()
                break
            } catch (_: InterruptedException) {
            }
        }
        null
    }

    @Test
    fun `closing waits for a pass under way, so nothing reads the store after it (#310)`() {
        val acct = account()
        event(acct)
        stored(acct, "r1", sentAt + 60_000, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "ACCEPTED")), onDisk = false)
        val release = java.util.concurrent.CountDownLatch(1)
        val opened = java.util.concurrent.CountDownLatch(1)
        val replies = GuestReplies(store, Organised(store, { null }), open = deaf(release, opened), log = {})
        replies.soon(acct)
        assertTrue(opened.await(10, java.util.concurrent.TimeUnit.SECONDS))
        Thread { Thread.sleep(500); release.countDown() }.start()
        replies.close()
        assertEquals(1, replies.passes)
    }

    @Test
    fun `closing waits for a pass that won't end only so long, and says so (#310)`() {
        val acct = account()
        event(acct)
        stored(acct, "r1", sentAt + 60_000, "sushila.rao@example.com", reply(attendee("sushila.rao@example.com", "ACCEPTED")), onDisk = false)
        val release = java.util.concurrent.CountDownLatch(1)
        val opened = java.util.concurrent.CountDownLatch(1)
        val logged = Collections.synchronizedList(mutableListOf<String>())
        val replies = GuestReplies(store, Organised(store, { null }), open = deaf(release, opened), log = { logged += it }, closingMillis = 300)
        try {
            replies.soon(acct)
            assertTrue(opened.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val began = System.nanoTime()
            replies.close()
            assertTrue(System.nanoTime() - began < 5_000_000_000L)
            assertEquals(0, replies.passes)
            assertEquals(listOf("Guests' replies: a pass still under way after 0.3 s, not waited for"), logged.toList())
        } finally {
            release.countDown()
            waitFor { replies.passes == 1 }
        }
    }
}
