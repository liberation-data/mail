package org.liberationdata.mail.invites

/**
 * What the banner says over a copy in Sent of one date's own change or cancellation (#567, #619), decided in one place from what the copy
 * is and what the event is now ([says]). An invitation and a cancellation are judged apart: a date's cancellation may be one guest's
 * alone, the date going on for the others. DateCopyTest has every case.
 */
enum class DateCopy {
    /** The date, or the event, is off. */
    CANCELLED,
    /** The date is on; those the copy went to aren't invited to it. */
    TAKEN_OFF,
    /** There is a newer mail about that date. */
    DATE_CHANGED,
    /** There is a newer invitation to all of it, which says what the date is. */
    WHOLE_CHANGED,
    /** It says what the date is: its guests and their answers are shown, and it can be changed there. */
    CURRENT,
    /** Mail doesn't know that it went (#301): shown as it says. */
    AS_SENT,
    ;

    /** The date as the event has it now: off, as all the others are, or changed on its own. */
    enum class Date { OFF, OF_SERIES, OWN }

    /** The copy's version: from before the date's own last change, that change, one of the event since, or one later than any known to have gone. */
    enum class Version { BEFORE, LAST, SINCE, UNKNOWN }

    companion object {
        /**
         * [cancel]: the copy is a cancellation, else an invitation. [invited]: someone a cancellation went to is a guest of the date now.
         * [same]: an invitation says all that the date is now, to everyone invited, whatever its version.
         */
        fun says(cancel: Boolean, date: Date, version: Version, invited: Boolean, same: Boolean): DateCopy = when {
            date == Date.OFF -> CANCELLED
            version == Version.UNKNOWN && (cancel || date == Date.OF_SERIES) -> AS_SENT
            cancel && !invited -> TAKEN_OFF
            !cancel && date == Date.OWN && (version == Version.LAST || version == Version.UNKNOWN || same) -> CURRENT
            date == Date.OWN && version == Version.BEFORE -> DATE_CHANGED
            else -> WHOLE_CHANGED
        }
    }
}
