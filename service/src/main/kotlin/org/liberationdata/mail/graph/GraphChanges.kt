package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.JsonNode
import org.liberationdata.mail.accounts.KeyringNotOpenException
import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.Did
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.SignInEndedException
import org.liberationdata.mail.gmail.Steps
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.ThreadChanger
import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.store.Folders
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.Splits
import org.liberationdata.mail.sync.SyncProblem
import java.io.IOException

/**
 * Read, flag, Archive, Trash, Junk and back (Undo) on a Microsoft account, made through Graph, then in the store as
 * Graph answers. A message's place is its folder, as on IMAP ([Folders]), and each message of the thread is changed
 * where it is, by the same rules as [org.liberationdata.mail.imap.ImapChanges]:
 *
 *  - read: `isRead` true on every unread one; unread: false on the latest, as Gmail's Mark as Unread does; neither
 *    ever on a draft. Flag: `flag.flagStatus` flagged on the latest; unflag: notFlagged on every flagged one. Each a PATCH, safe
 *    to repeat, so tried again after anything ([GraphClient.Write.SAFE]). Another app may have changed one since the
 *    last sync (#332), so the latest is asked for whatever the store has, and which others need it is Graph's to say
 *    too: one listing of the conversation, not a PATCH for each.
 *  - a mailbox: each message not there yet is moved (`POST /me/messages/{id}/move`, to the folder's well-known name).
 *    Inbox: to `inbox` (Sent Items and Drafts stay where they are, unless in Deleted Items or Junk Email). Archive: to
 *    `archive`; out of Deleted Items, a draft goes back to `drafts` and other mail the account sent to `sentitems`.
 *    Trash: to `deleteditems`. Spam (junk): to `junkemail`; not junk is Inbox or Archive from there. An account with no
 *    Archive is said so in words; Mail never makes one up.
 *  - Quiet: Mail has nothing in Outlook to keep it in yet, so putting mail in Quiet is refused in words; taking it out
 *    is nothing to do.
 *
 * Ids are immutable (`Prefer: IdType="ImmutableId"`), so a moved message keeps its id: the stored one gets its new
 * folder's labels, its id and its thread's the same. Should Graph answer with another id all the same, the stored
 * message takes it in place ([MailStore.moveMessages]), so the conversation never leaves the window to come back.
 *
 * A move isn't safe to repeat blind. When its answer is lost ([GraphUncertainException]), the message is asked for:
 * already in the folder, it moved; still where it was, it is moved again; gone, it is said so. A 429 is waited out as
 * Graph asks, a 401 renews the sign-in once, and nothing starts after the window's deadline. Each change is noted on the
 * client ([GraphClient.changedNow]) so a sync page behind it (asked for before it, or lagging) doesn't put the old state back.
 *
 * What the store gets is the message as Graph answers the PATCH or move with (read, flagged), not as the store had it when
 * the change began: a flag set in Outlook meanwhile is kept. And not over labels a sync stored while Graph was asked
 * ([MailStore.askThenWrite]): those may be newer, so they stay, and the sync is asked to run (#300).
 *
 * Errors are said in words, never Graph's own text.
 */
