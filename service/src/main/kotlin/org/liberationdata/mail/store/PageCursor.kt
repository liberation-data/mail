package org.liberationdata.mail.store

/**
 * Where a page of a list ends: its last row's time (epoch millis) and id, as a list is newest first and, of one time,
 * the greatest id first. The next page starts after it. The service makes it ([toString], a page's `next`); the window
 * only hands it back (`before`).
 */
data class PageCursor(val at: Long, val id: String) {
    override fun toString() = "$at:$id"

    companion object {
        /** A cursor as [toString] gives it; null when it isn't one. */
        fun parse(s: String): PageCursor? {
            val at = s.substringBefore(':', "").toLongOrNull() ?: return null
            val id = s.substringAfter(':', "").ifEmpty { return null }
            return PageCursor(at, id)
        }

        /** After every row of the time [at]: older ones only. */
        fun before(at: Long) = PageCursor(at, "")

        /** Threads in the order every list pages them: [MailStore.threads] says the same in Cypher, the window's `newestFirst` in store.ts. */
        val NEWEST_FIRST: Comparator<ThreadNode> = compareByDescending<ThreadNode> { it.lastAt ?: 0 }.thenByDescending { it.id }
    }
}
