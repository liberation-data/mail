package org.liberationdata.mail.store

/**
 * What the sync's own reads ask of an account's mail each round and each start (#362), kept as mail is stored so that
 * each is found by an equality: on SQLite, Drivine's SQL looked rows up by an index for an equality only (up to drivine4j 12.1), never for a
 * range, an `IS NULL` or an order, so these read every message of the account at 300,000 messages.
 *
 * Each message keeps two flags, by the index on account and flag: [unbodiedSpan] (what the content fetch takes next,
 * [MailStore.unbodied], read a span at a time, newest first, from the [UnbodiedSpanNode]s) and [threadingUnread] (whose
 * threading headers are to be read, [MailStore.threadingUnread]). Each thread has a [ThreadReadsNode] ([of]): whether its
 * headers are read and link all of it ([MailStore.threadingComparison]), and the domains its mail passed DMARC for
 * ([MailStore.dmarcDomains]); each account the sums of those ([AccountReadsNode], [DmarcDomainNode]), changed by the
 * difference. All of it is written in the transaction that changes the mail ([MailStore.refreshThreads]), from what is
 * stored there, so it says what the mail says.
 *
 * Till the next start's check ([MailStore.keepReads]) it may not: a Mail from before them, run on the store meanwhile,
 * changes mail and leaves them. So the rule: **what is kept is a set of candidates; every read that acts on it checks
 * again, in the same query, the truth it summarises, from what a Mail from before them writes too** (`fetched`,
 * `bodyFetched`, `idsRead`, ...): [MailStore.unbodied] and [MailStore.threadingUnread] (and its count) do, or the content
 * fetch and the threading catch-up would be given what is done already, again and again. A message such a Mail leaves
 * unflagged waits for the check. Two reads don't check, as acting on a stale entry costs one look and nothing more:
 * [MailStore.dmarcDomains] (a domain whose mail is gone is looked up once, then kept as looked up), and
 * [MailStore.threadingComparison], whose counts are only logged.
 */
object Reads {
    /** The rules the kept reads follow: a change to [of], [unbodiedSpan] or [threadingUnread] takes a new name, and they are made again ([MailStore.keepReads]). */
    const val KEPT = "reads-1"

    /** The span of an unbodied message with no time: the greatest, as `ORDER BY m.at DESC` puts a message with no time first. */
    const val TIMELESS = Long.MAX_VALUE

    /** What is read of a message for its reads: all of its thread's, fetched or not, as the reads were asked of every message. */
    data class Message(
        val id: String,
        val thread: String,
        val account: String,
        val fetched: Boolean?,
        val bodyFetched: Boolean?,
        val at: Long?,
        val labels: List<String>?,
        val idsRead: Boolean?,
        val messageId: String?,
        val inReplyTo: String?,
        val references: List<String>?,
        val answersId: String?,
        val dmarcDomain: String?,
        /** As stored: what [unbodiedSpan] and [threadingUnread] are checked against. */
        val unbodiedSpan: Long?,
        val threadingUnread: Boolean?,
    )

    /** [m]'s span while it waits for its body: fetched and `bodyFetched` null, as [MailStore.unbodied] asked. */
    fun unbodiedSpan(m: Message): Long? =
        if (m.fetched == true && m.bodyFetched == null) m.at?.let(Listings::spanOf) ?: TIMELESS else null

    /** Whether [m] waits for its threading headers: fetched, and as `THREADING_UNREAD` says it in Cypher. */
    fun threadingUnread(m: Message): Boolean? =
        if (m.fetched == true && (m.idsRead == null || (m.answersId == null && m.inReplyTo != null && "DRAFT" in m.labels.orEmpty()))) true else null

    /** One thread's reads from all its messages ([messages]): null when it adds nothing. */
    fun of(thread: String, account: String, messages: Collection<Message>): ThreadReadsNode? {
        val read = messages.filter { it.idsRead == true }
        val domains = messages.mapNotNull { it.dmarcDomain }.distinct().sorted()
        if (read.isEmpty() && domains.isEmpty()) return null
        return ThreadReadsNode(
            id = thread,
            account = account,
            headersRead = true.takeIf { read.isNotEmpty() },
            unlinked = true.takeIf { read.size > 1 && !linked(read) },
            dmarcDomains = domains.ifEmpty { null },
        )
    }

    /** Whether every one of [ms] is linked to the rest, by a Message-ID in common: its own, one it answers or refers to. */
    fun linked(ms: List<Message>): Boolean {
        val parent = IntArray(ms.size) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) r = parent[r]; return r }
        val owner = HashMap<String, Int>()
        for ((i, m) in ms.withIndex()) {
            for (id in listOfNotNull(m.messageId, m.inReplyTo) + m.references.orEmpty()) {
                val o = owner.putIfAbsent(id, i) ?: continue
                parent[find(i)] = find(o)
            }
        }
        return ms.indices.map(::find).distinct().size <= 1
    }

    fun domainId(account: String, domain: String) = "$account|$domain"
    fun spanId(account: String, span: Long) = "$account|$span"

    /** By how much a change from [old] to [now] (one thread's) changes its account's sums: threads, unlinked, and each domain's count. */
    data class Delta(var threads: Long = 0, var unlinked: Long = 0, val domains: HashMap<String, Long> = HashMap())

    /** The change from [old] to [now] (thread id to reads, null for none), by account. */
    fun deltas(old: Map<String, ThreadReadsNode>, now: Map<String, ThreadReadsNode>): Map<String, Delta> {
        val out = HashMap<String, Delta>()
        fun add(r: ThreadReadsNode, by: Long) {
            val d = out.getOrPut(r.account) { Delta() }
            if (r.headersRead == true) d.threads += by
            if (r.unlinked == true) d.unlinked += by
            for (dom in r.dmarcDomains.orEmpty()) d.domains.merge(dom, by, Long::plus)
        }
        for (id in old.keys + now.keys) {
            val o = old[id]
            val n = now[id]
            if (o == n) continue
            o?.let { add(it, -1) }
            n?.let { add(it, 1) }
        }
        return out
    }
}
