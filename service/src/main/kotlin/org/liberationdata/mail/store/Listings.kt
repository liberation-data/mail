package org.liberationdata.mail.store

/**
 * The places threads are listed in, kept as [ListingNode]s so that a list page costs as much as the page, not the place
 * (#359). The rules are [listedIn]'s, as [placeWhere] says them in Cypher; a thread in several places (the Inbox, Sent
 * and Flagged) has a listing in each. A page reads the listings of its place a [ListingSpanNode] at a time, newest
 * first, and orders them as [PageCursor.NEWEST_FIRST] orders threads.
 */
object Listings {
    /**
     * The width of a span, in millis: about a month. A page reads whole spans, so a narrow one reads fewer listings it
     * doesn't show; but every page reads the place's [ListingSpanNode]s, one a span, so a wide one makes fewer of those.
     * At ten years of mail that is about 120 of them a place, and a busy Inbox month a few hundred listings.
     */
    const val SPAN_MS = 30L * 24 * 3_600_000

    /** The rules the kept listings follow: a change to [of] (or to [listedIn]) takes a new name, and they are made again ([MailStore.keepListings]). */
    const val KEPT = "listings-1"

    fun spanOf(at: Long): Long = Math.floorDiv(at, SPAN_MS)

    fun idOf(thread: String, place: Place) = "$thread|${place.id}"

    /** [t]'s listings: none for a thread not summarised yet (a stub: no mailbox) or with no time. */
    fun of(t: ThreadNode): List<ListingNode> {
        val at = t.lastAt ?: return emptyList()
        if (t.mailbox == null) return emptyList()
        return Place.entries
            .filter { listedIn(it, t.mailbox, t.quiet, t.flagged == true, t.inSent == true, t.inDrafts == true, t.hasAttachments == true) }
            .map { ListingNode(id = idOf(t.id, it), account = t.account, place = it.id, span = spanOf(at), lastAt = at, thread = t.id) }
    }

    /** The listings of one span of one account's place. */
    data class SpanKey(val account: String, val place: String, val span: Long) {
        val id get() = "$account|$place|$span"
    }

    private val ListingNode.key get() = SpanKey(account, place, span)

    /** What makes [old] into [now]: the listings to delete, those to save, and by how much each span's count changes. */
    data class Change(val gone: List<String>, val saved: List<ListingNode>, val counts: Map<SpanKey, Long>)

    fun change(old: Collection<ListingNode>, now: Collection<ListingNode>): Change {
        val was = old.associateBy { it.id }
        val wanted = now.associateBy { it.id }
        val counts = HashMap<SpanKey, Long>()
        fun count(k: SpanKey, by: Long) = counts.merge(k, by, Long::plus)
        val gone = was.values.filter { it.id !in wanted }
        gone.forEach { count(it.key, -1) }
        val saved = wanted.values.filter { was[it.id] != it }
        for (l in saved) {
            was[l.id]?.let { count(it.key, -1) }
            count(l.key, 1)
        }
        return Change(gone.map { it.id }, saved, counts.filterValues { it != 0L })
    }

    /** Listings in the order threads are listed: newest first, and of one time the greatest thread id first. */
    val NEWEST_FIRST: Comparator<ListingNode> = compareByDescending<ListingNode> { it.lastAt }.thenByDescending { it.thread }

    /** Whether [l] comes after [cursor] in that order (everything does after none). */
    fun after(l: ListingNode, cursor: PageCursor?): Boolean =
        cursor == null || l.lastAt < cursor.at || (l.lastAt == cursor.at && l.thread < cursor.id)
}
