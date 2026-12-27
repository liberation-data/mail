package org.liberationdata.mail.sync

/*
 * Where an account's sync has got to, kept on its Account node so that a sync stopped at any point carries on where
 * it was when run again:
 *
 *   New ──begin──▶ Listing(pageToken) ──last page──▶ Fetching ──all fetched──▶ Ready(historyId) ──history──▶ Ready
 *                        ▲    │ page                                             │
 *                        └────┘                                                  └─ history too old ─▶ New
 *
 * At its last page the listing goes once more from the first if messages went meanwhile, or would be deleted here as no
 * longer listed: one may only have moved between two pages (LIST_TIMES in SyncEngine).
 *
 * The first sync takes the mailbox's historyId before it lists anything, and the changes are asked for from that one
 * on, so a change made while the first sync runs isn't missed. Listing saves every page's message ids as stubs with the
 * next page's token; fetching takes the stubs not yet fetched, newest first, so a stopped fetch loses nothing but the
 * batch in flight.
 *
 * The newest mail doesn't wait for all that (#210): with each of a listing's first two pages (NEWEST_PAGES in SyncEngine)
 * come the headers of those on it that aren't here, before the next page.
 *
 *   | a page of the first two | what happens                                                                         |
 *   |-------------------------|--------------------------------------------------------------------------------------|
 *   | all of it is here       | nothing more: the next page                                                          |
 *   | some isn't              | a look, so that what came since the listing began is told of; then their headers, 25 |
 *   |                         | at a time, with a look between two batches when one is due; then the next page       |
 *   | stopped, failed         | its token isn't saved yet: it is listed again, and only what isn't here is fetched   |
 *   | one isn't there (404)   | as while Fetching: its stub goes, and it is asked for again ([NotYet])               |
 *   | listed once more        | the same, and nearly always all of it is here by then                                |
 *
 * What is new is looked for meanwhile too (#200), between pages and batches and on the same thread. `startHistoryId`
 * names the listing and stays; `historyId` is how far the changes have been applied, and moves on. Every state has it but New.
 *
 *   | while           | look                          | history too old            | stopped, offline, crashed      |
 *   |-----------------|-------------------------------|----------------------------|--------------------------------|
 *   | Listing         | as the run begins, before the | New: listed again, what is | the page and historyId saved   |
 *   |                 | newest headers, then when due,| fetched stays              | last; looks first when it goes |
 *   |                 | between two pages or batches  |                            |                                |
 *   | Fetching        | as it begins (before any      | the same                   | on. A look cut short is made   |
 *   |                 | header), then when due: the   |                            | again from where it began, and |
 *   |                 | batch is cut short for it     |                            | what it brought isn't new again|
 *   | Ready           | every round                   | the same                   | the same                       |
 *
 *   | change found    | message fetched    | a stub, or not listed yet (Listing, Fetching)      | not stored (Ready) |
 *   |-----------------|--------------------|----------------------------------------------------|--------------------|
 *   | added           | nothing: a look    | fetched now, and told as arrived                   | the same           |
 *   |                 | brought it before  |                                                    |                    |
 *   | added, and not  | -                  | asked for again at the next two ([NotYet])         | the same           |
 *   | there (404)     |                    |                                                    |                    |
 *   | labels changed  | applied            | nothing: its headers, fetched later, say it        | fetched            |
 *   | deleted         | deleted            | its stub goes (one listed after all is found gone) | nothing            |
 *
 * Mail already here when a listing begins (`relabel`: the history was too old, in a first sync or long after; or signing
 * out stopped partway, and the account was signed in to again, #678) was last in
 * step before a gap, so its labels are read again (#207), by listing who has each label Mail shows something by:
 *
 *   | while `relabel`        | what happens                                                                       |
 *   |------------------------|------------------------------------------------------------------------------------|
 *   | Listing                | nothing yet: old labels show, looks go on. The newest come with theirs from Gmail  |
 *   | Fetching begins        | a look; each label listed, and again if lost by some; the history from `startHistoryId` on replayed over the   |
 *   |                        | lists; what differs written in batches; `relabel` off; then the headers             |
 *   | changed elsewhere      | in that history, or in the next look's, as `historyId` hasn't moved                 |
 *   | changed here meanwhile | left alone: its labels were read from Gmail after the change                       |
 *   | arrived or deleted     | left alone: read since, or a look's                                                |
 *   | stopped, failed        | `relabel` stays: done again from the first label                                   |
 *   | history too old        | New: listed again                                                                  |
 *
 * History too old again, from the id the new listing began with: no third listing in that run. The old mail goes on
 * coming, each look is tried and passed over until one works, and if none does the sync fails once it is here, at its
 * first round as Ready.
 *
 * As fetching begins with a look, also the newest pages', a message that came since the listing began is never fetched as a stub: only a look
 * brings it, so each is told of once, and none that the listing alone found.
 */
