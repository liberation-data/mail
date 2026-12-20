package org.liberationdata.mail.sync

/**
 * Messages Gmail's history announced, or its list of all mail named, never stored here, that it then said aren't there (404), by how often it has (#208).
 * Nearly always they were deleted in between; but in case one only couldn't be read yet, each is asked for again at the
 * next two rounds or looks.
 *
 *   | at the next round       | what happens                                                    |
 *   |-------------------------|-----------------------------------------------------------------|
 *   | history says deleted    | let go, not asked for (a draft's earlier copy, saved since)     |
 *   | stored meanwhile        | let go, not asked for                                           |
 *   | there                   | stored and told as arrived, and counted in the log              |
 *   | not there, the 2nd time | kept for one more round                                         |
 *   | not there, the 3rd time | let go: a listing of everything would bring it                  |
 *   | stopped, failed         | as it was: asked for again, at the same count                   |
 */
data class NotYet(private val times: Map<String, Int> = emptyMap()) {
    val ids: Set<String> get() = times.keys
    val isEmpty: Boolean get() = times.isEmpty()

    /** After a round that asked for all still wanted: [gone], new ones among them, weren't there. */
    fun after(gone: Set<String>) = NotYet(gone.associateWith { (times[it] ?: 0) + 1 }.filterValues { it < TIMES })

    /** With [ids], listed and then not there. */
    operator fun plus(ids: Collection<String>) = NotYet(times + ids.filter { it !in times }.associateWith { 1 })

    /** As the Account node keeps it, each "times id"; null for none. */
    fun kept(): List<String>? = times.map { (id, n) -> "$n $id" }.ifEmpty { null }

    companion object {
        /** How often a message is asked for in all. */
        const val TIMES = 3

        fun of(kept: List<String>?) = NotYet(kept.orEmpty().associate { it.substringAfter(' ') to (it.substringBefore(' ').toIntOrNull() ?: 1) })
    }
}
