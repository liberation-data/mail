package org.liberationdata.mail.gmail

/**
 * The calls [GmailClient] makes and what each costs in Gmail's quota units, by method and format: the one place the
 * costs are kept. From Google's table, https://developers.google.com/workspace/gmail/api/reference/quota, as read on
 * 2026-12-20. Reading a message or a thread whole costs three times its metadata; `fields` changes no cost. An account
 * (a user of the project) has [UNITS_A_MINUTE], and a call that is refused counts against them too.
 */
enum class GmailCall(val units: Int) {
    PROFILE(1),
    LABELS_LIST(1),
    SEND_AS_LIST(1),
    HISTORY_LIST(2),

    MESSAGES_LIST(5),
    /** messages.get with format=metadata (or minimal). */
    MESSAGES_GET_METADATA(20),
    /** messages.get with format=full (or raw). */
    MESSAGES_GET_FULL(60),
    ATTACHMENTS_GET(20),
    MESSAGES_MODIFY(5),
    MESSAGES_TRASH(20),
    MESSAGES_UNTRASH(5),
    MESSAGES_SEND(100),

    /** threads.get with format=minimal (or metadata). */
    THREADS_GET_MINIMAL(40),
    /** threads.get with format=full: every message of it whole, for what two cost alone. */
    THREADS_GET_FULL(120),
    THREADS_MODIFY(10),
    THREADS_TRASH(20),
    THREADS_UNTRASH(10),

    DRAFTS_LIST(5),
    /** drafts.get with format=minimal (or metadata). */
    DRAFTS_GET_MINIMAL(20),
    DRAFTS_CREATE(10),
    DRAFTS_UPDATE(15),
    DRAFTS_DELETE(10),
    DRAFTS_SEND(100);

    companion object {
        /** What one account may use in a minute: "Per minute per user per project". */
        const val UNITS_A_MINUTE = 6_000
    }
}
