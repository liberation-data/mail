package org.liberationdata.mail.store

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue

/**
 * Who the mail is from and to, as Compose's suggestions count them ([org.liberationdata.mail.contacts.MailContacts]),
 * kept as mail is stored so that the first suggestion doesn't read every message of every account (#360). Each thread
 * has a [ThreadPeopleNode]: the mail of it heard from each address by each name, and sent to each address. Each address
 * of an account has a [CorrespondentNode], the sum of those, changed by the difference whenever a thread's change
 * ([MailStore.refreshThreads]), in the same transaction. The rules are those of [MailStore.heardFrom] and
 * [MailStore.writtenTo] with MailContacts' own: mail heard from is neither sent, a draft, Spam nor Quiet's, unless a
 * rule keeps its sender in the Inbox ([MailStore.sendersKept], #428: counted again as the rules change); mail written
 * to is sent, and counted once for each To and Cc relationship.
 */
object People {
    /** The rules the kept people follow: a change to [ofThread] (or to [heardCounts]) takes a new name, and they are made again ([MailStore.keepPeople]). */
    const val KEPT = "people-1"

    fun idOf(account: String, email: String) = "$account|$email"

    /** A thread's mail heard from [email] by [name] (null: by none), or sent to it ([name] then null): how many, and the newest's time. */
    data class Entry(val email: String, val name: String?, val count: Long, val last: Long?)

    /** A [CorrespondentNode]'s mail heard by one name. */
    data class Named(val name: String?, val count: Long, val last: Long?)

    /** What is read of a message for its thread's people. */
    data class Message(val id: String, val thread: String, val account: String, val fromEmail: String?, val fromName: String?, val labels: List<String>, val at: Long?)

    /** Whether mail with [labels] counts as heard from its sender: what MailContacts leaves out of who wrote is not counted. */
    fun heardCounts(labels: Collection<String>): Boolean =
        received(labels) && quietOf(labels.toSet()) == null

    /** The [labels] mail from [email] is counted by: none for what came from one of [kept], whom a rule keeps in the Inbox though it is filed for Quiet. */
    fun labelsHeard(email: String, labels: List<String>, kept: Set<String>): List<String> = if (email in kept && received(labels)) emptyList() else labels

    /** Whether mail with [labels] came from its sender: neither sent, a draft nor Spam. */
    private fun received(labels: Collection<String>): Boolean = labels.none { it == Gmail.SENT || it == Gmail.DRAFT || it == Gmail.SPAM }

    private val json = jacksonObjectMapper()

    fun encode(entries: List<Entry>): String = json.writeValueAsString(entries.map { listOf(it.email, it.name, it.count, it.last) })
    fun decode(s: String): List<Entry> = json.readValue<List<List<Any?>>>(s).map { Entry(it[0] as String, it[1] as String?, (it[2] as Number).toLong(), (it[3] as Number?)?.toLong()) }
    fun encodeNamed(names: Collection<Named>): String = json.writeValueAsString(names.map { listOf(it.name, it.count, it.last) })
    fun decodeNamed(s: String): List<Named> = json.readValue<List<List<Any?>>>(s).map { Named(it[0] as String?, (it[1] as Number).toLong(), (it[2] as Number?)?.toLong()) }

    private fun max(a: Long?, b: Long?): Long? = if (a == null) b else if (b == null) a else maxOf(a, b)

    /** Heard and written of [messages] (one thread's, or one address's), [sentTo] being each sent message's To and Cc, [kept] whom a rule keeps in the Inbox. */
    fun entries(messages: Collection<Message>, sentTo: Map<String, List<String>>, kept: Set<String>): Pair<List<Entry>, List<Entry>> {
        val heard = LinkedHashMap<Pair<String, String?>, Entry>()
        val written = LinkedHashMap<String, Entry>()
        for (m in messages) {
            if (m.fromEmail != null && heardCounts(labelsHeard(m.fromEmail, m.labels, kept))) heard.merge(m.fromEmail to m.fromName, Entry(m.fromEmail, m.fromName, 1, m.at)) { a, b -> a.copy(count = a.count + 1, last = max(a.last, b.last)) }
            if (MailStore.isSent(m.labels)) for (e in sentTo[m.id].orEmpty()) written.merge(e, Entry(e, null, 1, m.at)) { a, b -> a.copy(count = a.count + 1, last = max(a.last, b.last)) }
        }
        return heard.values.sortedWith(ORDER) to written.values.sortedWith(ORDER)
    }

    private val ORDER = compareBy<Entry> { it.email }.thenBy(nullsFirst()) { it.name }

