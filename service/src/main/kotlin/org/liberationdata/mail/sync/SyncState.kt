package org.liberationdata.mail.sync

/*
 * Where an account's sync has got to, kept on its Account node so that a sync stopped at any point carries on where
 * it was when run again:
 *
 *   New ──begin──▶ Listing(pageToken) ──last page──▶ Fetching ──all fetched──▶ Ready(historyId) ──history──▶ Ready
 *                        ▲    │ page                                             │
 *                        └────┘                                                  └─ history too old ─▶ New
 *
 * The first sync takes the mailbox's historyId before it lists anything, and incremental sync starts from that one,
 * so a change made while the first sync ran is applied after it rather than missed. Listing saves every page's
 * message ids as stubs with the next page's token; fetching takes the stubs not yet fetched, newest first, so a
 * stopped fetch loses nothing but the batch in flight.
 */
sealed interface SyncState {
    val name: String

    data object New : SyncState {
        override val name = "new"
    }

    data class Listing(val startHistoryId: String, val pageToken: String?, val listed: Long) : SyncState {
        override val name = "listing"
    }

    data class Fetching(val startHistoryId: String, val listed: Long) : SyncState {
        override val name = "fetching"
    }

    data class Ready(val historyId: String) : SyncState {
        override val name = "ready"
    }

    companion object {
        /** The state as the Account node holds it. Anything unreadable is New: a full sync matches what is there. */
        fun of(phase: String?, startHistoryId: String?, pageToken: String?, listed: Long?, historyId: String?): SyncState =
            when (phase) {
                "listing" -> if (startHistoryId != null) Listing(startHistoryId, pageToken, listed ?: 0) else New
                "fetching" -> if (startHistoryId != null) Fetching(startHistoryId, listed ?: 0) else New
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
            if (nextPageToken == null) SyncState.Fetching(state.startHistoryId, state.listed + count)
            else SyncState.Listing(state.startHistoryId, nextPageToken, state.listed + count)
        else -> error("A page is listed while Listing, not ${state.name}")
    }

    fun fetchedAll(state: SyncState): SyncState.Ready = when (state) {
        is SyncState.Fetching -> SyncState.Ready(state.startHistoryId)
        else -> error("Fetching ends from Fetching, not ${state.name}")
    }

    /** Incremental sync applied every change up to [historyId]. An older id than the one held is kept. */
    fun appliedHistory(state: SyncState, historyId: String): SyncState.Ready = when (state) {
        is SyncState.Ready -> SyncState.Ready(newer(state.historyId, historyId))
        else -> error("History is applied once Ready, not ${state.name}")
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
