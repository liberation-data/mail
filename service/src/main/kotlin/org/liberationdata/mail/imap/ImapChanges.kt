package org.liberationdata.mail.imap

import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.store.Folders
import org.liberationdata.mail.accounts.KeyringNotOpenException
import jakarta.mail.FetchProfile
import jakarta.mail.Flags
import jakarta.mail.FolderNotFoundException
import jakarta.mail.Message
import jakarta.mail.MessagingException
import jakarta.mail.UIDFolder
import jakarta.mail.search.FlagTerm
import org.eclipse.angus.mail.imap.AppendUID
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.imap.IMAPMessage
import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.Did
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.ThreadChanger
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.bareMessageId
import org.liberationdata.mail.store.MessageNode
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Read, flag, Archive, Trash and back (Undo) on an IMAP account, made on the server, then in the store as the server
 * now holds it. Each message of the thread is changed where it is (an IMAP thread is one message, until conversations
 * join them; many are handled the same way):
 *
 *  - read: STORE +FLAGS (\Seen) on every unread one; unread: -FLAGS (\Seen) on the latest (not a draft), as Gmail's
 *    Mark as Unread does. Flag: +FLAGS (\Flagged) on the latest; unflag: -FLAGS on every flagged one. Which are unread
 *    or flagged is asked of the server: another app may have changed one since the last sync (#324).
 *  - a mailbox: each message that isn't there yet is moved. Inbox: to INBOX (Sent and Drafts stay where they are,
 *    unless in the Trash). Archive: to the server's Archive folder; out of the Trash, a draft (\Draft) goes back to
 *    Drafts and other mail the account sent to Sent.
 *    Trash: to the Trash folder. Spam (junk): to the Junk folder; not junk is Inbox or Archive from there. A server with no Archive (or Trash) folder is said so in words; Mail never makes one up.
 *  - a move is MOVE (RFC 6851) where the server offers it; otherwise COPY, STORE +FLAGS (\Deleted), then UID EXPUNGE
 *    of just those messages where the server offers UIDPLUS. Without UIDPLUS, EXPUNGE would also remove whatever else
 *    is marked \Deleted in that folder (another app's choice to make), so it is sent only when a SEARCH DELETED finds
 *    nothing but the messages moved; otherwise they are left marked \Deleted for the server or that app to expunge.
 *    Mail treats a message marked \Deleted as gone either way: the sync drops it, and a later change skips it.
 *  - Quiet: IMAP has nothing to keep it in, so putting mail in Quiet is refused in words; taking it out is nothing
 *    to do.
 *
 * A moved message has a new UID in its new folder. Where the server gives it (COPYUID/MOVEUID, from UIDPLUS), or it
 * is found there by Message-ID (among the UIDs from the folder's UIDNEXT before the move), the stored message gets
 * its new provider id in place: its id and its thread's stay, so the conversation never leaves the window to come
 * back as a new one. One not found keeps its labels as moved and the account syncs at once, which brings it under its
 * new id.
 *
 * Flags are set before a move, where the message is; MOVE and COPY take them along. Folders are opened read-write
 * (SELECT) only here, one at a time, and closed without expunging; the sync's and bodies' stay read-only. A change
 * holds [ImapConnection.changing], so the sync never compares a folder with the store halfway through one.
 *
 * Errors are said in words with the service's name and the error's kind, never the server's own text (which can
 * quote what was sent) nor the password.
 */
class ImapChanges(
    private val connection: ImapConnection,
    private val store: MailStore,
    private val account: String,
    private val log: (String) -> Unit = ::println,
    /**
     * Asks the account's sync to run now: after a move whose new UID isn't known, mail not where it was, or a change
     * cut off by the connection (it may be half made on the server).
     */
    private val syncSoon: () -> Unit = {},
    /** Extensions Mail acts as if the server lacked (MOVE, UIDPLUS): for tests of the paths taken without them. */
    private val lacking: Set<String> = emptySet(),
) : ThreadChanger {
    private val service get() = Presets.label(connection.settings)
    private val email = Ids.emailOf(account)

    /** A stored message where the server has it, and its flags as they will be. */
    private class At(val node: MessageNode, val role: FolderRole, val uidValidity: Long, val uid: Long) {
        var seen = Gmail.UNREAD !in node.labelIds.orEmpty()
        var flagged = Gmail.STARRED in node.labelIds.orEmpty()
        fun labels(role: FolderRole = this.role) = Folders.labels(role, seen, flagged).toSet()

        /** [label] was given to it, or taken off. */
        fun did(label: String, given: Boolean) = Did(node.id, node.providerId, added = if (given) setOf(label) else emptySet(), removed = if (given) emptySet() else setOf(label))
    }

    override fun apply(threadId: String, change: ThreadChange, deadline: Long?, did: (Did) -> Unit) {
        if (change.isEmpty) return
        if (change.quiet != null && change.quiet != "none") throw ChangeFailedException(NO_QUIET.format(service))
        if (store.thread(threadId) == null) throw ChangeFailedException("That conversation is gone.", gone = true)
        changing(deadline) { make(threadId, change, deadline, did) }
    }

    override fun undo(did: List<Did>, deadline: Long?) = changing(deadline) { takeBack(did, deadline) }

    /** [block], a change on the server, under the lock the sync takes too: what goes wrong is said in words. */
    private fun changing(deadline: Long?, block: () -> Unit) {
        val wait = deadline?.let { it - System.nanoTime() } ?: LOCK_WAIT.toNanos()
        if (!connection.changing.tryLock(maxOf(0, wait), TimeUnit.NANOSECONDS)) throw ChangeFailedException(tooSlow())
        try {
            block()
        } catch (e: ChangeFailedException) {
            throw e
        } catch (e: ImapSignInException) {
            // A connection lost and not made again may have come after a move was sent: the sync puts the store right.
            if (!e.refused) syncSoon()
            // Already in words, without the password.
            throw ChangeFailedException(e.message ?: "Mail couldn't sign in to $service.")
        } catch (e: KeyringNotOpenException) {
            // Not made: the window keeps it, and asks again once the keyring is open.
            throw e
        } catch (e: FolderNotFoundException) {
            syncSoon()
            throw ChangeFailedException("A folder Mail uses is gone from $service. Mail is reading its folders again; try again in a moment.")
        } catch (e: MessagingException) {
            // The server may have made part of it (a MOVE whose answer was lost, a COPY before \Deleted): the sync
            // brings the store to what the server holds now, not at the next round.
            syncSoon()
            log("$service didn't make a change (${e.javaClass.simpleName})")
            throw ChangeFailedException("$service didn't make the change. Try again in a moment.")
        } catch (e: IllegalStateException) {
            // Angus's "not allowed on a closed folder", when the server drops a folder mid-change: as above.
            syncSoon()
            log("$service didn't make a change (${e.javaClass.simpleName})")
            throw ChangeFailedException("$service didn't make the change. Try again in a moment.")
        } finally {
            // Counted once the store is written, still under the lock: a sync round that read the store while this
            // change was writing it (before taking the lock) sees the count move, and reads it again.
            connection.changesMade.incrementAndGet()
            connection.changing.unlock()
        }
    }

    private fun make(threadId: String, change: ThreadChange, deadline: Long?, did: (Did) -> Unit) {
        val messages = store.messagesOf(listOf(threadId)).sortedWith(compareBy({ it.at ?: 0 }, { it.id }))
        val at = messages.mapNotNull { m -> ImapFolders.parse(m.providerId)?.let { (r, v, u) -> At(m, r, v, u) } }
        if (at.isEmpty()) throw ChangeFailedException("That conversation is gone.", gone = true)
        val folders = store.folders(account).mapNotNull { f -> FolderRole.of(f.role)?.let { it to f.name } }.toMap()
        // Where each message goes, worked out first: a folder the server lacks is said before anything is changed.
        val drafts = if (change.mailbox == "archive") draftsIn(at.filter { it.role == FolderRole.TRASH }, folders) else emptySet()
        val moves = change.mailbox?.let { mailbox -> at.mapNotNull { a -> target(a, mailbox, folders, a in drafts)?.takeIf { it != a.role }?.let { a to it } } }.orEmpty()
        moves.map { it.second }.firstOrNull { it !in folders }?.let { throw ChangeFailedException(noFolder(it)) }

        val live = at.filter { it.role != FolderRole.TRASH && it.role != FolderRole.JUNK }
        // Not a draft where there is mail, as for Gmail.
        val latest = (live.filter { it.role != FolderRole.DRAFTS }.ifEmpty { live }.ifEmpty { at }).last()
        var gone = 0
        when (change.unread) {
            true -> gone += flag(listOf(latest), Flags.Flag.SEEN, false, folders, deadline, did)
            false -> gone += flag(at, Flags.Flag.SEEN, true, folders, deadline, did)
            null -> {}
        }
        when (change.flagged) {
            true -> gone += flag(listOf(latest), Flags.Flag.FLAGGED, true, folders, deadline, did)
            false -> gone += flag(at, Flags.Flag.FLAGGED, false, folders, deadline, did)
            null -> {}
        }
        for ((route, items) in moves.groupBy({ it.first.role to it.second }, { it.first })) {
            val (from, to) = route
            val fromName = folders[from]
            if (fromName == null) {
                gone += items.size
                continue
            }
            gone += move(fromName, folders.getValue(to), to, items, deadline, did)
        }
        if (gone > 0) notWhereItWas()
    }

    private fun notWhereItWas(): Nothing {
        syncSoon()
        throw ChangeFailedException("That message isn't where Mail last saw it in $service: it was moved or deleted there. Mail is checking $service again.", gone = true)
    }

    /** [undo], under the lock: read and flagged where the message is now, then its move, if it is still where that took it. */
    private fun takeBack(did: List<Did>, deadline: Long?) {
        val folders = store.folders(account).mapNotNull { f -> FolderRole.of(f.role)?.let { it to f.name } }.toMap()
        fun stored() = store.messages(did.map { it.message }.distinct()).associate { m -> m.id to ImapFolders.parse(m.providerId)?.let { (r, v, u) -> At(m, r, v, u) } }
        val lost = findLost(did, stored(), folders, deadline)
        val at = stored()
        fun those(which: (Did) -> Boolean) = did.filter(which).mapNotNull { at[it.message] }.distinct()
        // Moved, and brought by the sync as another message; or found neither where it was nor where it went.
        var gone = lost + did.map { it.message }.distinct().count { at[it] == null }
        gone += flag(those { Gmail.UNREAD in it.added }, Flags.Flag.SEEN, true, folders, deadline)
        gone += flag(those { Gmail.UNREAD in it.removed }, Flags.Flag.SEEN, false, folders, deadline)
        gone += flag(those { Gmail.STARRED in it.added }, Flags.Flag.FLAGGED, false, folders, deadline)
        gone += flag(those { Gmail.STARRED in it.removed }, Flags.Flag.FLAGGED, true, folders, deadline)
        val moves = did.filter { it.to != null }.mapNotNull { d -> at[d.message]?.let { d to it } }
        for ((route, items) in moves.filter { (d, a) -> a.role == d.to }.groupBy({ it.first.to!! to it.first.from!! }, { it.second })) {
            val (now, back) = route
            gone += move(folders[now] ?: throw ChangeFailedException(noFolder(now)), folders[back] ?: throw ChangeFailedException(noFolder(back)), back, items.distinct(), deadline)
        }
        if (gone > 0) notWhereItWas()
    }

    /**
     * Those [did] moved that Mail still has under their old UID ([at]): the move's answer was lost, or didn't say the new
     * one. Not in the folder they were in any more, they are looked for by Message-ID in the one they went to, and the
     * store takes where they are. Gives how many are in neither.
     */
    private fun findLost(did: List<Did>, at: Map<String, At?>, folders: Map<FolderRole, String>, deadline: Long?): Int {
        var lost = 0
        for ((route, items) in did.filter { it.to != null }.mapNotNull { d -> at[d.message]?.takeIf { it.role == d.from }?.let { (d.from to d.to!!) to it } }.distinct().groupBy({ it.first }, { it.second })) {
            val (from, to) = route
            beforeDeadline(deadline)
            val still = folders[from]?.let { name -> connection.folder(name) { f -> found(f, items).map { it.first }.toSet() } }.orEmpty()
            val left = items - still
            if (left.isEmpty()) continue
            val there = folders[to]?.let { name ->
                connection.folder(name) { f ->
                    left.mapNotNull { a ->
                        val id = a.node.messageId?.let(::bareMessageId) ?: return@mapNotNull null
                        val hits = f.search(ImapSync.byMessageId(a.node.messageId)).filter { !it.isExpunged && !it.isSet(Flags.Flag.DELETED) && (it as IMAPMessage).messageID?.let(::bareMessageId) == id }
                            .map { ImapFolders.providerId(to, f.uidValidity, f.getUID(it)) }
                        // Another copy of it, there before and stored as a message of its own, isn't this one.
                        hits.filter { store.heldAs(account, listOf(it)).isEmpty() }.singleOrNull()?.let { a to it }
                    }
                }
            }.orEmpty()
            store.moveMessages(account, there.associate { (a, pid) -> a.node.id to (pid to a.labels(to)) })
            lost += left.size - there.size
        }
        return lost
    }

    /** The folder [a] goes to for [mailbox], or null where it stays. */
    private fun target(a: At, mailbox: String, folders: Map<FolderRole, String>, draft: Boolean): FolderRole? = when (mailbox) {
        "trash" -> FolderRole.TRASH
        // What you sent or are writing stays: it isn't junk, and the provider may empty Junk (#857). So does what is in the Trash.
        "spam" -> if (a.role == FolderRole.SENT || a.role == FolderRole.DRAFTS || a.role == FolderRole.TRASH) null else FolderRole.JUNK
        "inbox" -> if (a.role == FolderRole.SENT || a.role == FolderRole.DRAFTS) null else FolderRole.INBOX
        "archive" -> when (a.role) {
            FolderRole.INBOX, FolderRole.JUNK -> FolderRole.ARCHIVE
            FolderRole.TRASH -> when {
                draft && FolderRole.DRAFTS in folders -> FolderRole.DRAFTS
                sentByMe(a) && FolderRole.SENT in folders -> FolderRole.SENT
                else -> FolderRole.ARCHIVE
            }
            else -> null
        }
        else -> null
    }

    private fun sentByMe(a: At) = a.node.fromEmail?.trim()?.lowercase() == email

    /** Those of [trashed] the server marks \Draft (the flag goes with a move; the stored labels say only Trash). */
    private fun draftsIn(trashed: List<At>, folders: Map<FolderRole, String>): Set<At> {
        val name = folders[FolderRole.TRASH] ?: return emptySet()
        if (trashed.isEmpty()) return emptySet()
        return connection.folder(name) { f ->
            found(f, trashed).filter { it.second.isSet(Flags.Flag.DRAFT) }.map { it.first }.toSet()
        }
    }

    /**
     * Sets or clears [flag] on those of [items] the server doesn't have so already, folder by folder; the store gets
     * the labels of all it found. Gives how many it was to change, as far as the store knew, that weren't found.
     */
    private fun flag(items: List<At>, flag: Flags.Flag, set: Boolean, folders: Map<FolderRole, String>, deadline: Long?, did: (Did) -> Unit = {}): Int {
        fun At.isSo() = (if (flag == Flags.Flag.SEEN) seen else flagged) == set
        var gone = 0
        for ((role, group) in items.groupBy { it.role }) {
            val name = folders[role]
            if (name == null) {
                gone += group.count { !it.isSo() }
                continue
            }
            beforeDeadline(deadline)
            val found = connection.writable(name) { f ->
                val here = found(f, group)
                val others = here.filter { !it.first.isSo() }
                // Noted first: a STORE whose answer is lost may have been made.
                for ((a, _) in others) did(a.did(if (flag == Flags.Flag.SEEN) Gmail.UNREAD else Gmail.STARRED, given = set != (flag == Flags.Flag.SEEN)))
                if (others.isNotEmpty()) f.setFlags(others.map { it.second }.toTypedArray(), Flags(flag), set)
                here.map { it.first }.toSet()
            }
            gone += group.count { it !in found && !it.isSo() }
            for (a in found) if (flag == Flags.Flag.SEEN) a.seen = set else a.flagged = set
            store.setLabels(account, found.associate { it.node.id to it.labels() })
        }
        return gone
    }

    /**
     * [items] as messages in [f] (open): those still there, by UID, in the same UIDVALIDITY, and not marked \Deleted,
     * each one's read and flagged taken as the server has them now, not as the store had them (#300).
     * One marked \Deleted is gone, as the sync holds: the copy left behind by a move whose new UID wasn't found (the
     * store still points at it until the sync), or mail another app deleted. Acting on it would COPY it again.
     */
    private fun found(f: IMAPFolder, items: List<At>): List<Pair<At, Message>> {
        val here = items.filter { it.uidValidity == f.uidValidity }
        if (here.isEmpty()) return emptyList()
        val byUid = here.associateBy { it.uid }
        val msgs = f.getMessagesByUID(here.map { it.uid }.toLongArray()).filterNotNull().filter { !it.isExpunged }
        // One FETCH (FLAGS) for just these, after the folder is opened for this change.
        f.fetch(msgs.toTypedArray(), FetchProfile().apply { add(FetchProfile.Item.FLAGS) })
        return msgs.filter { !it.isExpunged && !it.isSet(Flags.Flag.DELETED) }.mapNotNull { m -> byUid[f.getUID(m)]?.let { it to m } }
            .onEach { (a, m) -> a.seen = m.isSet(Flags.Flag.SEEN); a.flagged = m.isSet(Flags.Flag.FLAGGED) }
    }

    /**
     * Moves [items] from the folder [fromName] to [toName] ([to]'s), then sets their new provider ids and labels in
     * the store. Gives how many weren't found.
     */
    private fun move(fromName: String, toName: String, to: FolderRole, items: List<At>, deadline: Long?, did: (Did) -> Unit = {}): Int {
        beforeDeadline(deadline)
        val canMove = offers("MOVE")
        val uidPlus = offers("UIDPLUS")
        var destValidity = 0L
        var uidNext = 0L
        val moved = LinkedHashMap<At, AppendUID?>()
        connection.writable(fromName) { f ->
            val here = found(f, items)
            if (here.isEmpty()) return@writable
            val dest = f.store.getFolder(toName) as IMAPFolder
            // STATUS, before the move: the new UIDs are at or after UIDNEXT, for when the server doesn't say them.
            destValidity = dest.uidValidity
            uidNext = dest.uidNext
            val msgs = here.map { it.second }.toTypedArray()
            for ((a, _) in here) did(Did(a.node.id, a.node.providerId, from = a.role, to = to))
            val uids: Array<AppendUID?>? = when {
                canMove && uidPlus -> f.moveUIDMessages(msgs, dest)
                canMove -> { f.moveMessages(msgs, dest); null }
                else -> {
                    val copied = if (uidPlus) f.copyUIDMessages(msgs, dest) else { f.copyMessages(msgs, dest); null }
                    f.setFlags(msgs, Flags(Flags.Flag.DELETED), true)
                    expunge(f, msgs, uidPlus)
                    copied
                }
            }
            here.forEachIndexed { i, (a, _) -> moved[a] = uids?.getOrNull(i) }
        }
        if (moved.isEmpty()) return items.size

        val newUid = HashMap<At, Pair<Long, Long>>()
        for ((a, u) in moved) if (u != null && u.uid > 0) newUid[a] = u.uidvalidity to u.uid
        val unknown = moved.keys.filter { it !in newUid }
        if (unknown.isNotEmpty() && uidNext > 0) newUid += findMoved(toName, destValidity, uidNext, unknown)

        store.moveMessages(account, newUid.entries.associate { (a, u) -> a.node.id to (ImapFolders.providerId(to, u.first, u.second) to a.labels(to)) })
        val unplaced = moved.keys.filter { it !in newUid }
        if (unplaced.isNotEmpty()) {
            // Shown where it went now; the sync brings it under its new UID.
            store.setLabels(account, unplaced.associate { it.node.id to it.labels(to) })
            syncSoon()
        }
        return items.size - moved.size
    }

    /**
     * The new UIDs of [unknown], moved into [toName], when the server didn't say them: the messages from [uidNext] on,
     * matched by Message-ID; any left, when exactly as many are left on each side, in order (COPY and MOVE keep it).
     */
    private fun findMoved(toName: String, validity: Long, uidNext: Long, unknown: List<At>): Map<At, Pair<Long, Long>> =
        connection.folder(toName) { d ->
            if (d.uidValidity != validity) return@folder emptyMap()
            val news = d.getMessagesByUID(uidNext, UIDFolder.MAXUID).filterNotNull().filter { !it.isExpunged }
            d.fetch(news.toTypedArray(), FetchProfile().apply { add(UIDFolder.FetchProfileItem.UID); add(FetchProfile.Item.ENVELOPE) })
            val candidates = news.map { d.getUID(it) to (it as IMAPMessage).messageID?.let(::bareMessageId) }.filter { it.first >= uidNext }.sortedBy { it.first }.toMutableList()
            val out = HashMap<At, Pair<Long, Long>>()
            for (a in unknown.sortedBy { it.uid }) {
                val id = a.node.messageId?.let(::bareMessageId) ?: continue
                val hit = candidates.firstOrNull { it.second == id } ?: continue
                candidates.remove(hit)
                out[a] = validity to hit.first
            }
            val left = unknown.filter { it !in out }.sortedBy { it.uid }
            if (left.isNotEmpty() && left.size == candidates.size) left.zip(candidates).forEach { (a, c) -> out[a] = validity to c.first }
            out
        }

    /** After COPY and \Deleted: UID EXPUNGE of just [msgs]; without UIDPLUS, EXPUNGE only if nothing else is \Deleted. */
    private fun expunge(f: IMAPFolder, msgs: Array<Message>, uidPlus: Boolean) {
        if (uidPlus) {
            f.expunge(msgs)
            return
        }
        val ours = msgs.map { f.getUID(it) }.toSet()
        val deleted = f.search(FlagTerm(Flags(Flags.Flag.DELETED), true))
        if (deleted.all { f.getUID(it) in ours }) f.expunge()
        else log("$service: ${ours.size} moved messages left marked deleted in ${f.fullName}, as other mail there is marked deleted too")
    }

    private fun offers(extension: String) = extension !in lacking && connection.offers(extension)

    private fun beforeDeadline(deadline: Long?) {
        if (deadline != null && System.nanoTime() >= deadline) throw ChangeFailedException(tooSlow())
    }

    private fun tooSlow() = "$service was too slow to answer just now."

    private fun noFolder(role: FolderRole) = when (role) {
        FolderRole.ARCHIVE -> "$service has no Archive folder, so Mail can't archive this. Make a folder named Archive in $service (Mail finds it at its next sync), or move this to the Trash."
        FolderRole.TRASH -> "$service has no Trash folder Mail can find, so Mail can't move this to the Trash. Make a folder named Trash in $service (Mail finds it at its next sync)."
        FolderRole.JUNK -> "$service has no Junk folder Mail can find, so Mail can't mark this as junk. Make a folder named Junk in $service (Mail finds it at its next sync)."
        else -> "$service has no ${role.id.replaceFirstChar(Char::uppercase)} folder Mail can find, so Mail can't move this there."
    }

    companion object {
        /** How long a change waits for another (or the sync's look at a folder) when the app set no deadline. */
        val LOCK_WAIT: Duration = Duration.ofSeconds(60)
        const val NO_QUIET = "%s has nothing to keep Quiet in, so Mail can't put this mail in Quiet yet."
    }
}
