package org.liberationdata.mail.sync

/*
 * Gmail's history, from the last historyId on, as what to do to the store. Records come oldest first; each holds any
 * of messagesAdded, messagesDeleted, labelsAdded and labelsRemoved. The plan is the net effect: a message added and
 * deleted since is only deleted, a label change to a message that will be fetched anyway is left to the fetch (which
 * reads its labels as they are now), and label changes to a stored message are kept in order, to apply to the labels
 * the store holds. Those may be newer than some of the changes already: in the end each label is as its last change
 * left it all the same.
 */

/** One change to a message, as a history record names it. */
sealed interface HistoryChange {
    val messageId: String
    val threadId: String

    data class Added(override val messageId: String, override val threadId: String) : HistoryChange
    data class Deleted(override val messageId: String, override val threadId: String) : HistoryChange
    data class LabelsAdded(override val messageId: String, override val threadId: String, val labelIds: Set<String>) : HistoryChange
    data class LabelsRemoved(override val messageId: String, override val threadId: String, val labelIds: Set<String>) : HistoryChange
}

data class LabelEdit(val add: Set<String>, val remove: Set<String>)

data class HistoryPlan(
    /** Messages to fetch (new, or changed and not stored), by provider id. */
    val fetch: Set<String>,
    /** Messages to delete from the store. */
    val delete: Set<String>,
    /** Label changes to apply, in order, to messages the store holds. */
    val labels: Map<String, List<LabelEdit>>,
    /** Every thread a change touched (provider ids), whose summary is to be worked out again. */
    val threads: Set<String>,
) {
    val isEmpty: Boolean get() = fetch.isEmpty() && delete.isEmpty() && labels.isEmpty()
}

object History {

    /**
     * The plan for [changes], oldest first; [stored] says whether the store holds a message (by provider id), fetched.
     * [toCome]: a first sync is still fetching, so a message changed and not stored is fetched by it, as it is by then.
     */
    fun plan(changes: List<HistoryChange>, toCome: Boolean = false, stored: (String) -> Boolean): HistoryPlan {
        val fetch = LinkedHashSet<String>()
        val delete = LinkedHashSet<String>()
        val labels = LinkedHashMap<String, MutableList<LabelEdit>>()
        val threads = LinkedHashSet<String>()
        for (c in changes) {
            threads += c.threadId
            val id = c.messageId
            when (c) {
                is HistoryChange.Added -> {
                    // Brought by a round that was cut short after it, and told of then.
                    if (id !in delete && stored(id)) continue
                    delete -= id
                    labels -= id
                    fetch += id
                }
                is HistoryChange.Deleted -> {
                    fetch -= id
                    labels -= id
                    delete += id
                }
                is HistoryChange.LabelsAdded, is HistoryChange.LabelsRemoved -> {
                    if (id in delete || id in fetch) continue
                    if (!stored(id)) {
                        if (!toCome) fetch += id
                        continue
                    }
                    val edit = if (c is HistoryChange.LabelsAdded) LabelEdit(c.labelIds, emptySet())
                    else LabelEdit(emptySet(), (c as HistoryChange.LabelsRemoved).labelIds)
                    labels.getOrPut(id) { mutableListOf() } += edit
                }
            }
        }
        return HistoryPlan(fetch, delete, labels, threads)
    }

    /**
     * The labels of messages already here after a while Gmail's history doesn't cover, by provider id. [held]: as they are
     * here. [listed]: who has each label, as Gmail listed them one after another. [since]: the history from before the
     * first of those lists until after the last, which puts right whatever changed meanwhile, or was listed late.
     * A label not listed is left as it is here. Those added since are left out, as they were read since then and the
     * lists may not have them yet; and those deleted.
     */
    fun relabel(held: Map<String, Set<String>>, listed: Map<String, Set<String>>, since: List<HistoryChange>): Map<String, Set<String>> {
        val leave = since.filter { it is HistoryChange.Added || it is HistoryChange.Deleted }.map { it.messageId }.toSet()
        val edits = plan(since) { true }.labels
        return held.filterKeys { it !in leave }.mapValues { (id, labels) ->
            applyLabels(labels - listed.keys + listed.filterValues { id in it }.keys, edits[id].orEmpty())
        }
    }

    /** [current] with [edits] applied in order. */
    fun applyLabels(current: Set<String>, edits: List<LabelEdit>): Set<String> =
        edits.fold(current) { acc, e -> (acc + e.add) - e.remove }
}
