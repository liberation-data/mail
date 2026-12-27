package org.liberationdata.mail.imap

import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.store.Folders
import jakarta.mail.FetchProfile
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.FolderClosedException
import jakarta.mail.MessagingException
import jakarta.mail.StoreClosedException
import jakarta.mail.UIDFolder
import jakarta.mail.search.HeaderTerm
import jakarta.mail.search.OrTerm
import jakarta.mail.search.SearchTerm
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.imap.IMAPMessage
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Headers
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.gmail.withThreading
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.FolderNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.sync.ForgetMessages
import org.liberationdata.mail.sync.MailSync
import org.liberationdata.mail.sync.deleteShortly
import org.liberationdata.mail.sync.saveFetchedShortly
import org.liberationdata.mail.sync.setLabelsShortly
import org.liberationdata.mail.sync.Progress
import org.liberationdata.mail.sync.SyncStoppedException
import java.util.Locale
import kotlin.concurrent.withLock

/**
 * An IMAP account into the store, read-only. Each round first stores every folder Mail syncs ([ImapFolders.choose])
 * that it hasn't yet, so changes find them from the start; then, for each, newest first:
 *
 *  - the folder's UIDVALIDITY is checked: changed (or the folder renamed), its messages are dropped and it is synced
 *    again from the start;
 *  - every UID and its flags are fetched (one FETCH 1:* (UID FLAGS)): messages stored and gone from the folder (or
 *    marked \Deleted) are deleted, and those whose flags changed get their labels again ([ImapFolders.labels]);
 *  - the messages not stored yet, newest first, have their headers, flags, size and arrival time fetched, [batchSize]
 *    at a time, and are stored as Gmail's are (each its own thread; conversations join them by their Message-IDs,
 *    replies to one message not held with each other, or a reply with none by its subject).
 *
 * A first sync and a stopped one are the same round: what isn't stored is fetched, so a stopped sync carries on
 * where it was. [stop] is checked between batches, and inside every write ([write]). Nothing is ever written to the server: changes are [ImapChanges]'s,
 * and a folder is compared with the store under their lock ([ImapConnection.changing]).
 */
