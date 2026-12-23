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
    fun `changes applied during a first sync are kept in its state, and it ends from the last of them`() {
        var s: SyncState = SyncState.Listing("1000", "p2", 500)
        s = SyncSteps.appliedHistory(s, "1040")
        assertEquals(SyncState.Listing("1000", "p2", 500, "1040"), s)
        s = SyncSteps.listedPage(s, 500, "p3")
        s = SyncSteps.listedPage(s, 20, null)
        assertEquals(SyncState.Fetching("1000", 1020, "1040"), s)
        s = SyncSteps.appliedHistory(s, "1100")
        assertEquals(SyncState.Ready("1100"), SyncSteps.fetchedAll(s))
        assertEquals(s, SyncState.of("fetching", "1000", null, 1020, "1100"))
        // As an older Mail left them: no historyId yet, or the one from before everything was listed again.
        assertEquals(SyncState.Fetching("1000", 1020), SyncState.of("fetching", "1000", null, 1020, null))
        assertEquals(SyncState.Listing("1000", "p2", 500), SyncState.of("listing", "1000", "p2", 500, "700"))
    }

    @Test
    fun `a listing over mail already here has its labels read again, whenever it is taken up, until that is done`() {
        var s: SyncState = SyncSteps.begin(SyncState.New, "1000", holds = true)
        s = SyncSteps.appliedHistory(SyncSteps.listedPage(s, 500, "p2"), "1040")
        assertEquals(s, SyncState.of("listing", "1000", "p2", 500, "1040", true))
        s = SyncSteps.listedPage(s, 20, null)
        assertEquals(SyncState.Fetching("1000", 520, "1040", relabel = true), s)
        assertEquals(s, SyncState.of("fetching", "1000", null, 520, "1040", true))
        assertEquals(SyncState.Fetching("1000", 520, "1040"), SyncSteps.relabelled(s as SyncState.Fetching))
        // Once more, as messages went meanwhile: the same listing, from its first page.
        assertEquals(SyncState.Listing("1000", null, 0, "1040", relabel = true), SyncSteps.listAgain(s))
    }

    @Test
    fun `messages not there yet are kept as text, those listed apart, and let go at the third time`() {
        val kept = NotYet().after(setOf("a")).plus(listOf("a", "b")).after(setOf("a", "b")).kept()
        assertEquals(listOf("2 a", "2 listed b"), kept)
        assertEquals(kept, NotYet.of(kept).kept())
        assertEquals(setOf("b"), NotYet.of(kept).listed)
        assertEquals(NotYet(), NotYet.of(kept).after(setOf("a", "b")))
        assertEquals(null, NotYet.of(null).kept())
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
        assertFailsWith<IllegalStateException> { SyncSteps.appliedHistory(SyncState.New, "2") }
    }
}
