package org.liberationdata.mail.invites

import org.liberationdata.mail.gmail.Ids
import java.util.Locale

/**
 * Providers that put the invitations an account gets in a calendar of their own, without being asked (#289): Google
 * (Google Calendar's "Add invitations to my calendar", on unless turned off) and Microsoft (Exchange and Outlook.com
 * put a meeting request in the calendar as it comes). The person's calendar app may show that calendar, so Mail hands
 * it no second copy. By the account's provider: Gmail's API, Microsoft Graph, or an IMAP account on their servers.
 */
object ProviderCalendar {
    private val GOOGLE_IMAP = setOf("imap.gmail.com", "imap.googlemail.com")
    private val MICROSOFT_IMAP = setOf("outlook.office365.com", "imap-mail.outlook.com", "outlook.live.com")

    /** Whether [account]'s provider adds invitations to its own calendar; [imapHost], an IMAP account's server. */
    fun adds(account: String, imapHost: String? = null): Boolean = when (Ids.providerOf(account)) {
        "gmail", "microsoft" -> true
        else -> imapHost?.trim()?.lowercase(Locale.ROOT)?.removeSuffix(".")?.let { it in GOOGLE_IMAP || it in MICROSOFT_IMAP } == true
    }
}