class GraphChanges(
    private val graph: GraphClient,
    private val store: MailStore,
    private val account: String,
    private val log: (String) -> Unit = ::println,
    /** Asks the account's sync to run now: after a change Graph may have made only in part, mail not where it was, or a draft whose version the store doesn't have yet. */
    private val syncSoon: () -> Unit = {},
) : ThreadChanger {
    private val email = Ids.emailOf(account)

    /** A stored message, its folder, and its flags as they will be. */
    private class At(val node: MessageNode) {
        val role = Folders.roleOf(node.labelIds.orEmpty())
        var seen = Gmail.UNREAD !in node.labelIds.orEmpty()
        var flagged = Gmail.STARRED in node.labelIds.orEmpty()
        fun labels(role: FolderRole = this.role) = Folders.labels(role, seen, flagged).toSet()

        /** [label] was given to it, or taken off. */
        fun did(label: String, given: Boolean) = Did(node.id, node.providerId, added = if (given) setOf(label) else emptySet(), removed = if (given) emptySet() else setOf(label))

        /** Read and flagged as Graph says in [n], its answer to a change. */
        fun took(n: JsonNode) {
            GraphSync.readAndFlagged(n, seen, flagged).let { (s, f) -> seen = s; flagged = f }
        }
    }

    /** A move asked for once: made ([To], the moved message as Graph gives it), to be asked again, or the message gone. */
    private sealed interface Moved {
        class To(val message: JsonNode) : Moved
        data object Again : Moved
        data object Gone : Moved
    }

    override fun apply(threadId: String, change: ThreadChange, deadline: Long?, did: (Did) -> Unit) {
        if (change.isEmpty) return
        if (change.quiet != null && change.quiet != "none") throw ChangeFailedException(NO_QUIET)
        if (store.thread(threadId) == null) throw ChangeFailedException("That conversation is gone.", gone = true)
        changing { make(threadId, change, deadline, did) }
    }

    override fun undo(did: List<Did>, deadline: Long?) = changing { takeBack(did, deadline) }

    /** [block], a change made through Graph: what goes wrong is said in words. */
    private fun changing(block: () -> Unit) {
        try {
            block()
        } catch (e: ChangeFailedException) {
            throw e
        } catch (e: KeyringNotOpenException) {
            // Not made: the window keeps it, and asks again once the keyring is open.
            throw e
        } catch (e: GraphTooSlowException) {
            syncSoon()
            // Still trying to reach it when the window stopped waiting: offline, most likely.
            throw ChangeFailedException(if (graph.silentSince != null) OFFLINE else TOO_SLOW)
        } catch (e: GraphUncertainException) {
            syncSoon()
            throw ChangeFailedException("$SERVICE didn't answer, so Mail can't tell whether the change was made. Mail is checking $SERVICE again; try again in a moment.")
        } catch (e: SignInEndedException) {
            // The caller says so, as a send does.
            throw e
        } catch (e: GraphException) {
            syncSoon()
            if (SyncProblem.of(e) == SyncProblem.SIGN_IN) throw SignInEndedException("$SERVICE no longer accepts Mail's sign-in")
            log("$SERVICE didn't make a change (HTTP ${e.status} ${e.code})")
            throw ChangeFailedException(
                if (e.status == 429 || e.status >= 500) "$SERVICE is busy just now, so the change wasn't made. Try again in a moment."
                else "$SERVICE didn't make the change (HTTP ${e.status}). Try again, or make it in Outlook.",
            )
        } catch (e: IOException) {
            // Offline, or Graph unreachable: anything made before is in the store; the rest wasn't.
            syncSoon()
            log("$SERVICE couldn't be reached for a change (${e.javaClass.simpleName})")
            throw ChangeFailedException(OFFLINE)
        }
    }

    private fun make(threadId: String, change: ThreadChange, deadline: Long?, did: (Did) -> Unit) {
        val messages = store.messagesOf(listOf(threadId)).sortedWith(compareBy({ it.at ?: 0 }, { it.id }))
        if (messages.isEmpty()) throw ChangeFailedException("That conversation is gone.", gone = true)
        val at = messages.map(::At)
        val folders = store.folders(account).mapNotNull { f -> FolderRole.of(f.role)?.let { it to f.name } }.toMap()
        // Where each message goes, worked out first: a folder the account lacks is said before anything is changed.
        val drafts = if (change.mailbox == "archive") draftsIn(at.filter { it.role == FolderRole.TRASH }, deadline) else emptySet()
        val moves = change.mailbox?.let { mailbox -> at.mapNotNull { a -> target(a, mailbox, folders, a in drafts)?.takeIf { it != a.role }?.let { a to it } } }.orEmpty()
        moves.map { it.second }.firstOrNull { it !in folders }?.let { throw ChangeFailedException(noFolder(it)) }

        val live = at.filter { it.role != FolderRole.TRASH && it.role != FolderRole.JUNK }
        // Not a draft where there is mail, as for Gmail.
        val latest = (live.filter { it.role != FolderRole.DRAFTS }.ifEmpty { live }.ifEmpty { at }).last()
        // The one message is asked for either way; of several, those the store or Graph has otherwise.
        val listed = if (at.size > 1 && (change.unread == false || change.flagged == false)) listed(at, deadline) else emptyMap()
        // As Graph has them where it was asked, else the store: one so already isn't changed, and Undo leaves it so.
        val unread = at.filter { !(listed[it.node.providerId]?.first ?: it.seen) }.toSet()
        val flagged = at.filter { listed[it.node.providerId]?.second ?: it.flagged }.toSet()
        var gone = 0
        when (change.unread) {
            // Never a draft, read or unread: Mail shows none unread, and any PATCH can give it a new changeKey, by which
            // GraphDrafts takes it for one edited elsewhere.
            true -> gone += patch(listOf(latest).filter { it.role != FolderRole.DRAFTS }, mapOf("isRead" to false), deadline, { !it.seen }, did = { if (it !in unread) did(it.did(Gmail.UNREAD, given = true)) }) { it.seen = false }
            false -> {
                val these = at.filter { it.role != FolderRole.DRAFTS && (at.size == 1 || !it.seen || listed[it.node.providerId]?.first == false) }
                gone += patch(these, mapOf("isRead" to true), deadline, { it.seen }, did = { if (it in unread) did(it.did(Gmail.UNREAD, given = false)) }) { it.seen = true }
            }
            null -> {}
        }
        when (change.flagged) {
            true -> gone += patch(listOf(latest), mapOf("flag" to mapOf("flagStatus" to "flagged")), deadline, { it.flagged }, did = { if (it !in flagged) did(it.did(Gmail.STARRED, given = true)) }) { it.flagged = true }
            false -> gone += patch(at.filter { at.size == 1 || it.flagged || listed[it.node.providerId]?.second == true }, mapOf("flag" to mapOf("flagStatus" to "notFlagged")), deadline, { !it.flagged }, did = { if (it in flagged) did(it.did(Gmail.STARRED, given = false)) }) { it.flagged = false }
            null -> {}
        }
        for ((a, to) in moves) {
            val d = Did(a.node.id, a.node.providerId, from = a.role, to = to)
            if (orNoted({ did(d) }) { move(a, to, folders.getValue(to), deadline) }) did(d) else gone++
        }
        if (gone > 0) notWhereItWas()
    }

    /** [block], a call to Graph: when it fails, it may have been made all the same, and is noted ([note]) as if it was. */
    private fun <T> orNoted(note: () -> Unit, block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        note()
        throw e
    }

    private fun notWhereItWas(): Nothing {
        syncSoon()
        throw ChangeFailedException("That message isn't where Mail last saw it in $SERVICE: it was moved or deleted there. Mail is checking $SERVICE again.", gone = true)
    }

    /** [undo]: read and flagged, then its move, if it is still where that took it, as Graph has it now. */
    private fun takeBack(did: List<Did>, deadline: Long?) {
        // By Graph's id: a draft flagged is stored under another of its own by the next sync ([GraphSync.draftId]).
        val at = store.messages(store.heldAs(account, did.map { it.providerId }.distinct())).associate { it.providerId to At(it) }
        val folders = store.folders(account).mapNotNull { f -> FolderRole.of(f.role)?.let { it to f.name } }.toMap()
        fun those(which: (Did) -> Boolean) = did.filter(which).mapNotNull { at[it.providerId] }.distinct()
        var gone = did.map { it.providerId }.distinct().count { it !in at }
        gone += patch(those { Gmail.UNREAD in it.added }, mapOf("isRead" to true), deadline, { it.seen }) { it.seen = true }
        gone += patch(those { Gmail.UNREAD in it.removed }, mapOf("isRead" to false), deadline, { !it.seen }) { it.seen = false }
        gone += patch(those { Gmail.STARRED in it.added }, mapOf("flag" to mapOf("flagStatus" to "notFlagged")), deadline, { !it.flagged }) { it.flagged = false }
        gone += patch(those { Gmail.STARRED in it.removed }, mapOf("flag" to mapOf("flagStatus" to "flagged")), deadline, { it.flagged }) { it.flagged = true }
        var movedSince = false
        for (d in did) {
            val a = at[d.providerId]?.takeIf { d.to != null } ?: continue
            val back = d.from!!
            // Still where it was as far as Mail knows: the move's answer was lost, and it may have been made. Elsewhere, it
            // was moved since, and stays there.
            if (a.role != d.to && a.role != back) {
                movedSince = true
                continue
            }
            // Moved again on another device, which Mail may not have heard of yet: it stays there. Where the step had it
            // from, Graph may only be behind.
            val place = graph.fields(d.providerId, "id,parentFolderId", deadline)?.path("parentFolderId")?.asText()
            if (place != null && place != folders[d.to] && (place != folders[back] || a.role == back)) {
                if (place != folders[back]) movedSince = true
                syncSoon()
                continue
            }
            if (!move(a, back, folders[back] ?: throw ChangeFailedException(noFolder(back)), deadline)) gone++
        }
        if (gone > 0) notWhereItWas()
        if (movedSince) throw ChangeFailedException(Steps.MOVED_SINCE)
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

    /** Those of [trashed] Graph says are drafts (the stored labels say only Trash). */
    private fun draftsIn(trashed: List<At>, deadline: Long?): Set<At> =
        trashed.filter { graph.fields(it.node.providerId, "id,isDraft", deadline)?.path("isDraft")?.asBoolean(false) == true }.toSet()

    /**
     * Whether each message of [at]'s conversation is read, and flagged, as Graph has it now, by its id. Empty when Graph
     * won't list by conversation (a 400: it turns down some filters): what is changed then goes by the store.
     */
    private fun listed(at: List<At>, deadline: Long?): Map<String, Pair<Boolean, Boolean>> = try {
        val stored = at.associateBy { it.node.providerId }
        at.map { Splits.providerThread(it.node.threadId) }.distinct()
            .flatMap { graph.conversation(it, "id,isRead,flag", deadline) }
            .mapNotNull { n -> stored[n.path("id").asText()]?.let { it.node.providerId to GraphSync.readAndFlagged(n, it.seen, it.flagged) } }.toMap()
    } catch (e: GraphException) {
        if (e.status != 400) throw e
        log("$SERVICE wouldn't list a conversation (${e.code}), so what is changed goes by the store")
        emptyMap()
    }

    /**
     * PATCHes [fields] on each of [items]; the store gets their labels as [made] and Graph's answer leave them, unless a
     * sync stored newer meanwhile. Gives how many were gone that weren't [so] already, as far as the store knew.
     */
    private fun patch(items: List<At>, fields: Map<String, Any?>, deadline: Long?, so: (At) -> Boolean, did: (At) -> Unit = {}, made: (At) -> Unit): Int {
        var gone = 0
        var behind = false
        for (a in items) {
            // A draft: whether it is as the store has it, asked first, so an edit made elsewhere is never taken for Mail's own change (#379).
            // One made between the two is the race left, as for a copy replaced: Graph has no change only of a version.
            val before = if (a.role != FolderRole.DRAFTS) null else graph.fields(a.node.providerId, "id,changeKey", deadline)?.let { GraphSync.draftId(account, it) }?.takeIf { store.isDraftVersion(a.node.id, it) }
            val now = store.askThenWrite({ orNoted({ did(a) }) { graph.update(a.node.providerId, fields, deadline) } }) { now, changedHere ->
                if (now == null) return@askThenWrite
                if (before != null) store.noteDraftVersion(account, before, GraphSync.draftId(account, now))
                made(a)
                a.took(now)
                graph.changedNow(a.node.providerId)
                if (newer(a, changedHere)) behind = true
                else store.setLabels(account, mapOf(a.node.id to a.labels()))
            }
            if (now != null) did(a) else if (!so(a)) gone++
            // A draft flagged is another version there, by its changeKey: until it is stored so, one it wasn't noted for above (edited there since) can't be opened as it is now (#372).
            if (now != null && a.role == FolderRole.DRAFTS) behind = true
        }
        // A sync stored the message while Graph was asked, maybe from a listing before the change: it puts that right.
        if (behind) syncSoon()
        return gone
    }

    /** Whether a sync stored [a] since it was read here: its labels ([changedHere]), or another version of a draft in its place (#358). */
    private fun newer(a: At, changedHere: Set<String>) = a.node.id in changedHere || store.messages(listOf(a.node.id)).isEmpty()

    /**
     * Moves [a] to [to] (whose folder id is [toId]), then its stored message: false when the mailbox no longer has it.
     * A move whose answer was lost is looked for before it is asked again ([MOVE_TRIES] at most).
     */
    private fun move(a: At, to: FolderRole, toId: String, deadline: Long?): Boolean {
        repeat(MOVE_TRIES) { attempt ->
            var behind = false
            val moved = store.askThenWrite({ moveOnce(a.node.providerId, to, toId, deadline, last = attempt == MOVE_TRIES - 1) }) { moved, changedHere ->
                if (moved !is Moved.To) return@askThenWrite
                behind = newer(a, changedHere)
                moved(a, to, moved.message, behind)
            }
            // A sync stored the message while Graph was asked, maybe from a listing before the move: it puts that right.
            // A draft put back in Drafts may have only Graph's id here, which none opened from it could take: it gives it its version's (#358).
            if (behind || (moved is Moved.To && to == FolderRole.DRAFTS)) syncSoon()
            when (moved) {
                is Moved.To -> return true
                Moved.Gone -> return false
                Moved.Again -> {}
            }
        }
        return false
    }

    /** Moves message [id] to [to] once; one whose answer was lost is looked for, and asked again only when [last] isn't. */
    private fun moveOnce(id: String, to: FolderRole, toId: String, deadline: Long?, last: Boolean): Moved {
        val moved = try {
            graph.move(id, to.graph, deadline)
        } catch (e: GraphUncertainException) {
            // Where is it now? There already: it moved. Gone: said so. Still elsewhere: moved again.
            // Not answered either, it says nothing: the move may still have been made. Read and flagged too: the
            // look stands in for the answer, and what the store gets is taken from it.
            val now = try {
                graph.fields(id, "id,parentFolderId,isRead,flag", deadline)
            } catch (look: IOException) {
                throw e.apply { addSuppressed(look) }
            } ?: return Moved.Gone
            if (now.path("parentFolderId").asText() == toId) now
            else if (last) throw e
            else {
                log("$SERVICE: a move's answer was lost and it wasn't made, so it is asked again")
                return Moved.Again
            }
        }
        return moved?.let(Moved::To) ?: Moved.Gone
    }

    /**
     * The stored message of [a], moved to [to] as Graph's answer [moved] has it; when a sync stored [newer] labels while
     * Graph was asked, those stay, and only its id follows.
     */
    private fun moved(a: At, to: FolderRole, moved: JsonNode, newer: Boolean) {
        val id = a.node.providerId
        val newId = moved.path("id").asText("").ifEmpty { id }
        a.took(moved)
        graph.changedNow(id)
        val labels = if (newer) store.labelsOf(listOf(a.node.id))[a.node.id] ?: return else a.labels(to)
        if (newId != id) {
            // Immutable ids keep it, as Graph promises; should it come back under another, the stored message takes it.
            log("$SERVICE gave a moved message another id; the stored one takes it")
            graph.changedNow(newId)
            store.moveMessages(account, mapOf(a.node.id to (newId to labels)))
        } else if (!newer) store.setLabels(account, mapOf(a.node.id to labels))
    }

    private fun noFolder(role: FolderRole) = when (role) {
        FolderRole.ARCHIVE -> "$SERVICE has no Archive folder for this account, so Mail can't archive this. Archive one message in Outlook (it makes the folder; Mail finds it at its next sync), or move this to the Trash."
        FolderRole.JUNK -> "$SERVICE has no Junk Email folder for this account, so Mail can't mark this as junk. Mark it as junk in Outlook."
        else -> "$SERVICE has no ${role.id.replaceFirstChar(Char::uppercase)} folder Mail can find, so Mail can't move this there. Move it in Outlook."
    }

    companion object {
        const val SERVICE = "Outlook"
        const val NO_QUIET = "Outlook has nothing Mail keeps Quiet in yet, so Mail can't put this mail in Quiet. Leave it in the Inbox, or archive it."
        const val OFFLINE = "Mail couldn't reach Outlook, so the change wasn't made there. Try again when you're online."
        const val TOO_SLOW = "Outlook was too slow to answer just now, so the change may not have been made. Try again in a moment."

        /** How many times a move whose answer was lost, and that wasn't made, is asked for. */
        private const val MOVE_TRIES = 3
    }
}
