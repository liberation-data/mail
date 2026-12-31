package org.liberationdata.mail.sync

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.gmail.Did
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.ThreadChanger
import org.liberationdata.mail.gmail.ThreadChanges
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.QuietMoved
import org.liberationdata.mail.store.QuietRule
import org.liberationdata.mail.store.atGmail
import org.liberationdata.mail.store.quietOf
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Rules over Quiet made, narrowed and removed in any order (#428), while mail comes, the person files it otherwise in Gmail,
 * archives it, deletes a message (for good too) or splits a conversation, Gmail refuses a call or its answer is lost, the
 * sync is behind or has heard only part, and the service starts again or dies as it works, any of it also in the middle of the worker's round. Whatever the order, once all is quiet:
 * - with no rule left, each message is where Gmail, or the person since, last put it;
 * - so is each message of a conversation that no rule has anything to do with, and nothing but categories is ever changed;
 * - what a rule keeps in the Inbox is out of Quiet in Gmail too, unless the person put it back there since;
 * - nothing is asked of Gmail again and again, and nothing is said to be still to do;
 * - a change of the rules moves and puts back as many conversations as it said it would.
 *
 * Mail can't tell a move Gmail refused from one whose answer was lost, so here the person doesn't make by hand the very move
 * Mail has noted. The seeds are a few quick ones. After a change to how rules change Gmail, run some thousands:
 * `SEEDS=1-3000 ./gradlew test --rerun --tests '*QuietAtGmailSequencesTest'`. A failure names its seed and steps; the same seed takes the same steps.
 */
class QuietAtGmailSequencesTest {
    private val json = jacksonObjectMapper()
    private val dir = Files.createTempDirectory("quiet-sequences-test")
    /** A new one now and then: the rules are applied to all of its mail, each time. */
    private var store = MailStore(dir.resolve("mail.db"))
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private lateinit var now: Sequence

    init {
        server.createContext("/gmail") { ex -> ex.use { handle(it) } }
        server.executor = Executors.newCachedThreadPool()
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        store.close()
    }

    /** Gmail: labels by thread and message, a call refused, or made and its answer lost, as the sequence says. */
    private fun handle(ex: HttpExchange) {
        val (kind, id) = ex.requestURI.path.removePrefix("/gmail/").split('/')
        val write = ex.requestMethod == "POST"
        fun answer(status: Int, body: Any) {
            val bytes = json.writeValueAsBytes(body)
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        val s = now
        if (s.dead) return answer(400, mapOf("error" to "nobody hears this"))
        val fault = s.fault()
        if (fault == Fault.DIES || fault == Fault.DIES_AFTER) s.dead = true
        if (fault == Fault.DIES) return answer(400, mapOf("error" to "never asked"))
        if (fault == Fault.REFUSED) return answer(400, mapOf("error" to "no"))
        val its = s.gmail.values.filter { if (kind == "threads") it.thread == id else it.id == id }
        if (its.isEmpty()) return answer(404, mapOf("error" to "gone"))
        if (write) {
            val body = json.readValue<Map<String, List<String>>>(ex.requestBody.readAllBytes())
            s.writes += "$kind $id"
            for (m in its) m.labels = m.labels + body["addLabelIds"].orEmpty() - body["removeLabelIds"].orEmpty().toSet()
        }
        if (fault == Fault.LOST) return answer(400, mapOf("error" to "lost"))
        answer(200, if (write) mapOf("id" to id) else mapOf("messages" to its.map { mapOf("id" to it.id, "labelIds" to it.labels.toList()) }))
    }

    private enum class Fault { NONE, REFUSED, LOST, /** The service dies before the call, or once Gmail has it. */ DIES, DIES_AFTER }

    /** A message in Gmail; [wants]: the categories it was last given by anyone but a rule. */
    private class Kept(val id: String, val thread: String, val from: String, val subject: String, var labels: Set<String>) {
        var wants: Set<String> = categories
        /** Its other labels, as Gmail and the person have them. */
        var others: Set<String> = labels - categories
        /** Filed by the person since it came, and not for a message that has come since. */
        var byPerson = false
        val categories get() = labels.filterTo(HashSet()) { it.startsWith("CATEGORY_") }
    }

    private inner class Sequence(val seed: Int) {
        val random = Random(seed)
        /** How many conversations there are, and one in how many calls something comes between. */
        val threads = random.nextInt(1, 5)
        val between = random.nextInt(1, 5)
        val account = Ids.account("s$seed@example.com")
        val shop = "news@shop$seed.example"
        val bank = "mail@bank$seed.example"
        val friend = "tess@home$seed.example"
        val gmail = LinkedHashMap<String, Kept>()
        val steps = mutableListOf<String>()
        val writes = mutableListOf<String>()
        var came = 0
        @Volatile var dead = false
        /** How long the file of notes was as anything but the worker last did something. */
        var fileThen = 0L
        val unsynced = LinkedHashSet<String>()
        val file = dir.resolve("$seed-${QuietMoved.FILE}")
        var moved = QuietMoved(file)
        var clock = 0L
        var rules = listOf<QuietRule>()
        /** How many calls go through before each of the next faults. */
        var faults = ArrayDeque<Pair<Int, Fault>>()
        var worker = worker()

        @Synchronized
        fun fault(): Fault {
            val (left, what) = faults.firstOrNull() ?: return Fault.NONE
            if (left > 0) return Fault.NONE.also { faults[0] = left - 1 to what }
            faults.removeFirst()
            return what
        }

        fun worker(): QuietAtGmail {
            val token = dir.resolve("token.json")
            Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:${server.address.port}/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
            val client = GmailClient(OAuthToken(token), RateLimiter(1e9, burst = 1e9), base = "http://127.0.0.1:${server.address.port}/gmail")
            return QuietAtGmail(store, account, dying(ThreadChanges(store, client, waited = false)), moved, { rules }, clock = { clock })
        }

        /** Once dead, nothing goes on after the call it died at. */
        fun dying(changes: ThreadChanger) = object : ThreadChanger {
            override fun apply(threadId: String, change: ThreadChange, deadline: Long?, did: (Did) -> Unit) = died { changes.apply(threadId, change, deadline, did) }
            override fun undo(did: List<Did>, deadline: Long?) = died { changes.undo(did, deadline) }
            private fun died(work: () -> Unit) = try {
                work()
            } finally {
                if (dead) throw SyncStoppedException()
            }
        }

        /** Its last line cut short, where it was written just before: not of a change Gmail was asked for after it. */
        fun restart(cut: Boolean = false) {
            val text = if (Files.exists(file)) Files.readString(file).trimEnd() else ""
            val last = text.substringAfterLast('\n')
            if (cut && notesSize() > fileThen && "\"did\"" !in last) {
                Files.writeString(file, text.dropLast(last.length / 2))
                steps += "its last note cut short: $last"
            }
            moved = QuietMoved(file)
            worker = worker()
            steps += "starts again"
        }

        fun <T> one(of: Collection<T>): T = of.random(random)

        fun arrives() {
            val n = ++came
            val thread = "s${seed}t${random.nextInt(threads)}"
            val category = (listOf("CATEGORY_PROMOTIONS", "CATEGORY_UPDATES", "CATEGORY_SOCIAL", "CATEGORY_PROMOTIONS", "CATEGORY_UPDATES", "CATEGORY_PERSONAL", null)).random(random)?.let(::setOf).orEmpty()
            val m = Kept("s${seed}m$n", thread, one(listOf(shop, shop, shop, bank, bank, friend)), one(listOf("Sale", "Receipt")), category + "INBOX")
            gmail[m.id] = m
            unsynced += m.id
            steps += "${m.id} comes in $thread from ${m.from} about ${m.subject}: $category"
        }

        /** Not [all]: some of what came, and some of what was filed otherwise. */
        fun sync(all: Boolean = true) {
            val came = unsynced.filter { all || random.nextBoolean() }.map(gmail::getValue)
            unsynced -= came.map { it.id }.toSet()
            store.saveFetched(account, came.map { m ->
                val headers = mapOf("from" to m.from, "to" to "s$seed@example.com", "subject" to m.subject, "message-id" to "<${m.id}@x>")
                Mapping.parse(account, GmailMessage(m.id, m.thread, m.labels.toList(), "hi", 1_700_000_000_000L + m.id.substringAfterLast('m').toInt() * 1000L, 100, "text/plain", headers))
            })
            val heard = gmail.values.filter { it.id !in unsynced && (all || random.nextBoolean()) }
            store.setLabels(account, heard.associate { Ids.message(account, it.id) to it.labels })
            if (all) store.deleteMessages((1..this.came).map { "s${seed}m$it" }.filter { it !in gmail }.map { Ids.message(account, it) })
            steps += if (all) "sync" else "sync of came ${came.map { it.id }}, filed ${heard.map { it.id }}"
        }

        /** Whether Mail has noted a move of [m], which the person making it too couldn't be told from. */
        fun noted(m: Kept) = moved.all().any { Ids.message(account, m.id) in it.did }

        /** Deletes one message, takes it out of the Trash, or deletes it for good. */
        fun deletes() {
            val m = one(gmail.values)
            when {
                "TRASH" !in m.labels -> { m.labels = m.labels - "INBOX" + "TRASH"; steps += "${m.id} to the Trash" }
                random.nextBoolean() -> { m.labels = m.labels - "TRASH" + "INBOX"; steps += "${m.id} out of the Trash" }
                gmail.size > 1 -> { gmail -= m.id; unsynced -= m.id; steps += "${m.id} deleted for good" }
            }
            m.others = m.labels - m.categories
        }

        fun person() {
            val which = one(gmail.values).thread
            val thread = gmail.values.filter { it.thread == which }
            when (random.nextInt(9)) {
                0 -> thread.forEach { it.labels -= "INBOX" }.also { steps += "${thread.first().thread} archived" }
                1 -> thread.filter { "TRASH" !in it.labels }.forEach { it.labels += "INBOX" }.also { steps += "${thread.first().thread} to the Inbox" }
                2 -> deletes()
                else -> {
                    val to = one(listOf("CATEGORY_PROMOTIONS", "CATEGORY_SOCIAL", "CATEGORY_FORUMS", "CATEGORY_PERSONAL"))
                    if (to == "CATEGORY_PERSONAL" && thread.any(::noted)) return
                    for (m in thread) {
                        if (m.categories == setOf(to)) continue
                        m.labels = m.labels - m.categories + to
                        m.wants = setOf(to)
                        m.byPerson = true
                    }
                    steps += "${thread.first().thread} filed in $to"
                }
            }
            thread.forEach { it.others = it.labels - it.categories }
        }

        fun someRules(): List<QuietRule> = buildList {
            if (random.nextInt(5) == 0) add(QuietRule("old", shop, gmail = false))
            if (random.nextInt(3) > 0) add(QuietRule("shop", shop, one(listOf("", "", "sale")), gmail = true))
            if (random.nextInt(2) == 0) add(QuietRule("bank", bank, gmail = true))
        }

        fun set(next: List<QuietRule>) {
            val was = rules
            rules = next
            store.quietRules = { rules }
            store.applyQuietRules(was)
            steps += "rules: ${next.joinToString { "${it.id}${it.subject.let { w -> if (w == "") "" else " $w" }}" }}"
        }

        fun split() {
            val m = one(gmail.values).takeIf { it.id !in unsynced } ?: return
            if (store.splitOff(Ids.message(account, m.id)) is MailStore.SplitResult.Done) steps += "${m.id} split off"
        }

        fun pass(among: Boolean) {
            steps += "round begins" + faults.joinToString("") { " (${it.second} after ${it.first})" }
            fileThen = notesSize()
            try {
                worker.pass {
                    if (among && random.nextInt(between) == 0) {
                        one(listOf(::person, ::arrives, { sync() }, { sync(all = false) }, { set(someRules()) }, { if (rules.isNotEmpty()) set(rules - one(rules)) }))()
                        fileThen = notesSize()
                    }
                }
            } catch (_: SyncStoppedException) {
                steps += "it dies"
            }
            faults.clear()
            steps += "round ends: $gmailNow"
            if (dead) {
                dead = false
                restart()
            } else if (among && random.nextInt(6) == 0) restart(cut = true)
        }

        fun notesSize() = if (Files.exists(file)) Files.size(file) else 0L

        val gmailNow get() = gmail.values.joinToString { "${it.id} ${it.labels.sorted().joinToString("+") { l -> l.removePrefix("CATEGORY_").take(5) }}" }

        fun step() = when (random.nextInt(16)) {
            0, 1 -> arrives()
            2, 3 -> person()
            4, 5 -> sync()
            6 -> sync(all = false)
            7, 8 -> set(someRules())
            9 -> restart()
            10 -> split()
            else -> {
                if (random.nextInt(2) == 0) repeat(random.nextInt(1, 4)) { faults += random.nextInt(4) to one(listOf(Fault.REFUSED, Fault.LOST, Fault.REFUSED, Fault.LOST, Fault.DIES, Fault.DIES_AFTER)) }
                clock += one(listOf(0L, 60_000L, 3_600_000L))
                pass(among = true)
            }
        }

        fun settle() {
            var rounds = 0
            do {
                check(rounds++ < 6) { "still changing Gmail: $writes" }
                writes.clear()
                clock += PutOff.MOST_MILLIS
                sync()
                pass(among = false)
            } while (writes.isNotEmpty())
            val counted = QuietCounts(store, moved).now(listOf(account), rules)
            check(counted.back == 0) { "${counted.back} said to be still to go back" }
            check(counted.byRule.values.all { it.waiting == 0 }) { "said to be still to move: $counted" }
            for ((thread, by) in store.filedBy(store.keptIn(account).keys)) {
                val m = gmail.getValue(by.id.substringAfterLast(':'))
                if (rules.atGmail(m.from, m.subject) != null) check(quietOf(m.labels) == null || m.byPerson) { "$thread is in Quiet in Gmail, for ${m.id}, though a rule keeps it" }
            }
            for (m in gmail.values) check(m.labels - m.categories == m.others) { "${m.id} has ${m.labels}, but for its category it had ${m.others}" }
            val ruled = gmail.values.filter { rules.atGmail(it.from, it.subject) != null }.mapTo(HashSet()) { it.thread }
            for (m in gmail.values) if (m.thread !in ruled) check(m.categories == m.wants) { "${m.id} is in ${m.categories}, last filed in ${m.wants}" }
        }

        /** Settled, [next] does as many as it was said to. */
        fun said(next: List<QuietRule>) {
            val said = QuietCounts(store, moved).change(listOf(account), rules, next)
            val before = gmail.values.associate { it.id to it.categories }
            set(next)
            settle()
            fun conversations(ms: List<Kept>) = store.messages(ms.map { Ids.message(account, it.id) }).map { it.threadId }.let { store.conversationsOf(it).values.toSet().size }
            val changed = gmail.values.filter { it.categories != before[it.id] }
            val (moves, back) = changed.partition { it.categories == setOf("CATEGORY_PERSONAL") && it.categories != it.wants }
            check(said.moves == conversations(moves) && said.back == conversations(back)) { "said $said, did ${conversations(moves)} and ${conversations(back)} back" }
        }

        fun play() {
            store.saveAccount(AccountNode(id = account, provider = "gmail", email = "s$seed@example.com"))
            store.quietRules = { rules }
            repeat(random.nextInt(1, 5)) { arrives() }
            sync()
            set(someRules())
            repeat(random.nextInt(4, 20)) { step() }
            settle()
            said(someRules())
            said(emptyList())
        }
    }

    @Test
    fun `whatever the order, Gmail ends as the rules and the person have it`() {
        val seeds = System.getenv("SEEDS")?.split('-')?.map(String::toInt)?.let { (from, to) -> (from..to).toList() } ?: SEEDS
        val failed = seeds.withIndex().mapNotNull { (i, seed) ->
            if (i > 0 && i % 25 == 0) {
                store.close()
                store = MailStore(dir.resolve("mail-$seed.db"))
            }
            now = Sequence(seed)
            try {
                now.play()
                null
            } catch (e: Throwable) {
                "seed $seed: ${e.message ?: e}\n  " + now.steps.joinToString("\n  ")
            }
        }
        check(failed.isEmpty()) { "${failed.size} of ${seeds.size} failed; the shortest:\n" + failed.sortedBy { it.length }.take(3).joinToString("\n") }
    }

    private companion object {
        /** A few, and some that fail where a message may be in two notes, as it once could. What a seed plays changes with the steps above. */
        val SEEDS = (1..20) + listOf(102, 167, 310, 412)
    }
}
