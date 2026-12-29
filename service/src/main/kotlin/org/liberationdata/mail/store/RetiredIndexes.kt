package org.liberationdata.mail.store

import org.drivine.manager.PersistenceManager
import org.drivine.schema.FullTextIndexSpec
import org.drivine.schema.RangeIndexSpec

/**
 * Indexes an earlier Mail made that are none of the schema's now ([Graph.kt][AttachmentNode]). Drivine makes what the schema
 * names and leaves the rest, so they are dropped here, at each opening: where there are none it costs a look at Drivine's record.
 *
 * - A file's time by itself. From drivine4j 12.2 a range is read from an index too, and SQLite, which keeps no counts of the rows,
 *   takes that one before the one on account and span: 5 minutes for the first page of Media in a mailbox of 60,000 messages,
 *   where the other takes a tenth of a second (drivine-cypher-spec#972).
 * - Drivine's text index on the bodies, which no search used: the words are in [org.liberationdata.mail.search.SearchIndex]. Up to
 *   drivine4j 12.1 it was a record and nothing more; from 12.2 it is a second index of every body, written with each.
 */
internal object RetiredIndexes {
    private val SPECS = mapOf(
        "attachment time" to RangeIndexSpec("Attachment", "at"),
        "body text" to FullTextIndexSpec("Body", listOf("subject", "sender", "text")),
    )

    /** How many were there. Logged, as Drivine has just warned that it leaves them in place. */
    fun drop(pm: PersistenceManager, log: (String) -> Unit = {}): Int {
        val dropped = SPECS.filterValues(pm.indexes::drop).keys
        if (dropped.isNotEmpty()) log("Old indexes dropped: ${dropped.size} (${dropped.joinToString()})")
        return dropped.size
    }
}
