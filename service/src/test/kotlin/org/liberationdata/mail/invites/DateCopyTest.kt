package org.liberationdata.mail.invites

import org.junit.jupiter.api.Test
import org.liberationdata.mail.invites.DateCopy.Date
import org.liberationdata.mail.invites.DateCopy.Date.OF_SERIES
import org.liberationdata.mail.invites.DateCopy.Date.OFF
import org.liberationdata.mail.invites.DateCopy.Date.OWN
import org.liberationdata.mail.invites.DateCopy.Version
import org.liberationdata.mail.invites.DateCopy.Version.BEFORE
import org.liberationdata.mail.invites.DateCopy.Version.LAST
import org.liberationdata.mail.invites.DateCopy.Version.SINCE
import org.liberationdata.mail.invites.DateCopy.Version.UNKNOWN
import kotlin.test.assertEquals

/** What a copy in Sent of one date's change says ([DateCopy.says]), whole: each case is in one row, and only one. */
class DateCopyTest {
    /** Null: whatever it is. */
    private data class Row(val cancel: Boolean?, val date: Date, val version: Version?, val invited: Boolean?, val same: Boolean?, val says: DateCopy)

    private val rows = listOf(
        // An invitation or a cancellation, the date off.
        Row(null, OFF, null, null, null, DateCopy.CANCELLED),
        // An invitation. The date is as all the others are again: by a version of the whole.
        Row(false, OF_SERIES, BEFORE, null, null, DateCopy.WHOLE_CHANGED),
        Row(false, OF_SERIES, LAST, null, null, DateCopy.WHOLE_CHANGED),
        Row(false, OF_SERIES, SINCE, null, null, DateCopy.WHOLE_CHANGED),
        Row(false, OF_SERIES, UNKNOWN, null, null, DateCopy.AS_SENT),
        // The date is changed on its own.
        Row(false, OWN, BEFORE, null, true, DateCopy.CURRENT),
        Row(false, OWN, BEFORE, null, false, DateCopy.DATE_CHANGED),
        Row(false, OWN, LAST, null, null, DateCopy.CURRENT),
        Row(false, OWN, SINCE, null, true, DateCopy.CURRENT),
        Row(false, OWN, SINCE, null, false, DateCopy.WHOLE_CHANGED),
        Row(false, OWN, UNKNOWN, null, null, DateCopy.CURRENT),
        // A cancellation, the date on, those it went to not invited to it.
        Row(true, OF_SERIES, BEFORE, false, null, DateCopy.TAKEN_OFF),
        Row(true, OF_SERIES, LAST, false, null, DateCopy.TAKEN_OFF),
        Row(true, OF_SERIES, SINCE, false, null, DateCopy.TAKEN_OFF),
        Row(true, OF_SERIES, UNKNOWN, null, null, DateCopy.AS_SENT),
        Row(true, OWN, BEFORE, false, null, DateCopy.TAKEN_OFF),
        Row(true, OWN, LAST, false, null, DateCopy.TAKEN_OFF),
        Row(true, OWN, SINCE, false, null, DateCopy.TAKEN_OFF),
        Row(true, OWN, UNKNOWN, null, null, DateCopy.AS_SENT),
        // They are again: never "Cancelled".
        Row(true, OF_SERIES, BEFORE, true, null, DateCopy.WHOLE_CHANGED),
        Row(true, OF_SERIES, LAST, true, null, DateCopy.WHOLE_CHANGED),
        Row(true, OF_SERIES, SINCE, true, null, DateCopy.WHOLE_CHANGED),
        Row(true, OWN, BEFORE, true, null, DateCopy.DATE_CHANGED),
        Row(true, OWN, LAST, true, null, DateCopy.WHOLE_CHANGED),
        Row(true, OWN, SINCE, true, null, DateCopy.WHOLE_CHANGED),
    )

    @Test
    fun `every case is in one row, and says what it has`() {
        val either = listOf(false, true)
        for (cancel in either) for (date in Date.entries) for (version in Version.entries) for (invited in either) for (same in either) {
            val case = "cancel $cancel, $date, $version, invited $invited, same $same"
            val row = rows.filter { (it.cancel ?: cancel) == cancel && it.date == date && (it.version ?: version) == version && (it.invited ?: invited) == invited && (it.same ?: same) == same }
            assertEquals(1, row.size, case)
            assertEquals(row.single().says, DateCopy.says(cancel, date, version, invited, same), case)
        }
    }
}
