package org.liberationdata.mail.drafts

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.sync.deleteMessages
import java.io.IOException
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Drafts and their copies (#43) under anything at any time: two accounts, and whatever a person, another device, the
 * sync and the network may do, in random order (fixed seeds), between the uploaders' calls and in the middle of them.
 * At every step nothing of another app's is replaced or removed, and no draft goes without the person or evidence from
 * the server; once it is quiet, each draft has one copy with its text, and every other draft on the server is listed. One account's server replaces a copy in place, as Gmail's;
 * the other's has the new version beside the older one until that is removed, as IMAP's (#388).
 */
class DraftSequencesTest {
    private val dir = Files.createTempDirectory("draft-sequences-test")
    private val store = MailStore(dir.resolve("mail.db"))

    /** How often a draft opened from one made elsewhere was said to be as opened as Send was pressed, and not (#347). */
    private var same = 0
    private var stopped = 0

    /** New versions whose answer was lost, found alone, and found beside another and removed (#388). */
    private var lostKept = 0
    private var lostRemoved = 0

    @AfterTest
    fun stop() = store.close()

    @Test
    fun `whatever happens, in any order, no text is lost, nothing of another app's is removed, and nothing is hidden`() {
        var copies = 0
        for (seed in 1..SEEDS) {
            val w = World(seed)
            try {
                repeat(STEPS) { w.step() }
                w.settle()
                w.check()
            } catch (e: Throwable) {
                throw AssertionError("seed $seed: ${e.message}\n${w.told.takeLast(60).joinToString("\n")}", e)
            }
            copies += w.made
            w.accounts.forEach { if (it.signedIn) store.removeAccount(it.id) }
        }
        // Not vacuous.
        assertTrue(copies > SEEDS * 3, "$copies copies made")
        assertTrue(same > 0 && stopped > 0, "$same said to be as opened, $stopped not")
        assertTrue(lostKept > 0 && lostRemoved > 0, "$lostKept lost versions kept, $lostRemoved removed")
    }

    /** A draft on a server: [message] changes with each version, as Gmail's does; [foreign]: it is the server's own, not Mail's to change (another app's, or left by a sign-out). */
    private class Held(var id: String, var message: String, var messageId: String, var text: String, var foreign: Boolean) {
        /** Replaced, the answer lost: its new message isn't known, so it is taken for another app's and kept (ARCHITECTURE). */
        var unsure = false

        /** Which version of Mail's it is, where each is a message beside the last ([DraftServer.versionsApart]). */
        var version: String? = null

        /** What it said before each edit elsewhere. */
        val said = mutableSetOf<String>()
    }

    /** A draft as the person left it. */
    private class Written(val id: String, var account: Account, var rev: Long, var open: Boolean, var live: Boolean = true, var sent: Boolean = false) {
        /** Opened from this one, made elsewhere, in this account, by its message's store id then; and whether another device has changed, sent or deleted it since. */
        var from: Pair<Account, Held>? = null
        var opened: String? = null
        var changedThere = false

        /** Its account was signed out with its window open: a change there keeps it again, once signed in. */
        var away = false

        /** The revision its words were last changed at: an Undo may keep it again as it was. */
        var words = rev

        /** It has a recipient half typed, which its copy leaves out: only a send elsewhere finishes it (#341). */
        val half = id.last().digitToInt() % 2 == 0
    }

    /** [versionsApart]: as IMAP, each version is a message with an id of its own, the older removed after; else as Gmail, replaced in place. */
    private inner class Account(val world: World, val name: String, override val versionsApart: Boolean) : DraftServer {
        val id = Ids.account("$name${world.seed}@example.com")
        val drafts = LinkedHashMap<String, Held>()
        val sentIds = mutableSetOf<String>()
        private val asked = mutableSetOf<String>()
        var signedIn = false

        /** Counts sign-outs: a copy whose making one crossed is the server's own. */
        var epoch = 0
        lateinit var uploader: DraftUploader

        fun signIn() {
            store.saveAccount(AccountNode(id = id, provider = "gmail", email = "$name${world.seed}@example.com"))
            uploader = DraftUploader(id, store, this, log = {}, checkEveryMillis = 60_000, clock = { world.now })
            signedIn = true
        }

        /** A new draft on this server, or a new version of [h]: with an id of its own where versions are apart. */
        fun put(messageId: String, text: String, foreign: Boolean) =
            "r${++world.n}".let { Held(it, if (versionsApart) it else "m${world.n}", messageId, text, foreign) }.also { drafts[it.id] = it }

        /** Another app saved [h] as [text]. */
        fun edited(h: Held, text: String) {
            if (versionsApart) {
                drafts.remove(h.id)
                h.id = "r${world.n}"
                drafts[h.id] = h
            }
            h.message = if (versionsApart) h.id else "m${world.n}"
            h.version = null
            h.text = text
            h.foreign = true
        }

        private fun handle(h: Held) = CopyHandle(h.id, h.message.takeIf { !versionsApart }, h.messageId)

        /** Whether [h] is still as [c] names it. */
        private fun names(c: CopyHandle, h: Held) = versionsApart || h.message == c.message

        private fun <T> call(what: String, elsewhere: Boolean = true, after: Boolean = elsewhere, failsOneIn: Int = 8, effect: () -> T): T {
            world.told += "  $name: $what"
            world.interrupt(elsewhere)
            if (world.failing && world.random.nextInt(failsOneIn) == 0) throw IOException("no answer").also { world.told += "  fails before" }
            val done = effect()
            world.interrupt(after)
            if (world.failing && world.random.nextInt(failsOneIn) == 0) throw IOException("answer lost").also { world.told += "  answer lost" }
            return done
        }

        // Gmail has no conditional update: an edit elsewhere between this and a replacement is the one race left (ARCHITECTURE).
        override fun state(h: CopyHandle) = call("state ${h.id}", after = false) {
            val held = drafts[h.id]
            when {
                held != null && names(h, held) -> CopyState.SAME
                held != null || (versionsApart && drafts.values.any { it.messageId == h.messageId }) -> CopyState.CHANGED
                h.messageId in sentIds -> CopyState.SENT
                else -> CopyState.MISSING
            }
        }

        override fun find(messageId: String) = call("find") { drafts.values.lastOrNull { it.messageId == messageId }?.let(::handle) }

        override fun create(m: CopyMessage, messageId: String) = create(m, messageId, epoch)

        private fun create(m: CopyMessage, messageId: String, begun: Int) = call("create") {
            val held = put(messageId, textOf(m), foreign = epoch != begun)
            world.made++
            world.told += "  made ${held.id}: ${held.text}"
            held
        }.let {
            // Signed out since it was made: listed as the server's.
            if (epoch != begun) it.foreign = true
            handle(it)
        }

        override fun replace(h: CopyHandle, m: CopyMessage): CopyHandle {
            val ours = drafts[h.id]?.let { !it.foreign || taken(it) }
            assertTrue(ours != false, "replaced another's draft ${h.id}")
            val begun = epoch
            if (versionsApart) {
                val next = call("put beside ${h.id}", elsewhere = false, failsOneIn = 4) { put(h.messageId, textOf(m), foreign = epoch != begun).also { it.version = versionOf(m) } }
                call("remove ${h.id}, replaced by ${next.id}", elsewhere = false, failsOneIn = 4) { drafts.remove(h.id)?.let { world.replaced(it, next) } }
                return handle(next)
            }
            return call("replace ${h.id}", elsewhere = false) {
                val held = drafts[h.id] ?: throw IOException("404")
                held.message = "m${++world.n}"
                held.text = textOf(m)
                held.foreign = epoch != begun
                held.unsure = true
                CopyHandle(held.id, held.message, h.messageId)
            }.also { drafts[h.id]?.unsure = false }
        }

        override fun unanswered(h: CopyHandle, version: String): CopyHandle? {
            val begun = epoch
            val (made, alone) = call("look for a lost version of ${h.id}") {
                drafts.values.firstOrNull { it.version == version }?.let { v -> v to (h.messageId !in sentIds && drafts.values.none { it !== v && it.messageId == h.messageId }) }
            } ?: return null
            // Its connection is closed for good.
            if (epoch != begun) throw IOException("signed out")
            if (alone) return handle(made).also { lostKept++ }
            call("remove the lost version ${made.id}") { if (made.version == version) drafts.remove(made.id) }
            lostRemoved++
            return null
        }

        override fun remove(h: CopyHandle) {
            fun held() = if (h.id != null) drafts[h.id]?.takeIf { names(h, it) } else drafts.values.lastOrNull { it.messageId == h.messageId }
            assertTrue(held()?.let { !it.foreign || taken(it) } != false, "removed another's draft ${h.id}")
            call("remove ${h.id}", elsewhere = false) { held()?.let { drafts.remove(it.id) } }
        }

        // Drafts made elsewhere here hold no Bcc; asked as a server is, so it may fail as one.
        override fun bcc(message: MessageNode) = call("bcc ${message.providerId}", elsewhere = false) {
            drafts.values.firstOrNull { it.message == message.providerId }?.let { emptyList<org.liberationdata.mail.gmail.Address>() }
        }

        override fun adopt(message: MessageNode) = call("adopt ${message.providerId}", elsewhere = false) {
            drafts.values.firstOrNull { it.message == message.providerId }?.let { held ->
                asked += held.message
                handle(held)
            }
        }

        /** Opened here from [h] as it is now, and taken as that draft's copy: it is the person's to change or discard. */
        private fun taken(h: Held) = h.message in asked && store.draftCopiesIn(id).any { it.serverId == h.id && (versionsApart || it.serverMessage == h.message) }

        override fun storedAs(h: CopyHandle) = h.message ?: h.id

        /** The sync: what is on the server is stored, unless it is Mail's own copy; what has gone, goes. */
        fun sync() {
            val stored = store.threads(id, Place.DRAFTS, 500, null).flatMap { store.messagesOf(listOf(it.id)) }
            stored.filter { s -> drafts.values.none { it.message == s.providerId } }.let { gone -> if (gone.isNotEmpty()) store.deleteMessages(gone.map { it.id }) { _, _ -> } }
            store.saveFetched(id, drafts.values.filter { h -> stored.none { it.providerId == h.message } }.map {
                Mapping.parse(id, GmailMessage(it.message, "t${it.id}", listOf(Gmail.DRAFT), it.text, 1000, 100, "text/plain", mapOf("from" to "me@example.com", "subject" to it.text, "message-id" to it.messageId)))
            })
        }

        fun listed() = store.threads(id, Place.DRAFTS, 500, null).flatMap { store.messagesOf(listOf(it.id)) }.map { it.providerId }.toSet()
    }

    private inner class World(val seed: Int) {
        val random = Random(seed)
        var now = 1_000_000L
        var n = 0
        var made = 0
        var failing = true
        private var depth = 0
        val told = mutableListOf<String>()
        val written = mutableListOf<Written>()
        val accounts = listOf(Account(this, "a", versionsApart = false), Account(this, "b", versionsApart = true)).onEach { it.signIn() }

        private fun on() = accounts.filter { it.signedIn }
        private fun live() = written.filter { it.live }

        fun step() {
            now += listOf(0L, 5_000L, 20_000L, 70_000L).random(random)
            if (random.nextInt(2) == 0) on().randomOrNull(random)?.let(::round) else act(elsewhere = true)
            noneWent()
            if (random.nextInt(4) == 0) asked()
        }

        /** In the middle of a call: something else happens, sometimes. */
        fun interrupt(elsewhere: Boolean) {
            if (!failing || depth > 0 || random.nextInt(3) != 0) return
            depth++
            try {
                act(elsewhere)
            } finally {
                depth--
            }
        }

        private fun round(a: Account) {
            told += "round ${a.name}"
            a.uploader.round(all = random.nextInt(6) == 0)
        }

        private fun keep(w: Written, adopt: String? = null, undo: Boolean = false) {
            if (!undo || w.rev % 2 == 0L) w.words = w.rev
            told += "keep ${w.id} rev ${w.rev} in ${w.account.name} open=${w.open}"
            store.saveDraftIfNewer(
                DraftNode(id = w.id, rev = w.rev, account = w.account.id, kind = "new", route = "new", to = if (w.half) "tess@example.com, Be" else "", subject = "${w.id} ${w.words}", html = "<p>${w.words}</p>", open = w.open, modifiedAt = now, adopt = adopt),
            )
        }

        private fun act(elsewhere: Boolean) {
            when (random.nextInt(if (elsewhere) 14 else 10)) {
                0, 1 -> on().randomOrNull(random)?.let { a -> keep(Written("s$seed-d${++n}", a, 1, random.nextBoolean()).also { written += it }) }
                2, 3 -> written.filter { it.live || (it.away && it.account.signedIn) }.randomOrNull(random)?.let { w -> w.live = true; w.away = false; w.rev++; w.open = random.nextBoolean(); keep(w) }
                4 -> live().randomOrNull(random)?.let { w -> on().randomOrNull(random)?.let { a -> w.rev++; w.account = a; keep(w) } }
                5 -> live().randomOrNull(random)?.let { w ->
                    w.live = false
                    w.sent = random.nextInt(3) == 0
                    told += "${if (w.sent) "sent" else "discard"} ${w.id}"
                    store.removeDraft(w.id, if (w.sent) DraftTombstoneNode.SENT else DraftTombstoneNode.DISCARDED, w.rev)
                }
                6 -> written.filter { !it.live && !it.sent && it.account.signedIn && store.draftTombstone(it.id) != null }.randomOrNull(random)?.let { w -> w.live = true; w.rev++; w.open = false; keep(w, undo = true) }
                7 -> accounts.random(random).let { a ->
                    if (!a.signedIn) a.signIn().also { told += "sign in ${a.name}" }
                    else if (random.nextInt(3) > 0) {
                        told += "sign out ${a.name}"
                        // Its thread isn't always waited for, nor told in time.
                        if (random.nextBoolean()) a.uploader.close()
                        store.removeAccount(a.id)
                        a.signedIn = false
                        a.epoch++
                        written.filter { it.live && it.account === a }.forEach { it.live = false; it.away = it.open }
                        a.drafts.values.forEach { it.foreign = true }
                        if (random.nextBoolean()) a.signIn().also { told += "sign in ${a.name}" }
                    }
                }
                8 -> on().randomOrNull(random)?.let { told += "sync ${it.name}"; it.sync() }
                9 -> if (depth > 0) return else on().forEach { round(it) }
                else -> elsewhere()
            }
        }

        /** Another device, or the provider's web mail. */
        private fun elsewhere() {
            val a = accounts.random(random)
            // A copy whose making's answer was lost is known by its Message-ID alone: not told from one edited since.
            val known = a.drafts.values.filter { h -> store.draftCopiesIn(a.id).none { it.messageId == h.messageId && it.serverId == null } }
            when (random.nextInt(5)) {
                0 -> a.put("<web-${n + 1}@example.com>", "web ${n + 1}", foreign = true)
                1 -> known.randomOrNull(random)?.let { finished += it.text; it.said += it.text; a.edited(it, "web ${++n}"); changedThere(it); told += "edit ${it.id} elsewhere" }
                2 -> known.randomOrNull(random)?.let { finished += it.text; sentThere += it.said + it.text; a.drafts.remove(it.id); a.sentIds += it.messageId; changedThere(it); told += "send ${it.id} elsewhere" }
                3 -> known.randomOrNull(random)?.let { a.drafts.remove(it.id); deletedThere(a, it); told += "delete ${it.id} elsewhere" }
                // One made there is opened here, and changed.
                else -> if (a.signedIn) a.sync().also {
                    a.drafts.values.filter { it.foreign && it.message in a.listed() }.randomOrNull(random)?.let { h ->
                        val w = Written("s$seed-d${++n}", a, 1, true)
                        written += w
                        told += "open ${h.id} here"
                        w.from = a to h
                        w.opened = Ids.message(a.id, h.message)
                        // Compose opens it once its body is read.
                        store.readForTest(store.messages(listOf(Ids.message(a.id, h.message))).single(), a.id)
                        keep(w, adopt = Ids.message(a.id, h.message))
                    }
                }
            }
        }

        private fun changedThere(h: Held) = written.filter { it.from?.second === h }.forEach { it.changedThere = true }

        /** The older version deleted there with Mail's newer one beside it: that one is the draft now, as if Mail had removed the older. */
        private fun deletedThere(a: Account, h: Held) = a.drafts.values.lastOrNull { it.version != null && it.messageId == h.messageId }?.let { replaced(h, it) } ?: changedThere(h)

        /** Mail's [next] is in the place of [h], which it was opened from. */
        fun replaced(h: Held, next: Held) = written.filter { it.from?.second === h }.forEach { it.from = it.from!!.first to next }

        /** Send pressed on each draft opened from one made elsewhere (#347): never told it is as opened once another device changed it. */
        private fun asked() {
            val was = failing
            failing = false
            for (w in live()) {
                val a = w.from?.first?.takeIf { it.signedIn } ?: continue
                val now = a.uploader.asOpened(w.id, w.opened)
                told += "asked ${w.id}: $now"
                assertTrue(!now.same || !w.changedThere, "${w.id} said to be as opened, though changed elsewhere")
                // Nor that it isn't, unless what Mail made of it isn't known: a replacement's answer lost, or its account signed out of.
                assertTrue(now.same || w.changedThere || w.from!!.second.unsure || a.epoch > 0, "${w.id} said not to be as opened, though nothing changed it")
                if (now.same) same++ else stopped++
            }
            failing = was
        }

        /** Every draft the person hasn't finished is here, as last written; one that went was closed, copied, and finished elsewhere. */
        private fun noneWent() {
            for (w in live()) {
                val d = store.draft(w.id)
                if (d != null) {
                    assertEquals(w.rev, d.rev, "${w.id} isn't as last written")
                    assertEquals("<p>${w.words}</p>", d.html)
                    continue
                }
                assertTrue(!w.open, "${w.id} went while open")
                assertTrue("${w.id} ${w.words}" in finished, "${w.id} went, its last words not changed or sent elsewhere")
                assertTrue(!w.half || "${w.id} ${w.words}" in sentThere, "${w.id} went with a recipient half typed, not sent elsewhere")
                w.live = false
            }
        }

        /** What each copy said as it was changed or sent elsewhere. */
        private val finished = mutableSetOf<String>()

        /** What each copy sent elsewhere said, there or before it was changed there. */
        private val sentThere = mutableSetOf<String>()

        fun settle() {
            failing = false
            accounts.forEach { if (!it.signedIn) it.signIn() }
            quiet()
            noneWent()
            for (a in accounts) {
                val copies = store.draftCopiesIn(a.id).mapNotNull { it.serverMessage ?: it.serverId }.toSet()
                assertEquals(a.drafts.values.map { it.message }.toSet() - copies, a.listed(), "listed in ${a.name}, once quiet")
            }
            // Each changed once more: any unlinked (its copy gone or finished elsewhere) is copied again.
            for (w in live()) { w.rev++; w.open = false; keep(w) }
            quiet()
            noneWent()
        }

        private fun quiet() = repeat(4) {
            now += 11 * 60_000
            accounts.forEach { told += "round ${it.name}"; it.uploader.round(); it.sync() }
        }

        fun check() {
            for (a in accounts) {
                val linked = mutableSetOf<String>()
                for (w in live().filter { it.account === a }) {
                    val c = store.draftCopy(w.id, a.id)
                    val held = a.drafts[c?.serverId]
                    assertEquals("${w.id} ${w.words}", held?.text, "the copy of ${w.id}")
                    assertEquals(held!!.message, c!!.serverMessage ?: c.serverId)
                    assertTrue(linked.add(held.id), "${held.id} is two drafts' copy")
                }
                assertEquals(live().filter { it.account === a }.map { it.id }.toSet(), store.draftCopiesIn(a.id).map { it.draftId }.toSet(), "copies known in ${a.name}")
                // All else there is listed as the server's: nothing hidden, and no copy of Mail's listed.
                val others = a.drafts.values.filter { it.id !in linked }
                assertEquals(others.map { it.message }.toSet(), a.listed(), "listed in ${a.name}")
                // Of Mail's own, only one whose replacement's answer was lost is left.
                for (h in others) assertTrue(h.foreign || h.unsure, "${h.id} (${h.text}) left behind in ${a.name}")
            }
        }
    }

    private fun textOf(m: CopyMessage) = Regex("(?m)^Subject: (.*?)\r?$").find(String(m.rfc5322))!!.groupValues[1]

    private fun versionOf(m: CopyMessage) = Regex("(?m)^X-Draft-Version: (.*?)\r?$").find(String(m.rfc5322))!!.groupValues[1]

    private companion object {
        const val SEEDS = 100
        const val STEPS = 40
    }
}
