package org.liberationdata.mail.sync

/*
 * Where an account's sync has got to, kept on its Account node so that a sync stopped at any point carries on where
 * it was when run again:
 *
 *   New ──begin──▶ Listing(pageToken) ──last page──▶ Fetching ──all fetched──▶ Ready(historyId) ──history──▶ Ready
 *                        ▲    │ page                                             │
 *                        └────┘                                                  └─ history too old ─▶ New
 *
 * The first sync takes the mailbox's historyId before it lists anything, and the changes are asked for from that one
 * on, so a change made while the first sync runs isn't missed. Listing saves every page's message ids as stubs with the
 * next page's token; fetching takes the stubs not yet fetched, newest first, so a stopped fetch loses nothing but the
 * batch in flight.
 *
 * What is new is looked for meanwhile too (#200), between pages and batches and on the same thread. `startHistoryId`
 * names the listing and stays; `historyId` is how far the changes have been applied, and moves on. Every state has it but New.
 *
 *   | while           | look                          | history too old            | stopped, offline, crashed      |
 *   |-----------------|-------------------------------|----------------------------|--------------------------------|
 *   | Listing         | as the run begins, then when  | New: listed again, what is | the page and historyId saved   |
 *   |                 | due, between two pages        | fetched stays              | last; looks first when it goes |
 *   | Fetching        | as it begins (before any      | the same                   | on. A look cut short is made   |
 *   |                 | header), then when due: the   |                            | again from where it began, and |
 *   |                 | batch is cut short for it     |                            | what it brought isn't new again|
 *   | Ready           | every round                   | the same                   | the same                       |
 *
 *   | change found    | message fetched    | a stub, or not listed yet (Listing, Fetching)      | not stored (Ready) |
 *   |-----------------|--------------------|----------------------------------------------------|--------------------|
 *   | added           | nothing: a look    | fetched now, and told as arrived                   | the same           |
 *   |                 | brought it before  |                                                    |                    |
 *   | labels changed  | applied            | nothing: its headers, fetched later, say it        | fetched            |
 *   | deleted         | deleted            | its stub goes (one listed after all is found gone) | nothing            |
 *
 * History too old again, from the id the new listing began with: no third listing in that run. The old mail goes on
 * coming, each look is tried and passed over until one works, and if none does the sync fails once it is here, at its
 * first round as Ready.
 *
 * As fetching begins with a look, a message that came since the listing began is never fetched as a stub: only a look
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
    }

    data class Listing(override val startHistoryId: String, val pageToken: String?, val listed: Long, override val historyId: String = startHistoryId) : Under {
        override val name = "listing"
    }

    data class Fetching(override val startHistoryId: String, val listed: Long, override val historyId: String = startHistoryId) : Under {
        override val name = "fetching"
    }

    data class Ready(val historyId: String) : SyncState {
        override val name = "ready"
    }

    companion object {
        /** The state as the Account node holds it. Anything unreadable is New: a full sync matches what is there. */
        fun of(phase: String?, startHistoryId: String?, pageToken: String?, listed: Long?, historyId: String?): SyncState =
            when (phase) {
                // A historyId older than the listing is an older Mail's, from before it: the changes start with the listing.
                "listing" -> if (startHistoryId != null) Listing(startHistoryId, pageToken, listed ?: 0, SyncSteps.newer(startHistoryId, historyId ?: startHistoryId)) else New
                "fetching" -> if (startHistoryId != null) Fetching(startHistoryId, listed ?: 0, SyncSteps.newer(startHistoryId, historyId ?: startHistoryId)) else New
                "ready" -> if (historyId != null) Ready(historyId) else New
                else -> New
            }
    }
}

/** The transitions. Each returns the next state, or throws for one that makes no sense where the sync is. */
object SyncSteps {
    fun begin(state: SyncState, mailboxHistoryId: String): SyncState.Listing = when (state) {
        is SyncState.New -> SyncState.Listing(mailboxHistoryId, null, 0)
        else -> error("A first sync begins from New, not ${state.name}")
    }

    fun listedPage(state: SyncState, count: Int, nextPageToken: String?): SyncState = when (state) {
        is SyncState.Listing ->
            if (nextPageToken == null) SyncState.Fetching(state.startHistoryId, state.listed + count, state.historyId)
            else state.copy(pageToken = nextPageToken, listed = state.listed + count)
        else -> error("A page is listed while Listing, not ${state.name}")
    }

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