sealed interface SyncState {
    val name: String

    data object New : SyncState {
        override val name = "new"
    }

    /** A first sync, or one begun again: which listing it is, and how far the changes since have been applied. */
    sealed interface Under : SyncState {
        val startHistoryId: String
        val historyId: String
        /** Mail was here before this listing, its labels last known from before a gap in the history: read again once all is listed. */
        val relabel: Boolean
    }

    data class Listing(override val startHistoryId: String, val pageToken: String?, val listed: Long, override val historyId: String = startHistoryId, override val relabel: Boolean = false) : Under {
        override val name = "listing"
    }

    data class Fetching(override val startHistoryId: String, val listed: Long, override val historyId: String = startHistoryId, override val relabel: Boolean = false) : Under {
        override val name = "fetching"
    }

    data class Ready(val historyId: String) : SyncState {
        override val name = "ready"
    }

    companion object {
        /** The state as the Account node holds it. Anything unreadable is New: a full sync matches what is there. */
        fun of(phase: String?, startHistoryId: String?, pageToken: String?, listed: Long?, historyId: String?, relabel: Boolean? = null): SyncState =
            when (phase) {
                // A historyId older than the listing is an older Mail's, from before it: the changes start with the listing.
                "listing" -> if (startHistoryId != null) Listing(startHistoryId, pageToken, listed ?: 0, SyncSteps.newer(startHistoryId, historyId ?: startHistoryId), relabel == true) else New
                "fetching" -> if (startHistoryId != null) Fetching(startHistoryId, listed ?: 0, SyncSteps.newer(startHistoryId, historyId ?: startHistoryId), relabel == true) else New
                "ready" -> if (historyId != null) Ready(historyId) else New
                else -> New
            }
    }
}

/** The transitions. Each returns the next state, or throws for one that makes no sense where the sync is. */
object SyncSteps {
    /** [holds]: there is fetched mail here already. */
    fun begin(state: SyncState, mailboxHistoryId: String, holds: Boolean = false): SyncState.Listing = when (state) {
        is SyncState.New -> SyncState.Listing(mailboxHistoryId, null, 0, relabel = holds)
        else -> error("A first sync begins from New, not ${state.name}")
    }

    fun listedPage(state: SyncState, count: Int, nextPageToken: String?): SyncState = when (state) {
        is SyncState.Listing ->
            if (nextPageToken == null) SyncState.Fetching(state.startHistoryId, state.listed + count, state.historyId, state.relabel)
            else state.copy(pageToken = nextPageToken, listed = state.listed + count)
        else -> error("A page is listed while Listing, not ${state.name}")
    }

    /** The listing once more from its first page, what it has seen kept as seen: something may have moved past its pages. */
    fun listAgain(state: SyncState.Fetching) = SyncState.Listing(state.startHistoryId, null, 0, state.historyId, state.relabel)

    /** The labels of what was here before the listing are as Gmail has them. */
    fun relabelled(state: SyncState.Fetching): SyncState.Fetching = state.copy(relabel = false)

    fun fetchedAll(state: SyncState): SyncState.Ready = when (state) {
        is SyncState.Fetching -> SyncState.Ready(state.historyId)
        else -> error("Fetching ends from Fetching, not ${state.name}")
    }

    /** Every change up to [historyId] is applied. An older id than the one held is kept. */
    fun appliedHistory(state: SyncState, historyId: String): SyncState = when (state) {
        is SyncState.Ready -> SyncState.Ready(newer(state.historyId, historyId))
        is SyncState.Listing -> state.copy(historyId = newer(state.historyId, historyId))
        is SyncState.Fetching -> state.copy(historyId = newer(state.historyId, historyId))
        is SyncState.New -> error("History is applied once a listing has begun, not ${state.name}")
    }

    /** Gmail no longer has history from the id held: sync everything again, matching what is stored. */
    fun historyExpired(state: SyncState): SyncState = SyncState.New

    /** Gmail's historyIds are increasing decimal numbers, too long for some JSON readers, so kept as text. */
    fun newer(a: String, b: String): String {
        val x = a.toBigIntegerOrNull() ?: return b
        val y = b.toBigIntegerOrNull() ?: return a
        return if (y > x) b else a
    }
}
