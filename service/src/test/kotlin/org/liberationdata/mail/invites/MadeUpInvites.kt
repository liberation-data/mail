package org.liberationdata.mail.invites

/*
 * Invitations in the shapes Google Calendar, Outlook (Exchange) and Apple's Calendar send, made up from their public
 * examples: no real people, addresses or meetings. CRLF line ends and folds where those apps put them.
 */
object MadeUpInvites {
    private fun crlf(s: String) = s.trimIndent().replace("\n", "\r\n") + "\r\n"

    /** Google Calendar: a zone by IANA name with its VTIMEZONE, a Meet link, the organiser among the guests, folded lines. */
    val google = crlf(
        """
        BEGIN:VCALENDAR
        PRODID:-//Google Inc//Google Calendar 70.9054//EN
        VERSION:2.0
        CALSCALE:GREGORIAN
        METHOD:REQUEST
        BEGIN:VTIMEZONE
        TZID:Australia/Sydney
        X-LIC-LOCATION:Australia/Sydney
        BEGIN:STANDARD
        TZOFFSETFROM:+1100
        TZOFFSETTO:+1000
        TZNAME:AEST
        DTSTART:19700405T030000
        RRULE:FREQ=YEARLY;BYMONTH=4;BYDAY=1SU
        END:STANDARD
        BEGIN:DAYLIGHT
        TZOFFSETFROM:+1000
        TZOFFSETTO:+1100
        TZNAME:AEDT
        DTSTART:19701004T020000
        RRULE:FREQ=YEARLY;BYMONTH=10;BYDAY=1SU
        END:DAYLIGHT
        END:VTIMEZONE
        BEGIN:VEVENT
        DTSTART;TZID=Australia/Sydney:20261222T080000
        DTEND;TZID=Australia/Sydney:20261222T090000
        DTSTAMP:20261221T020000Z
        ORGANIZER;CN=Grace Hopper:mailto:grace.hopper@example.com
        UID:7kq2bc1vd3s0example@google.com
        ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED;RSVP=TRUE
         ;CN=Grace Hopper;X-NUM-GUESTS=0:mailto:grace.hopper@example.com
        ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=
         TRUE;CN=Ada Lovelace;X-NUM-GUESTS=0:mailto:ada.lovelace@example.org
        ATTENDEE;CUTYPE=INDIVIDUAL;ROLE=OPT-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=
         TRUE;CN=bo@example.net;X-NUM-GUESTS=0:mailto:bo@example.net
        X-GOOGLE-CONFERENCE:https://meet.google.com/abc-defg-hij
        CREATED:20261221T015900Z
        DESCRIPTION:-::~:~::~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~
         :~:~:~:~:~:~:~:~::~:~::-\nJoin with Google Meet: https://meet.google.com/ab
         c-defg-hij\n\nLearn more about Meet at: https://support.google.com/a/users/
         answer/9282720\n\n-::~:~::~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:~:
         ~:~:~:~:~:~:~:~:~:~:~::~:~::-
        LAST-MODIFIED:20261221T020000Z
        LOCATION:
        SEQUENCE:0
        STATUS:CONFIRMED
        SUMMARY:Planning
        TRANSP:OPAQUE
        END:VEVENT
        END:VCALENDAR
        """,
    )

    /** Outlook through Exchange: a Windows zone name only its VTIMEZONE explains, a Teams link in the description, SEQUENCE 2. */
    val outlook = crlf(
        """
        BEGIN:VCALENDAR
        METHOD:REQUEST
        PRODID:Microsoft Exchange Server 2010
        VERSION:2.0
        BEGIN:VTIMEZONE
        TZID:W. Europe Standard Time
        BEGIN:STANDARD
        DTSTART:16010101T030000
        TZOFFSETFROM:+0200
        TZOFFSETTO:+0100
        RRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=-1SU;BYMONTH=10
        END:STANDARD
        BEGIN:DAYLIGHT
        DTSTART:16010101T020000
        TZOFFSETFROM:+0100
        TZOFFSETTO:+0200
        RRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=-1SU;BYMONTH=3
        END:DAYLIGHT
        END:VTIMEZONE
        BEGIN:VEVENT
        ORGANIZER;CN=Grace Hopper:mailto:grace@contoso.example
        ATTENDEE;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=TRUE;CN=Ada Lovela
         ce:mailto:Ada@Example.org
        DESCRIPTION;LANGUAGE=en-US:\n_______________________________________________
         _________________________________\nMicrosoft Teams meeting\nJoin: https://
         teams.microsoft.com/l/meetup-join/19%3ameeting_madeup%40thread.v2/0?context
         =%7b%7d\nMeeting ID: 000 000 000\n____________________________________\n
        UID:040000008200E00074C5B7101A82E0080000000050E1F5C9A2E5DA01000000000000000
         010000000A1B2C3D4E5F60718293A4B5C6D7E8F90
        SUMMARY;LANGUAGE=en-US:Quarterly review
        DTSTART;TZID=W. Europe Standard Time:20260715T140000
        DTEND;TZID=W. Europe Standard Time:20260715T150000
        CLASS:PUBLIC
        PRIORITY:5
        DTSTAMP:20260701T090000Z
        TRANSP:OPAQUE
        STATUS:CONFIRMED
        SEQUENCE:2
        LOCATION;LANGUAGE=en-US:Microsoft Teams Meeting
        X-MICROSOFT-CDO-APPT-SEQUENCE:2
        X-MICROSOFT-CDO-OWNERAPPTID:2112345678
        X-MICROSOFT-CDO-BUSYSTATUS:TENTATIVE
        X-MICROSOFT-CDO-IMPORTANCE:1
        BEGIN:VALARM
        DESCRIPTION:REMINDER
        TRIGGER;RELATED=START:-PT15M
        ACTION:DISPLAY
        END:VALARM
        END:VEVENT
        END:VCALENDAR
        """,
    )

