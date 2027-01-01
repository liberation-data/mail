package org.liberationdata.mail.store

/*
 * Gmail labels to the UI's places. The UI gives each thread one mailbox, so a thread's is worked out from its
 * messages: in the Inbox if any of them is; Drafts if all it has are drafts; Sent if all it has are mine (sent or
 * drafts), nothing received; Trash if every message is in the Trash; otherwise archived. Spam and Trash messages do
 * not count toward a thread's other places. A thread is listed in Sent (and Drafts) as well when any of its live
 * messages is sent (a draft): a thread I wrote in that got a reply is in the Inbox and in Sent, as in Gmail. Media is
 * every thread with a listed file, outside the Trash. Quiet is the UI's: an inbox thread whose newest inbox message Gmail put in
 * Promotions (a newsletter) or Social, Updates or Forums (a notification), unless a rule of the person's keeps it out ([QuietRule]).
 */

object Gmail {
    const val INBOX = "INBOX"
    const val SENT = "SENT"
    const val DRAFT = "DRAFT"
    const val TRASH = "TRASH"
    const val SPAM = "SPAM"
    const val STARRED = "STARRED"
    const val UNREAD = "UNREAD"
    const val PROMOTIONS = "CATEGORY_PROMOTIONS"
    const val UPDATES = "CATEGORY_UPDATES"
    val NOTIFICATIONS = setOf("CATEGORY_SOCIAL", UPDATES, "CATEGORY_FORUMS")
    /** Gmail's Primary tab: where a thread taken out of Quiet goes. */
    const val PERSONAL = "CATEGORY_PERSONAL"
    /** Every label a [Summary] is worked out from, so what decides where a thread shows and how. */
    val SHOWN = listOf(INBOX, UNREAD, STARRED, TRASH, SPAM, DRAFT, SENT, PROMOTIONS) + NOTIFICATIONS
}

enum class Place(val id: String) {
    INBOX("inbox"), QUIET("quiet"), FLAGGED("flagged"), SENT("sent"), DRAFTS("drafts"), ARCHIVE("archive"), TRASH("trash"), JUNK("spam"), MEDIA("media");

    companion object {
        fun of(id: String): Place? = entries.firstOrNull { it.id == id }
    }
}

/** What [summarise] reads of a message. */
data class MessageFacts(
    val id: String,
    val at: Long,
    val labelIds: Set<String>,
    val subject: String?,
    val fromEmail: String?,
    val fromName: String?,
    val toEmails: List<String>,
    val snippet: String?,
    val hasAttachments: Boolean,
)

data class Summary(
    val subject: String?,
    val mailbox: String,
    val inSent: Boolean,
    val inDrafts: Boolean,
    val quiet: String?,
    /** The [QuietRule] that keeps it out of Quiet, by its id. */
    val keptBy: String?,
    val unread: Boolean,
    val flagged: Boolean,
    val hasAttachments: Boolean,
    val messageCount: Int,
    val lastAt: Long,
    val latest: MessageFacts,
)

/** Not in the Trash or Spam: what counts toward a thread's places. */
fun MessageFacts.live(): Boolean = Gmail.TRASH !in labelIds && Gmail.SPAM !in labelIds

/** The one of a thread's [messages] that says whether it is in Quiet: its newest in the Inbox. */
fun sortedBy(messages: Collection<MessageFacts>): MessageFacts? =
    messages.filter { it.live() && Gmail.INBOX in it.labelIds }.maxWithOrNull(compareBy<MessageFacts> { it.at }.thenBy { it.id })

/** The quiet reason Gmail's category gives a message, or null. */
fun quietOf(labelIds: Set<String>): String? = when {
    Gmail.PROMOTIONS in labelIds -> "newsletter"
    labelIds.any { it in Gmail.NOTIFICATIONS } -> "notification"
    else -> null
}

/** The summary of a thread from its messages (any order), sorted by the [rules] over Quiet; null for a thread with none. */
fun summarise(messages: Collection<MessageFacts>, rules: List<QuietRule> = emptyList()): Summary? {
    if (messages.isEmpty()) return null
    val all = messages.sortedWith(compareBy<MessageFacts> { it.at }.thenBy { it.id })
    val live = all.filter { it.live() }
    val mailbox = when {
        live.isEmpty() -> if (all.any { Gmail.TRASH in it.labelIds }) "trash" else "spam"
        live.any { Gmail.INBOX in it.labelIds } -> "inbox"
        live.all { Gmail.DRAFT in it.labelIds } -> "drafts"
        live.all { Gmail.SENT in it.labelIds || Gmail.DRAFT in it.labelIds } -> "sent"
        else -> "archive"
    }
    // The messages the thread is shown with: the live ones, or for a thread only in the Trash (or Spam), all of them.
    val shown = live.ifEmpty { all }
    val quiet = sortedBy(live)?.let { Quiet.of(it.labelIds, it.fromEmail, it.subject, rules) } ?: Quiet(null)
    return Summary(
        subject = shown.firstNotNullOfOrNull { it.subject?.takeIf(String::isNotBlank) } ?: shown.first().subject,
        mailbox = mailbox,
        inSent = live.any { Gmail.SENT in it.labelIds },
        inDrafts = live.any { Gmail.DRAFT in it.labelIds },
        quiet = quiet.reason,
        keptBy = quiet.keptBy?.id,
        unread = shown.any { Gmail.UNREAD in it.labelIds },
        flagged = shown.any { Gmail.STARRED in it.labelIds },
        hasAttachments = shown.any { it.hasAttachments },
        messageCount = shown.size,
        lastAt = shown.last().at,
        latest = shown.last(),
    )
}

/** Whether a thread is listed in [place], as the UI's `threadsIn` decides. [placeWhere] says the same in Cypher. */
fun listedIn(
    place: Place,
    mailbox: String?,
    quiet: String?,
    flagged: Boolean,
    inSent: Boolean = mailbox == "sent",
    inDrafts: Boolean = mailbox == "drafts",
    hasAttachments: Boolean = false,
): Boolean = when (place) {
    Place.INBOX -> mailbox == "inbox" && quiet == null
    Place.QUIET -> mailbox == "inbox" && quiet != null
    Place.FLAGGED -> flagged && mailbox != "trash" && mailbox != "spam"
    Place.SENT -> inSent || mailbox == "sent"
    Place.DRAFTS -> inDrafts || mailbox == "drafts"
    Place.MEDIA -> hasAttachments && mailbox != "trash" && mailbox != "spam" && mailbox != null
    else -> mailbox == place.id
}

/** [listedIn] as a Cypher condition on the thread `t`. */
fun placeWhere(place: Place): String = when (place) {
    Place.INBOX -> "t.mailbox = 'inbox' AND t.quiet IS NULL"
    Place.QUIET -> "t.mailbox = 'inbox' AND t.quiet IS NOT NULL"
    Place.FLAGGED -> "t.flagged = true AND t.mailbox <> 'trash' AND t.mailbox <> 'spam'"
    Place.SENT -> "(t.inSent = true OR t.mailbox = 'sent')"
    Place.DRAFTS -> "(t.inDrafts = true OR t.mailbox = 'drafts')"
    Place.MEDIA -> "t.hasAttachments = true AND t.mailbox <> 'trash' AND t.mailbox <> 'spam'"
    else -> "t.mailbox = '${place.id}'"
}
