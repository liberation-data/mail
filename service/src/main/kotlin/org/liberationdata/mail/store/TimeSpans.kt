package org.liberationdata.mail.store

/**
 * The span of time each message and file is in ([MessageNode.timeSpan], [AttachmentNode.timeSpan]), kept so that the
 * newest of an account are found without reading all of them (#361): on SQLite, Drivine's SQL (up to drivine4j 12.1) looked rows up by an index for
 * an equality only, never for a range or an order. A search reads the spans it asks for, newest first, until it has enough.
 */
object TimeSpans {
    /** The rules the kept spans follow: a change to [of] takes a new name, and they are kept again ([MailStore.keepTimeSpans]). */
    const val KEPT = "time-spans-1"

    /** 2100: a later time is in this span, and one before 1970 in the first, so every span there can be is known, and none need be counted. */
    val LAST = Listings.spanOf(4_102_444_800_000)

    fun of(at: Long): Long = Listings.spanOf(at).coerceIn(0, LAST)

    /**
     * The spans of times from [since] and before [until] (null: any), newest first, a few at a time: those up to the
     * month before [now], where most searches end, then twice as many each time.
     */
    fun newestFirst(since: Long?, until: Long?, now: Long): Sequence<List<Long>> = sequence {
        val last = since?.let(::of) ?: 0
        var from = until?.let(::of) ?: LAST
        var size = maxOf(1, from - of(now) + 2)
        var next = 2L
        while (from >= last) {
            val to = maxOf(last, from - size + 1)
            yield((from downTo to).toList())
            from = to - 1
            size = next
            next *= 2
        }
    }
}
