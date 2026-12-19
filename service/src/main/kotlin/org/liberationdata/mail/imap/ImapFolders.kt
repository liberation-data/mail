package org.liberationdata.mail.imap

import org.eclipse.angus.mail.imap.IMAPFolder
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import java.util.Locale

/*
 * Which IMAP folder is which. Servers that offer SPECIAL-USE (RFC 6154) mark their folders (\Sent, \Drafts, \Archive,
 * \Trash, \Junk); where a server marks none, the usual names are looked for (Apple's "Sent Messages" and "Deleted
 * Messages", Outlook's "Sent Items", "Spam"…), also as the last part of a nested name (INBOX.Sent). A message's place
 * in Mail is its folder's: Gmail-style labels made from the folder and its flags, so the store, the lists and the
 * counts work as they do for Gmail.
 */

/** The folders Mail syncs, by role. */
enum class Role(val id: String, val attribute: String?, val names: List<String>) {
    INBOX("inbox", null, listOf("INBOX")),
    SENT("sent", "\\Sent", listOf("Sent", "Sent Messages", "Sent Items", "Sent Mail", "Sent Mails")),
    DRAFTS("drafts", "\\Drafts", listOf("Drafts", "Draft")),
    ARCHIVE("archive", "\\Archive", listOf("Archive", "Archives")),
    TRASH("trash", "\\Trash", listOf("Trash", "Deleted Messages", "Deleted Items", "Deleted", "Bin")),
    JUNK("junk", "\\Junk", listOf("Junk", "Spam", "Junk E-mail", "Junk Email", "Bulk Mail"));

    companion object {
        fun of(id: String): Role? = entries.firstOrNull { it.id == id }
    }
}

/** A folder as the server lists it: its full name, the separator of its levels, and its attributes. */
data class ListedFolder(val name: String, val separator: Char?, val attributes: Set<String>)

object ImapFolders {
    /**
     * The folder for each role, of those [listed]: INBOX by name; the others by SPECIAL-USE attribute first, then by
     * the usual names (the whole name, then its last level), in the order of [Role.names]. A folder the server marks
     * \Noselect is never chosen, and none is chosen twice.
     */
    fun choose(listed: List<ListedFolder>): Map<Role, String> {
        val usable = listed.filter { f -> f.attributes.none { it.equals("\\Noselect", true) || it.equals("\\NonExistent", true) } }
        val out = LinkedHashMap<Role, String>()
        val taken = HashSet<String>()
        usable.firstOrNull { it.name.equals("INBOX", ignoreCase = true) }?.let { out[Role.INBOX] = it.name; taken += it.name }
        for (role in Role.entries.filter { it != Role.INBOX }) {
            val marked = usable.firstOrNull { f -> f.name !in taken && f.attributes.any { it.equals(role.attribute, ignoreCase = true) } }
            val named = marked ?: role.names.firstNotNullOfOrNull { n -> usable.firstOrNull { it.name !in taken && it.name.equals(n, true) } }
                ?: role.names.firstNotNullOfOrNull { n -> usable.firstOrNull { it.name !in taken && leaf(it).equals(n, true) } }
            if (named != null) {
                out[role] = named.name
                taken += named.name
            }
        }
        return out
    }

    private fun leaf(f: ListedFolder): String = f.separator?.let { f.name.substringAfterLast(it) } ?: f.name

    /**
     * A message's labels, as Gmail's would be: its folder's (Inbox, Sent, Drafts, Trash, Spam; none for Archive),
     * UNREAD when not \Seen (never for Sent and Drafts, which Gmail never shows unread), STARRED when \Flagged.
     */
    fun labels(role: Role, seen: Boolean, flagged: Boolean): List<String> = buildList {
        when (role) {
            Role.INBOX -> add(Gmail.INBOX)
            Role.SENT -> add(Gmail.SENT)
            Role.DRAFTS -> add(Gmail.DRAFT)
            Role.TRASH -> add(Gmail.TRASH)
            Role.JUNK -> add(Gmail.SPAM)
            Role.ARCHIVE -> {}
        }
        if (!seen && role != Role.SENT && role != Role.DRAFTS) add(Gmail.UNREAD)
        if (flagged) add(Gmail.STARRED)
    }.sorted()

    /** [account]'s folder for [role]: as the sync found it, else as the server lists it now; null when it has none. */
    fun named(connection: ImapConnection, store: MailStore, account: String, role: Role): String? =
        store.imapFolders(account).firstOrNull { it.role == role.id }?.name
            ?: choose(connection.store().defaultFolder.list("*").map { f ->
                ListedFolder(f.fullName, runCatching { f.separator }.getOrNull(), (f as? IMAPFolder)?.attributes?.toSet().orEmpty())
            })[role]

    /** A message's id at its provider: its folder's role, the folder's UIDVALIDITY and its UID. */
    fun providerId(role: Role, uidValidity: Long, uid: Long) = "${role.id}.$uidValidity.$uid"

    /** [providerId]'s parts back, or null for one that isn't an IMAP message's. */
    fun parse(providerId: String): Triple<Role, Long, Long>? {
        val parts = providerId.split('.')
        if (parts.size != 3) return null
        val role = Role.of(parts[0].lowercase(Locale.ROOT)) ?: return null
        return Triple(role, parts[1].toLongOrNull() ?: return null, parts[2].toLongOrNull() ?: return null)
    }
}