    /** The people of the threads of [messages] (every message of each), [sentTo] being each sent message's To and Cc, [kept] whom a rule keeps in the Inbox: a thread with none has none. */
    fun ofThreads(messages: Collection<Message>, sentTo: Map<String, List<String>>, kept: Set<String>): List<ThreadPeopleNode> =
        messages.groupBy { it.thread }.mapNotNull { (t, ms) ->
            val (heard, written) = entries(ms, sentTo, kept)
            if (heard.isEmpty() && written.isEmpty()) null
            else ThreadPeopleNode(id = t, account = ms.first().account, heard = encode(heard), written = encode(written))
        }

    /** One address's part of what threads changed: their entries before and after, heard and written. */
    class Delta {
        val heardWas = ArrayList<Entry>()
        val heardNow = ArrayList<Entry>()
        val writtenWas = ArrayList<Entry>()
        val writtenNow = ArrayList<Entry>()
    }

    /** What makes [old] into [now] (threads' people): those to delete, those to save, and each address's [Delta], by [idOf]. */
    data class Change(val gone: List<String>, val saved: List<ThreadPeopleNode>, val deltas: Map<String, Pair<String, Delta>>)

    fun change(old: Collection<ThreadPeopleNode>, now: Collection<ThreadPeopleNode>): Change {
        val was = old.associateBy { it.id }
        val wanted = now.associateBy { it.id }
        val deltas = HashMap<String, Pair<String, Delta>>()
        fun delta(account: String, email: String) = deltas.getOrPut(idOf(account, email)) { email to Delta() }.second
        fun add(t: ThreadPeopleNode, before: Boolean) {
            for (e in decode(t.heard)) delta(t.account, e.email).let { if (before) it.heardWas += e else it.heardNow += e }
            for (e in decode(t.written)) delta(t.account, e.email).let { if (before) it.writtenWas += e else it.writtenNow += e }
        }
        val gone = was.values.filter { it.id !in wanted }
        gone.forEach { add(it, before = true) }
        val saved = wanted.values.filter { was[it.id] != it }
        for (t in saved) {
            was[t.id]?.let { add(it, before = true) }
            add(t, before = false)
        }
        return Change(gone.map { it.id }, saved, deltas)
    }

    /** [entries] of one name (or all written), summed: how many, and the newest. */
    private fun List<Entry>.sum(): Pair<Long, Long?> = sumOf { it.count } to fold(null as Long?) { a, e -> max(a, e.last) }

    /**
     * [stored] changed by [d]; null when nothing is left of it. Throws [Recount] when the difference can't say: the
     * newest message of a name, or of what was sent, went, so the newest left is to be read, or a count would go below none.
     */
    fun apply(stored: CorrespondentNode?, id: String, account: String, email: String, d: Delta): CorrespondentNode? {
        val names = stored?.let { decodeNamed(it.heard) }.orEmpty().associateByTo(LinkedHashMap()) { it.name }
        for (name in (d.heardWas.map { it.name } + d.heardNow.map { it.name }).distinct()) {
            val cur = names[name] ?: Named(name, 0, null)
            val (count, last) = step(cur.count, cur.last, d.heardWas.filter { it.name == name }.sum(), d.heardNow.filter { it.name == name }.sum())
            if (count == 0L) names.remove(name) else names[name] = Named(name, count, last)
        }
        val (written, writtenLast) = step(stored?.written ?: 0, stored?.writtenLast, d.writtenWas.sum(), d.writtenNow.sum())
        if (names.isEmpty() && written == 0L) return null
        return CorrespondentNode(id, account, email, encodeNamed(names.values.sortedWith(compareBy(nullsFirst()) { it.name })), written, if (written == 0L) null else writtenLast)
    }

    private fun step(count: Long, last: Long?, was: Pair<Long, Long?>, now: Pair<Long, Long?>): Pair<Long, Long?> {
        val n = count - was.first + now.first
        if (n < 0) throw Recount()
        // What went held the newest (or the newest is unknown), and what came doesn't reach it: the newest left is unknown.
        if (was.first > 0 && was.second != null && (last == null || was.second!! >= last) && (now.second == null || now.second!! < was.second!!) && n > 0) throw Recount()
        return n to if (n == 0L) null else max(last, now.second)
    }

    class Recount : RuntimeException(null, null, false, false)

    /** An address's correspondent from all its mail ([entries] of it): what [apply] can't say. Null for none. */
    fun whole(id: String, account: String, email: String, heard: List<Entry>, written: List<Entry>): CorrespondentNode? {
        val names = heard.filter { it.email == email }.groupBy { it.name }.map { (n, es) -> es.sum().let { (c, l) -> Named(n, c, l) } }
        val (w, wl) = written.filter { it.email == email }.sum()
        if (names.isEmpty() && w == 0L) return null
        return CorrespondentNode(id, account, email, encodeNamed(names.sortedWith(compareBy(nullsFirst()) { it.name })), w, if (w == 0L) null else wl)
    }
}
