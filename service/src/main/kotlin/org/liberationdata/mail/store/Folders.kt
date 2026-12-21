package org.liberationdata.mail.store

/*
 * The folders Mail syncs where a provider has folders, not labels: an IMAP server's, and a Microsoft account's through
 * Graph. Each provider finds its own folder for each role (IMAP by SPECIAL-USE, else by name: imap/ImapFolders.kt;
 * Graph by its well-known names: graph/GraphClient.kt), and a message's place in Mail is its folder's: Gmail-style
 * labels made from the folder and its read and flagged state, so the store, the lists and the counts work as they do
 * for Gmail. Other folders, the person's own, aren't synced.
 */

/** The folders Mail syncs, by role: [attribute] is IMAP's SPECIAL-USE, [names] IMAP's usual names, [graph] Graph's well-known name. */
enum class FolderRole(val id: String, val attribute: String?, val names: List<String>, val graph: String) {
    INBOX("inbox", null, listOf("INBOX"), "inbox"),
    SENT("sent", "\\Sent", listOf("Sent", "Sent Messages", "Sent Items", "Sent Mail", "Sent Mails"), "sentitems"),
    DRAFTS("drafts", "\\Drafts", listOf("Drafts", "Draft"), "drafts"),
    ARCHIVE("archive", "\\Archive", listOf("Archive", "Archives"), "archive"),
    TRASH("trash", "\\Trash", listOf("Trash", "Deleted Messages", "Deleted Items", "Deleted", "Bin"), "deleteditems"),
    JUNK("junk", "\\Junk", listOf("Junk", "Spam", "Junk E-mail", "Junk Email", "Bulk Mail"), "junkemail");

    companion object {
        fun of(id: String): FolderRole? = entries.firstOrNull { it.id == id }
    }
}

object Folders {
    /**
     * A message's labels, as Gmail's would be: its folder's (Inbox, Sent, Drafts, Trash, Spam; none for Archive),
     * UNREAD when not read (never for Sent and Drafts, which Gmail never shows unread), STARRED when flagged.
     */
    fun labels(role: FolderRole, seen: Boolean, flagged: Boolean): List<String> = buildList {
        when (role) {
            FolderRole.INBOX -> add(Gmail.INBOX)
            FolderRole.SENT -> add(Gmail.SENT)
            FolderRole.DRAFTS -> add(Gmail.DRAFT)
            FolderRole.TRASH -> add(Gmail.TRASH)
            FolderRole.JUNK -> add(Gmail.SPAM)
            FolderRole.ARCHIVE -> {}
        }
        if (!seen && role != FolderRole.SENT && role != FolderRole.DRAFTS) add(Gmail.UNREAD)
        if (flagged) add(Gmail.STARRED)
    }.sorted()

    /** The folder [labels] (as [Folders.labels] makes them) put a message in: one with no folder's label is in the Archive. */
    fun roleOf(labels: Collection<String>): FolderRole = when {
        Gmail.INBOX in labels -> FolderRole.INBOX
        Gmail.SENT in labels -> FolderRole.SENT
        Gmail.DRAFT in labels -> FolderRole.DRAFTS
        Gmail.TRASH in labels -> FolderRole.TRASH
        Gmail.SPAM in labels -> FolderRole.JUNK
        else -> FolderRole.ARCHIVE
    }
}