    /** Apple's Calendar (iCloud): an all-day event over two days, a quoted name with a comma, a place over two lines. */
    val apple = crlf(
        """
        BEGIN:VCALENDAR
        METHOD:REQUEST
        PRODID:-//Apple Inc.//iPhone 17.0//EN
        VERSION:2.0
        CALSCALE:GREGORIAN
        BEGIN:VEVENT
        ATTENDEE;CN="Lovelace, Ada";CUTYPE=INDIVIDUAL;EMAIL="ada@example.org";PARTS
         TAT=NEEDS-ACTION;ROLE=REQ-PARTICIPANT;RSVP=TRUE:mailto:ada@example.org
        ATTENDEE;CN=Grace Hopper;CUTYPE=INDIVIDUAL;EMAIL="grace@icloud.example";PAR
         TSTAT=ACCEPTED;ROLE=CHAIR:mailto:grace@icloud.example
        CREATED:20261210T050000Z
        DTEND;VALUE=DATE:20261228
        DTSTAMP:20261210T050100Z
        DTSTART;VALUE=DATE:20261226
        LAST-MODIFIED:20261210T050000Z
        LOCATION:Bradfield Park\nKirribilli
        ORGANIZER;CN=Grace Hopper;EMAIL="grace@icloud.example":mailto:grace@icloud
         .example
        SEQUENCE:1
        SUMMARY:Boxing Day picnic\, bring a plate
        TRANSP:TRANSPARENT
        UID:2F4A1C9E-7B3D-4E5F-9A8B-1C2D3E4F5A6B
        URL;VALUE=URI:
        X-APPLE-TRAVEL-ADVISORY-BEHAVIOR:AUTOMATIC
        END:VEVENT
        END:VCALENDAR
        """,
    )

    /** Google's cancellation of [google]: METHOD:CANCEL, a higher SEQUENCE. */
    val googleCancel = google.replace("METHOD:REQUEST", "METHOD:CANCEL").replace("SEQUENCE:0", "SEQUENCE:2").replace("STATUS:CONFIRMED", "STATUS:CANCELLED")

    /** Google's update of [google]: an hour later, SEQUENCE 1, Ada's answer reset. */
    val googleUpdate = google.replace("T080000", "T090000").replace("DTEND;TZID=Australia/Sydney:20261222T090000", "DTEND;TZID=Australia/Sydney:20261222T100000").replace("SEQUENCE:0", "SEQUENCE:1")

    /** One instance of a weekly series, moved: RECURRENCE-ID at a zone, a series event beside it. */
    val instance = crlf(
        """
        BEGIN:VCALENDAR
        PRODID:-//Google Inc//Google Calendar 70.9054//EN
        VERSION:2.0
        METHOD:REQUEST
        BEGIN:VEVENT
        DTSTART;TZID=Europe/London:20270105T093000
        DTEND;TZID=Europe/London:20270105T100000
        RECURRENCE-ID;TZID=Europe/London:20270104T093000
        ORGANIZER;CN=Grace Hopper:mailto:grace.hopper@example.com
        UID:weekly-madeup@google.com
        ATTENDEE;PARTSTAT=ACCEPTED;CN=Ada Lovelace:mailto:ada.lovelace@example.org
        SEQUENCE:3
        SUMMARY:Stand-up (moved)
        END:VEVENT
        END:VCALENDAR
        """,
    )
}
