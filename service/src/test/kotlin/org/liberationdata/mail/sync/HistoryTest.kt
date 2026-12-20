package org.liberationdata.mail.sync

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.GmailClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HistoryTest {
    private fun added(id: String, t: String = "t$id") = HistoryChange.Added(id, t)
    private fun deleted(id: String, t: String = "t$id") = HistoryChange.Deleted(id, t)
    private fun plus(id: String, vararg l: String) = HistoryChange.LabelsAdded(id, "t$id", l.toSet())
    private fun minus(id: String, vararg l: String) = HistoryChange.LabelsRemoved(id, "t$id", l.toSet())

    @Test
    fun `the net effect of changes`() {
        val stored = setOf("a", "b", "c")
        val p = History.plan(
            listOf(
                added("n"), plus("n", "STARRED"), // new: fetched, its label change left to the fetch
                plus("a", "STARRED"), minus("a", "INBOX"), // relabelled, in order
                added("x"), deleted("x"), // came and went: deleted only
                deleted("b"), plus("b", "INBOX"), // deleted: its later label change is moot
                minus("u", "UNREAD"), // a message not stored: fetched
            ),
        ) { it in stored }
        assertEquals(setOf("n", "u"), p.fetch)
        assertEquals(setOf("x", "b"), p.delete)
        assertEquals(mapOf("a" to listOf(LabelEdit(setOf("STARRED"), emptySet()), LabelEdit(emptySet(), setOf("INBOX")))), p.labels)
        assertEquals(setOf("tn", "ta", "tx", "tb", "tu"), p.threads)
    }

    @Test
    fun `a message brought before isn't fetched again, and its later changes are applied`() {
        val p = History.plan(listOf(added("a"), minus("a", "UNREAD"), added("n"))) { it == "a" }
        assertEquals(setOf("n"), p.fetch)
        assertEquals(mapOf("a" to listOf(LabelEdit(emptySet(), setOf("UNREAD")))), p.labels)
    }

    @Test
    fun `during a first sync a change to a message still to come is left to its headers, not a new one or a deletion`() {
        val p = History.plan(listOf(minus("old", "UNREAD"), added("n"), plus("n", "STARRED"), deleted("stub"), plus("a", "STARRED")), toCome = true) { it == "a" }
        assertEquals(setOf("n"), p.fetch)
        assertEquals(setOf("stub"), p.delete)
        assertEquals(setOf("a"), p.labels.keys)
    }

    @Test
    fun `deleted then added again is fetched`() {
        val p = History.plan(listOf(deleted("a"), added("a"))) { true }
        assertEquals(setOf("a"), p.fetch)
        assertTrue(p.delete.isEmpty())
        assertTrue(History.plan(emptyList()) { true }.isEmpty)
    }

    @Test
    fun `label edits apply in order`() {
        val edits = listOf(LabelEdit(setOf("STARRED"), emptySet()), LabelEdit(emptySet(), setOf("INBOX", "UNREAD")), LabelEdit(setOf("INBOX"), emptySet()))
        assertEquals(setOf("INBOX", "STARRED", "CATEGORY_UPDATES"), History.applyLabels(setOf("INBOX", "UNREAD", "CATEGORY_UPDATES"), edits))
    }

    @Test
    fun `labels listed again replace those listed for, with what changed meanwhile on top, and leave the rest`() {
        val held = mapOf("a" to setOf("INBOX", "UNREAD", "Label_1"), "b" to emptySet(), "c" to setOf("INBOX"), "new" to setOf("INBOX"), "gone" to setOf("INBOX"))
        val listed = mapOf("INBOX" to setOf("b", "c"), "UNREAD" to setOf("a"))
        val since = listOf(
            HistoryChange.Added("new", "t"),
            HistoryChange.LabelsRemoved("c", "t", setOf("INBOX")),
            HistoryChange.LabelsAdded("c", "t", setOf("STARRED")),
            HistoryChange.Deleted("gone", "t"),
        )
        assertEquals(mapOf("a" to setOf("UNREAD", "Label_1"), "b" to setOf("INBOX"), "c" to setOf("STARRED")), History.relabel(held, listed, since))
    }

    @Test
    fun `history JSON as Gmail sends it`() {
        val json = """
            {"history":[
              {"id":"101","messages":[{"id":"m1","threadId":"t1"}],"messagesAdded":[{"message":{"id":"m1","threadId":"t1","labelIds":["INBOX","UNREAD"]}}]},
              {"id":"102","labelsRemoved":[{"message":{"id":"m1","threadId":"t1","labelIds":["INBOX"]},"labelIds":["UNREAD"]}]},
              {"id":"103","labelsAdded":[{"message":{"id":"m0","threadId":"t0","labelIds":["TRASH"]},"labelIds":["TRASH"]}]},
              {"id":"104","messagesDeleted":[{"message":{"id":"m9","threadId":"t9"}}]}
            ],"historyId":"104","nextPageToken":"np"}
        """.trimIndent()
        val page = GmailClient.parseHistory(jacksonObjectMapper().readTree(json))
        assertEquals("104", page.historyId)
        assertEquals("np", page.nextPageToken)
        assertEquals(
            listOf(
                HistoryChange.Added("m1", "t1"),
                HistoryChange.LabelsRemoved("m1", "t1", setOf("UNREAD")),
                HistoryChange.LabelsAdded("m0", "t0", setOf("TRASH")),
                HistoryChange.Deleted("m9", "t9"),
            ),
            page.changes,
        )
        // An empty page (nothing changed) has no history field at all.
        assertTrue(GmailClient.parseHistory(jacksonObjectMapper().readTree("""{"historyId":"104"}""")).changes.isEmpty())
    }
}
