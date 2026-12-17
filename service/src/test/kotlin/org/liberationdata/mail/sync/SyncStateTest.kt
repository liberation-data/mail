package org.liberationdata.mail.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SyncStateTest {
    @Test
    fun `a first sync, page by page, then ready from the historyId it began at`() {
        var s: SyncState = SyncState.New
        s = SyncSteps.begin(s, "1000")
        assertEquals(SyncState.Listing("1000", null, 0), s)
        s = SyncSteps.listedPage(s, 500, "p2")
        assertEquals(SyncState.Listing("1000", "p2", 500), s)
        s = SyncSteps.listedPage(s, 120, null)
        assertEquals(SyncState.Fetching("1000", 620), s)
        s = SyncSteps.fetchedAll(s)
        // Incremental sync starts where the first sync began, so a change made during it is not missed.
        assertEquals(SyncState.Ready("1000"), s)
        assertEquals(SyncState.Ready("1200"), SyncSteps.appliedHistory(s, "1200"))
    }

    @Test
    fun `stored state resumes where it was`() {
        assertEquals(SyncState.Listing("1000", "p7", 3000), SyncState.of("listing", "1000", "p7", 3000, null))
        assertEquals(SyncState.Fetching("1000", 30210), SyncState.of("fetching", "1000", null, 30210, null))
        assertEquals(SyncState.Ready("2000"), SyncState.of("ready", "1000", null, 30210, "2000"))
        // Anything incomplete starts again, matching what is stored.
        assertEquals(SyncState.New, SyncState.of(null, null, null, null, null))
        assertEquals(SyncState.New, SyncState.of("listing", null, "p7", 3000, null))
        assertEquals(SyncState.New, SyncState.of("ready", "1000", null, null, null))
        assertEquals(SyncState.New, SyncState.of("bogus", "1000", null, null, "1"))
    }

    @Test
    fun `history ids compare as numbers, and expiry starts over`() {
        assertEquals("10000", SyncSteps.newer("9999", "10000"))
        assertEquals("10000", SyncSteps.newer("10000", "9999"))
        assertEquals("123456789012345678901", SyncSteps.newer("123456789012345678900", "123456789012345678901"))
        assertEquals(SyncState.Ready("5"), SyncSteps.appliedHistory(SyncState.Ready("5"), "4"))
        assertEquals(SyncState.New, SyncSteps.historyExpired(SyncState.Ready("5")))
    }

    @Test
    fun `steps out of order are refused`() {
        assertFailsWith<IllegalStateException> { SyncSteps.begin(SyncState.Ready("1"), "2") }
        assertFailsWith<IllegalStateException> { SyncSteps.listedPage(SyncState.New, 1, null) }
        assertFailsWith<IllegalStateException> { SyncSteps.fetchedAll(SyncState.Listing("1", null, 0)) }
        assertFailsWith<IllegalStateException> { SyncSteps.appliedHistory(SyncState.Fetching("1", 0), "2") }
    }
}