class ImapSync(
    private val connection: ImapConnection,
    private val store: MailStore,
    private val email: String,
    private val batchSize: Int = 200,
    private val log: (String) -> Unit = ::println,
    private val stop: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Deleted messages' files and search entries taken away: see [ForgetMessages]. */
    private val forget: ForgetMessages = { _, _ -> },
    /** Told of the messages each round brings, once they are stored: see [org.liberationdata.mail.sync.NewMail]. */
    private val arrived: (List<ParsedMessage>) -> Unit = {},
    /** Done as each round begins, before it asks its server for anything. */
    private val first: () -> Unit = {},
) : MailSync {
    override val progress = Progress()
    override val account: String = Ids.account(email, "imap")

    private fun check() {
        if (stop()) throw SyncStoppedException()
    }

    /**
     * [block], which writes to the store, not once [stop] says so: looked at under the store's lock, so that signing out
     * finds it written or it never is ([org.liberationdata.mail.sync.SyncEngine] does the same).
     */
    private fun <T> write(block: () -> T): T = store.alone {
        check()
        block()
    }

    override fun run() {
        progress.running = true
        progress.runStartedAt = clock()
        progress.lastError = null
        try {
            check()
            first()
            val started = clock()
            var acct = store.account(account) ?: AccountNode(id = account, provider = "imap", email = email, subjectsJoined = true, siblingsJoined = true).also { write { store.saveAccount(it) } }
            if (acct.firstSyncStartedAt == null) acct = acct.copy(firstSyncStartedAt = started).also { write { store.saveAccount(it) } }
            progress.phase = "folders"
            val chosen = ImapFolders.choose(listFolders())
            val states = store.folders(account).associateBy { it.role }
            // Counted before what is stored is read: a change made after it makes each folder read the store again.
            val changesSeen = connection.changesMade.get()
            val held = store.held(account).mapNotNull { h -> ImapFolders.parse(h.providerId)?.let { h to it } }.groupBy({ it.second.first }, { it.first })
            // A folder Mail synced that is gone from the server (or no longer marked): its messages go too.
            for (role in FolderRole.entries) if (role !in chosen && (states[role.id] != null || held[role] != null)) {
                store.deleteShortly(held[role].orEmpty().map { it.id }, forget, ::write)
                states[role.id]?.let { write { store.deleteFolder(it.id) } }
            }
            // Every folder the account has is known before any is read: a change made while the Inbox is still being
            // read (archive, trash, junk) finds its folder, rather than being told the account has none (#265). A
            // folder new to Mail is stored with its UIDVALIDITY as STATUS gives it, without opening it; one already
            // stored is left as it is, for its own turn to compare with the server. A STATUS refused (the folder gone
            // since LIST), or answered without UIDVALIDITY (Angus's -1, which its turn would take for a reset), leaves
            // the folder to be stored in its own turn, as before. A connection lost meanwhile ends the round, as it would
            // in any folder's turn, rather than signing in again for each folder left.
            val fresh = chosen.filterKeys { states[it.id] == null }.mapNotNull { (role, name) ->
                val uidValidity = try {
                    (connection.store().getFolder(name) as IMAPFolder).uidValidity
                } catch (e: MessagingException) {
                    if (e is StoreClosedException || e is FolderClosedException) throw e
                    -1L
                }
                if (uidValidity <= 0) return@mapNotNull null
                FolderNode(id = folderId(role), account = account, role = role.id, name = name, uidValidity = uidValidity)
                    .also { write { store.saveFolder(it) } }
            }.associateBy { it.role }
            var total = 0L
            var complete = true
            for ((role, name) in chosen.entries.sortedBy { it.key.ordinal }) {
                check()
                val f = syncFolder(role, name, states[role.id] ?: fresh[role.id], states[role.id] == null, held[role].orEmpty(), changesSeen)
                total += f.messages ?: 0
                complete = complete && f.complete == true
            }
            acct = (store.account(account) ?: acct).copy(
                phase = if (complete) "ready" else "fetching",
                messagesTotal = total,
                lastSyncAt = clock(),
                firstSyncFinishedAt = acct.firstSyncFinishedAt ?: if (complete) clock() else null,
            )
            write { store.saveAccount(acct) }
            if (complete && acct.subjectsJoined != true) {
                check()
                val joined = store.joinStoredSubjects(account, stop = stop)
                check()
                log("${Presets.label(connection.settings)}: joined $joined stored replies without threading headers by their subjects")
                acct = acct.copy(subjectsJoined = true).also { write { store.saveAccount(it) } }
            }
            // Every folder read: a split whose message another app moved finds it again, or goes with it.
            if (complete) write { store.settleSplits(account) }
            // Mail stored before replies to a message not held were joined with each other (#286): once, a batch of
            // messages to a transaction. It only joins threads' conversations: no message moves, and none is lost.
            if (acct.siblingsJoined != true) {
                check()
                val joined = store.joinStoredConversations(account, stop = stop)
                check()
                log("${Presets.label(connection.settings)}: joined the conversations of $joined stored messages again")
                write { store.saveAccount((store.account(account) ?: acct).copy(siblingsJoined = true)) }
            }
        } catch (e: SyncStoppedException) {
            throw e
        } catch (e: Exception) {
            progress.lastError = "${e.javaClass.simpleName}: ${e.message}"
            throw e
        } finally {
            progress.running = false
            progress.phase = "idle"
        }
    }

    private fun listFolders(): List<ListedFolder> = connection.store().defaultFolder.list("*").map { f ->
        val attributes = (f as? IMAPFolder)?.attributes?.toSet().orEmpty()
        ListedFolder(f.fullName, runCatching { f.separator }.getOrNull(), attributes)
    }

    private fun syncFolder(role: FolderRole, name: String, before: FolderNode?, firstTime: Boolean, heldBefore: List<MailStore.Held>, changesSeen: Long): FolderNode =
        connection.folder(name) { f ->
            progress.phase = role.id
            val uidValidity = f.uidValidity
            var state = before
            var held = heldBefore
            data class OnServer(val uid: Long, val labels: Set<String>)
            // Compared with the server under the changes' lock, so a message a change moves is never seen moved on the
            // server but not yet in the store. Changed since the round began, what is stored is read again; and a NOOP
            // brings what the server did meanwhile (a message moved in, or out) into the folder this sync has open.
            val (onServer, heldByUid) = connection.changing.withLock {
                if (connection.changesMade.get() != changesSeen) held = store.held(account).filter { ImapFolders.parse(it.providerId)?.first == role }
                f.doCommand { p -> p.noop(); null }
                if (state != null && (state!!.uidValidity != uidValidity || state!!.name != name)) {
                    log("${Presets.label(connection.settings)}: $name changed on the server (UIDVALIDITY), so its mail is read again")
                    store.deleteShortly(held.map { it.id }, forget, ::write)
                    held = emptyList()
                    state = null
                }
                if (state == null) {
                    state = FolderNode(id = folderId(role), account = account, role = role.id, name = name, uidValidity = uidValidity)
                    write { store.saveFolder(state!!) }
                }

                // Every message's UID and flags: what is there, and what changed.
                val all = f.messages
                f.fetch(all, FetchProfile().apply { add(UIDFolder.FetchProfileItem.UID); add(FetchProfile.Item.FLAGS) })
                check()
                val onServer = HashMap<Long, OnServer>(all.size * 2)
                for (m in all) {
                    if (m.isExpunged) continue
                    val flags = m.flags
                    if (flags.contains(Flags.Flag.DELETED)) continue
                    val uid = f.getUID(m)
                    onServer[uid] = OnServer(uid, Folders.labels(role, flags.contains(Flags.Flag.SEEN), flags.contains(Flags.Flag.FLAGGED)).toSet())
                }
                val heldByUid = HashMap<Long, MailStore.Held>()
                val stale = ArrayList<String>()
                for (h in held) {
                    val (_, v, uid) = ImapFolders.parse(h.providerId) ?: continue
                    if (v != uidValidity || uid !in onServer) stale += h.id else heldByUid[uid] = h
                }
                store.deleteShortly(stale, forget, ::write)
                val relabel = heldByUid.mapNotNull { (uid, h) -> onServer[uid]!!.labels.takeIf { it != h.labelIds }?.let { h.id to it } }.toMap()
                store.setLabelsShortly(account, relabel, ::write)
                onServer to heldByUid
            }

            // Drafts stored before Mail kept which message they answer: their headers are read again, once.
            for (batch in heldByUid.filterValues { it.answersUnread }.entries.chunked(batchSize)) {
                check()
                val headers = fetchHeaders(f, role, uidValidity, batch.map { it.key }).associate { it.id to it.headers }
                write { store.saveThreading(store.messages(batch.map { it.value.id }).mapNotNull { m -> headers[m.providerId]?.let(m::withThreading) }) }
            }

            // What isn't stored yet, newest first.
            // Mail's own copies of its drafts (#43) aren't the server's drafts: not fetched (nor stored: saveFetched).
            val copies = if (role == FolderRole.DRAFTS) store.draftCopies(account).providerIds else emptySet()
            val missing = onServer.keys.filter { it !in heldByUid && ImapFolders.providerId(role, uidValidity, it) !in copies }.sortedDescending()
            if (missing.isNotEmpty() && firstTime) log("${Presets.label(connection.settings)}: reading ${missing.size} messages in $name")
            var lastUid = maxOf(state!!.lastUid ?: 0, heldByUid.keys.maxOrNull() ?: 0)
            for (batch in missing.chunked(batchSize)) {
                check()
                val fetched = fetchHeaders(f, role, uidValidity, batch).map { Mapping.parse(account, it) }
                store.saveFetchedShortly(account, fetched, ::write)
                arrived(fetched)
                progress.fetchedThisRun.addAndGet(fetched.size.toLong())
                lastUid = maxOf(lastUid, batch.max())
                state = state!!.copy(lastUid = lastUid, lastSyncAt = clock())
                write { store.saveFolder(state!!) }
            }
            state = state!!.copy(lastUid = maxOf(lastUid, onServer.keys.maxOrNull() ?: 0), messages = onServer.size.toLong(), complete = true, lastSyncAt = clock())
            write { store.saveFolder(state!!) }
            state!!
        }

    private fun folderId(role: FolderRole) = "$account:f:${role.id}"

    companion object {
        /** The headers stored for every message: who, what, when, and the threading ones. */
        val HEADERS = listOf("From", "To", "Cc", "Reply-To", "Subject", "Date", "Message-ID", "In-Reply-To", "References", "Content-Type")

        /** Those of [HEADERS] with Message-IDs, which no one reads: left a character for each byte, as mail stored before #595 has them, so replies and moves still find it. */
        private val IDS = setOf("Message-ID", "In-Reply-To", "References")

        /**
         * The headers, flags, size and arrival time of [uids] in [f] (open), as a Gmail message would bring them: the
         * sync's, and the outbox's for the copy of a sent message in Sent.
         */
        fun fetchHeaders(f: IMAPFolder, role: FolderRole, uidValidity: Long, uids: List<Long>): List<GmailMessage> {
            val messages = f.getMessagesByUID(uids.toLongArray()).filterNotNull().filter { !it.isExpunged }.toTypedArray<Message>()
            val profile = FetchProfile().apply {
                add(UIDFolder.FetchProfileItem.UID)
                add(FetchProfile.Item.FLAGS)
                add(FetchProfile.Item.SIZE)
                add(IMAPFolder.FetchProfileItem.INTERNALDATE)
                HEADERS.forEach(::add)
            }
            f.fetch(messages, profile)
            return messages.map { it as IMAPMessage }.mapNotNull { m ->
                if (m.isExpunged) return@mapNotNull null
                val uid = f.getUID(m)
                val flags = m.flags
                if (flags.contains(Flags.Flag.DELETED)) return@mapNotNull null
                val id = ImapFolders.providerId(role, uidValidity, uid)
                val headers = HEADERS.mapNotNull { h -> m.getHeader(h)?.firstOrNull()?.let { h.lowercase(Locale.ROOT) to unfold(it).let { v -> if (h in IDS) v else Headers.utf8(v) } } }.toMap()
                GmailMessage(
                    id = id,
                    threadId = id,
                    labelIds = Folders.labels(role, flags.contains(Flags.Flag.SEEN), flags.contains(Flags.Flag.FLAGGED)),
                    snippet = null,
                    internalDate = m.receivedDate?.time,
                    sizeEstimate = m.size.takeIf { it >= 0 }?.toLong(),
                    mimeType = headers["content-type"]?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT),
                    headers = headers,
                )
            }
        }

        /**
         * A search for mail with [messageId], from the server or the store: as it is and, outside ASCII, also a character for
         * each byte: Angus compares with that itself where the server turns down such a search.
         */
        fun byMessageId(messageId: String): SearchTerm {
            val bare = Headers.utf8(messageId).trim().removePrefix("<").removeSuffix(">").trim()
            val read = String(bare.toByteArray(), Charsets.ISO_8859_1)
            return HeaderTerm("Message-ID", bare).let { if (read == bare) it else OrTerm(it, HeaderTerm("Message-ID", read)) }
        }

        /** A folded header on one line. */
        fun unfold(value: String) = value.replace(Regex("\r?\n(?=[ \t])"), "")
    }
}
