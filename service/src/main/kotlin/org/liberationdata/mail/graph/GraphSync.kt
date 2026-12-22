package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.JsonNode
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.FolderNode
import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.store.Folders
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.sync.ForgetMessages
import org.liberationdata.mail.sync.Looks
import org.liberationdata.mail.sync.MailSync
import org.liberationdata.mail.sync.NamesAgain
import org.liberationdata.mail.sync.Progress
import org.liberationdata.mail.sync.SyncStoppedException
import org.liberationdata.mail.sync.deleteMessages
import org.liberationdata.mail.sync.saveInPlace
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * A Microsoft account into the store through Graph. Its folders are synced as an IMAP account's are
 * ([FolderRole], [Folders.labels]): Inbox, Sent Items, Drafts, Archive, Deleted Items (Trash) and Junk Email (Spam),
 * each found by its well-known name; the person's own folders aren't synced. Each round, for each folder:
 *
 *  - its delta query, from the delta link the last round ended with ([FolderNode.delta]), else from the start, newest
 *    first (`$orderby=receivedDateTime desc`): each page stored as it comes, so the newest mail is there at once, and
 *    where the listing has got to kept after each, so a stopped one carries on;
 *  - a message not stored is stored as Gmail's are (its thread Graph's conversation, joined with the store's threading
 *    by its Message-ID); one stored gets its folder's labels and its read and flagged state again, so a message moved
 *    between folders (the same immutable id) is seen as a move;
 *  - a draft edited in Outlook keeps its id there, but is another message here ([draftId]), as on Gmail and IMAP: it is
 *    stored whole in place of the version before it, its text read again, and no draft here opened from that one takes
 *    it for its own (#343);
 *  - a message `@removed` from the folder (deleted, or moved out) is asked for by itself: gone, it is deleted; in another
 *    folder Mail syncs, it is moved there; in one it doesn't, it is taken off this computer;
 *  - a message Mail changed lately ([GraphClient.changedLately]) whose page says otherwise than the store is asked for
 *    by itself as well: the page may be behind Mail's change (asked for before it, or Graph's delta lagging after it,
 *    #266), or say a later change made in Outlook, and only the message itself tells which.
 *  - a message changed here while the round reads it, or asks for it, isn't stored as read then: it is asked for again
 *    in the same round, rather than left to the next, whose listing may no longer give a change made in Outlook (#369).
 *
 * Nothing is taken for gone on one listing (#209), nor on a folder's 404: when Graph no longer knows a delta link (410 Gone,
 * `syncStateNotFound`), the folder is listed again, and what was stored but not listed then is asked for by itself
 * before it is deleted. While a first listing takes long, the Inbox's newest messages are looked at when [Looks] says so.
 */
class GraphSync(
    private val graph: GraphClient,
    private val store: MailStore,
    private val email: String,
    private val log: (String) -> Unit = ::println,
    private val stop: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val forget: ForgetMessages = { _, _ -> },
    /** Told of the messages each round brings, once they are stored: see [org.liberationdata.mail.sync.NewMail]. */
    private val arrived: (List<ParsedMessage>) -> Unit = {},
    /** How many of the Inbox's newest messages a look during a first listing asks for. */
    private val lookSize: Int = 50,
    /** The most messages one round asks for again for the names in their To and Cc ([NamesAgain]), each by itself. */
    namesPerRound: Int = 200,
) : MailSync {
    override val progress = Progress()
    override val account: String = Ids.account(email, "microsoft")
    private val names = NamesAgain(store, namesPerRound, batchSize = 20, log)

    override val silentSince: Long? get() = graph.silentSince

    override fun retryNow() = graph.retryNow()

    /**
     * Drafts stored before each version had an id of its own ([draftId]) are listed again for it, once a run of Mail at
     * most: from the start, as Graph's links keep the fields they began with, and a link from before gives no `changeKey`.
     */
    private var draftsAgain = false

    private fun check() {
        if (stop()) throw SyncStoppedException()
    }

    /** [block], which writes to the store, not once [stop] says so: looked at under the store's lock, as [org.liberationdata.mail.imap.ImapSync] does. */
    private fun <T> write(block: () -> T): T = store.alone {
        check()
        block()
    }

    override fun run() = run(Looks.NONE)

    override fun run(looks: Looks) {
        progress.running = true
        progress.runStartedAt = clock()
        progress.lastError = null
        try {
            check()
            val started = clock()
            var acct = store.account(account) ?: AccountNode(id = account, provider = "microsoft", email = email, subjectsJoined = true).also { write { store.saveAccount(it) } }
            if (acct.firstSyncStartedAt == null) acct = acct.copy(firstSyncStartedAt = started).also { write { store.saveAccount(it) } }
            progress.phase = "folders"
            val folders = FolderRole.entries.associateWith { graph.folder(it) }
            check()
            // Every mailbox has an Inbox: without one Graph isn't answering for this mailbox (not one with mail, or
            // not reachable now), and nothing is taken for gone on that.
            if (folders[FolderRole.INBOX] == null) throw GraphException(404, "", "Graph gave no Inbox for this account")
            val states = store.folders(account).associateBy { it.role }
            val held = held()
            val synced = folders.mapNotNull { (role, f) -> f?.let { it.id to role } }.toMap()
            // A folder the account no longer has (Graph said 404): its messages are each asked for by themselves (#209),
            // and go only when gone or in a folder Mail doesn't sync (a deleted folder's mail is in Deleted Items).
            for ((role, f) in folders) if (f == null && (states[role.id] != null || held[role] != null)) {
                confirm(held[role].orEmpty().map { it.providerId }, synced)
                states[role.id]?.let { write { store.deleteFolder(it.id) } }
            }
            // Every folder the account has is known before any is listed: a change made while the Inbox is still being
            // read (archive, junk, trash) finds its folder, rather than being told the account has none (#258). New to
            // Mail, or Graph's id for it changed, a folder is listed from the start.
            val known = folders.entries.mapNotNull { (role, f) ->
                f ?: return@mapNotNull null
                role to (states[role.id]?.takeIf { it.name == f.id }
                    ?: FolderNode(id = folderId(role), account = account, role = role.id, name = f.id, uidValidity = 0).also { fresh -> write { store.saveFolder(fresh) } })
            }.toMap()
            val inbox = folders[FolderRole.INBOX]
            var total = 0L
            var complete = true
            for ((role, f) in folders.entries.sortedBy { it.key.ordinal }) {
                if (f == null) continue
                check()
                val state = syncFolder(f, known.getValue(role), synced, looks, inbox)
                total += state.messages ?: 0
                complete = complete && state.complete == true
            }
            acct = (store.account(account) ?: acct).copy(
                phase = if (complete) "ready" else "fetching",
                messagesTotal = total,
                lastSyncAt = clock(),
                firstSyncFinishedAt = acct.firstSyncFinishedAt ?: if (complete) clock() else null,
            )
            write { store.saveAccount(acct) }
            names.read(account, { write(it) }, looks) { unnamed ->
                unnamed.mapNotNull { m ->
                    check()
                    val n = try {
                        graph.recipients(m.providerId)
                    } catch (e: GraphException) {
                        // Refused for good, as Gmail's 400 is.
                        if (e.status != 400) throw e
                        null
                    }
                    n?.let { m.providerId to recipients(it) }
                }.toMap()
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

    /** What is stored, by the folder its labels put it in. */
    private fun held(): Map<FolderRole, List<MailStore.Held>> = store.held(account).groupBy { Folders.roleOf(it.labelIds) }

    /** One folder's delta query, page by page, to its end. [looks] are made between pages, in [inbox]. */
    private fun syncFolder(f: GraphFolder, before: FolderNode, synced: Map<String, FolderRole>, looks: Looks, inbox: GraphFolder?): FolderNode {
        val role = f.role
        progress.phase = role.id
        val heldHere = held()[role].orEmpty().associateBy { it.providerId }
        var state = before
        // Listed from the start with mail already stored here (new to Mail, or Graph's id for it changed): what is
        // stored is confirmed at the end. Looked at now, not when the folder was first known: a change may have put
        // mail here since.
        if (state.delta == null && state.relisting != true && heldHere.isNotEmpty()) state = state.copy(relisting = true).also { write { store.saveFolder(it) } }
        if (role == FolderRole.DRAFTS && state.delta != null && !draftsAgain && heldHere.values.any { it.id == Ids.message(account, it.providerId) }) {
            draftsAgain = true
            state = state.copy(delta = null, relisting = true, complete = false).also { write { store.saveFolder(it) } }
        }
        if (state.delta == null && heldHere.isEmpty()) log("Microsoft: reading ${f.total ?: "the"} messages in ${role.id}")
        val seen = HashSet<String>()
        while (true) {
            check()
            val page = try {
                graph.delta(f.id, state.delta)
            } catch (e: DeltaExpiredException) {
                // Turned away from the start too: listing again would only be turned away again, for ever.
                if (state.delta == null) throw GraphException(410, "", "Graph wouldn't list ${role.id} from the start")
                log("Microsoft: ${role.id}'s delta link expired, so it is listed again (nothing is deleted before it is asked for)")
                state = state.copy(delta = null, relisting = true, complete = false)
                write { store.saveFolder(state) }
                seen.clear()
                continue
            }
            val items = page.items.associateBy { it.path("id").asText() }.filterKeys { it.isNotEmpty() }
            val removed = items.filterValues { it.has("@removed") }.keys
            val present = items.filterValues { !it.has("@removed") }
            seen += present.keys
            progress.listed.addAndGet(present.size.toLong())

            // Read, and what isn't on the page asked for, with the messages a change here stores meanwhile watched: those
            // are newer than what is read of them, so they are asked for again instead (#369).
            var fresh = emptyList<ParsedMessage>()
            var again = emptyList<String>()
            val read = store.askThenWrite({ read(f, present, items.keys) }) { read, changedHere ->
                fun newer(id: String) = read.stored[id]?.id in changedHere
                fresh = read.fresh.filterNot { newer(it.node.providerId) }
                val relabel = read.relabel.filterKeys { !newer(it) }.mapKeys { read.stored.getValue(it.key).id }
                again = (read.fresh.map { it.node.providerId } + read.relabel.keys).filter(::newer)
                write {
                    if (fresh.isNotEmpty()) store.saveInPlace(account, fresh, forget)
                    if (relabel.isNotEmpty()) store.setLabels(account, relabel)
                }
            }
            if (fresh.isNotEmpty()) {
                arrived(fresh)
                progress.fetchedThisRun.addAndGet(fresh.size.toLong())
            }
            // Removed from this folder, and still in it here, or changed lately and said otherwise: asked for by itself.
            confirm(removed.filter { it in read.here } + read.ask + again, synced)

            val ended = page.next == null
            state = state.copy(
                delta = page.next ?: page.deltaLink ?: state.delta,
                lastSyncAt = clock(),
                messages = if (ended) f.total ?: state.messages else state.messages,
            )
            if (!ended) {
                write { store.saveFolder(state) }
                if (inbox != null && looks.due()) look(looks, inbox)
                continue
            }
            if (state.relisting == true) {
                // Listed again: what is stored here but wasn't listed is asked for by itself before anything goes.
                confirm(held()[role].orEmpty().map { it.providerId }.filter { it !in seen }, synced)
            }
            state = state.copy(complete = true, relisting = null)
            write { store.saveFolder(state) }
            return state
        }
    }

    /** What a page of a folder's listing comes to, by Graph's ids: [here], those stored in this folder, of [stored]. */
    private class Read(
        val stored: Map<String, MailStore.Held>,
        val here: Map<String, MailStore.Held>,
        val fresh: List<ParsedMessage>,
        val relabel: Map<String, Set<String>>,
        val ask: List<String>,
    )

    /** What to make of [present], a page of [f]'s messages, those [listed] on it stored or not. Writes nothing. */
    private fun read(f: GraphFolder, present: Map<String, JsonNode>, listed: Collection<String>): Read {
        val role = f.role
        // This page's messages as stored by now, not as the listing began: an earlier page, a look, or a change here
        // may have stored one since, or changed it (#348).
        val stored = store.held(account, listed).associateBy { it.providerId }
        val here = stored.filterValues { Folders.roleOf(it.labelIds) == role }
        // Those Mail changed lately, looked at after the store: a change is noted before it is stored, so none read
        // above is missed. A page saying otherwise may be behind Mail's change, asked for before it or lagging after
        // it (#266), or say a later change made elsewhere (moved back in Outlook): only the message asked for by
        // itself can tell, so it is.
        val lately = present.keys.filter(graph::changedLately).toSet()
        val fresh = ArrayList<ParsedMessage>()
        val relabel = HashMap<String, Set<String>>()
        val ask = ArrayList<String>()
        for ((id, n) in present) {
            if (id in lately) {
                val now = stored[id]
                // A draft Mail flagged, or put in the Trash, is another version too, by its id: stored as the message itself says it is now.
                if (now != null && !otherVersion(now, n, role)) {
                    if (labels(n, role, now.labelIds).toSet() != now.labelIds) ask += id
                    continue
                }
                // Not stored (given another id by the change, or gone from here since): stored only if it is here still.
                val whole = graph.message(id)?.takeIf { it.path("parentFolderId").asText() == f.id }
                if (whole != null) fresh += parse(account, whole, role) else if (now != null) ask += id
                continue
            }
            val h = here[id]
            if (h == null || otherVersion(h, n, role)) {
                // A change Graph gives without the message's fields: it is asked for whole.
                val whole = if (n.hasNonNull("receivedDateTime")) n else graph.message(id) ?: continue
                fresh += parse(account, whole, role)
            } else {
                val labels = labels(n, role, h.labelIds).toSet()
                if (labels != h.labelIds) relabel[id] = labels
            }
        }
        return Read(stored, here, fresh, relabel, ask)
    }

    /**
     * Messages [ids] (Graph's), stored in a folder whose listing says they left it (or didn't list them), each asked for
     * by itself: gone from the mailbox, deleted; in a folder Mail syncs, moved there; in another, taken off this computer.
     * A draft is stored whole as it is now, in place of the version here: it may have been edited before it was sent (#355).
     * One changed here while it was asked for is asked for again: what was read of it is from before (#369).
     */
    private fun confirm(ids: List<String>, synced: Map<String, FolderRole>) {
        for (batch in ids.distinct().chunked(CONFIRMED_AT_ONCE)) {
            var left = batch
            while (left.isNotEmpty()) left = confirmed(left, synced)
        }
    }

    /** [confirm] for [ids], once: gives those to ask for again. */
    private fun confirmed(ids: List<String>, synced: Map<String, FolderRole>): List<String> {
        var again = emptyList<String>()
        var whole = emptyList<ParsedMessage>()
        store.askThenWrite({
            store.held(account, ids).map { h ->
                check()
                h to graph.message(h.providerId)
            }
        }) { asked, changedHere ->
            val (newer, rest) = asked.partition { (h, _) -> h.id in changedHere }
            again = newer.map { (h, _) -> h.providerId }
            val gone = ArrayList<String>()
            val moved = HashMap<String, Set<String>>()
            val replaced = ArrayList<ParsedMessage>()
            for ((h, n) in rest) {
                val role = n?.path("parentFolderId")?.asText()?.let(synced::get)
                if (role == null) gone += h.id
                else if (otherVersion(h, n, role)) replaced += parse(account, n, role)
                else labels(n, role, h.labelIds).toSet().takeIf { it != h.labelIds }?.let { moved[h.id] = it }
            }
            whole = replaced
            write {
                if (gone.isNotEmpty()) store.deleteMessages(gone, forget)
                if (moved.isNotEmpty()) store.setLabels(account, moved)
                if (whole.isNotEmpty()) store.saveInPlace(account, whole, forget)
            }
        }
        if (whole.isNotEmpty()) arrived(whole)
        return again
    }

    /**
     * Whether [h] is a version of a draft that message [n], in [role]'s folder, no longer is: edited since, or out of
     * Drafts, where only Graph's id names it (#355, #358).
     */
    private fun otherVersion(h: MailStore.Held, n: JsonNode, role: FolderRole): Boolean =
        h.id != if (role == FolderRole.DRAFTS) draftId(account, n) else Ids.message(account, h.providerId)

    /** A look for new mail during a long first listing: the Inbox's newest messages, those not stored yet stored. */
    private fun look(looks: Looks, inbox: GraphFolder) {
        looks.began()
        val heldIds = store.held(account).map { it.providerId }.toHashSet()
        val fresh = graph.newest(inbox.id, lookSize).filter { it.path("id").asText() !in heldIds }.map { Mapping.parse(account, message(it, FolderRole.INBOX)) }
        if (fresh.isNotEmpty()) {
            write { store.saveFetched(account, fresh) }
            arrived(fresh)
            progress.fetchedThisRun.addAndGet(fresh.size.toLong())
        }
        looks.worked()
    }

    private fun folderId(role: FolderRole) = "$account:f:${role.id}"

    companion object {
        /** How many messages are asked for by themselves before what is said of them is stored. */
        private const val CONFIRMED_AT_ONCE = 100

        private val RFC_1123 = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)

        /**
         * A message's labels from what Graph says of it: [role]'s, unread when `isRead` is false, starred when its flag
         * is `flagged`. A change that leaves one of those out keeps what [before] had of it.
         */
        fun labels(n: JsonNode, role: FolderRole, before: Set<String> = emptySet()): List<String> {
            val (seen, flagged) = readAndFlagged(n, "UNREAD" !in before, "STARRED" in before)
            return Folders.labels(role, seen, flagged)
        }

        /** Whether Graph says message [n] is read, and flagged; one it leaves out is [seen] or [flagged] still. */
        fun readAndFlagged(n: JsonNode, seen: Boolean, flagged: Boolean): Pair<Boolean, Boolean> = Pair(
            n.path("isRead").takeIf { it.isBoolean }?.asBoolean() ?: seen,
            n.path("flag").path("flagStatus").takeIf { it.isTextual }?.asText()?.let { it == "flagged" } ?: flagged,
        )

        /** [n] as it is stored, from the folder of [role]: a draft under its version's own id. */
        fun parse(account: String, n: JsonNode, role: FolderRole): ParsedMessage {
            val m = Mapping.parse(account, message(n, role))
            return if (role == FolderRole.DRAFTS) m.copy(node = m.node.copy(id = draftId(account, n))) else m
        }

        /** The store's id of draft [n] as it is now: Graph's id, and what its `changeKey` makes, new with every change. */
        fun draftId(account: String, n: JsonNode): String {
            val key = n.path("changeKey").asText("").ifEmpty { null } ?: return Ids.message(account, n.path("id").asText())
            val version = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
            return Ids.message(account, "${n.path("id").asText()}~$version")
        }

        /**
         * A Graph message (its delta fields, [GraphClient.SELECT]) as a Gmail message would come, for [Mapping.parse]:
         * the immutable id, the conversation as its thread, headers made from its fields.
         */
        fun message(n: JsonNode, role: FolderRole): GmailMessage {
            val id = n.path("id").asText()
            val received = n.path("receivedDateTime").asText(null)?.let { runCatching { Instant.parse(it) }.getOrNull() }
            val sent = n.path("sentDateTime").asText(null)?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: received
            val headers = buildMap {
                address(n.path("from"))?.let { put("from", it) }
                putAll(recipients(n))
                addresses(n.path("replyTo"))?.let { put("reply-to", it) }
                n.path("subject").asText(null)?.let { put("subject", it.replace(Regex("[\r\n]+"), " ")) }
                sent?.let { put("date", RFC_1123.format(it)) }
                n.path("internetMessageId").asText(null)?.takeIf { it.isNotBlank() }?.let { put("message-id", it) }
            }
            return GmailMessage(
                id = id,
                threadId = n.path("conversationId").asText("").ifEmpty { id },
                labelIds = labels(n, role),
                snippet = n.path("bodyPreview").asText(null)?.takeIf { it.isNotBlank() },
                internalDate = received?.toEpochMilli(),
                sizeEstimate = null,
                // What a message with files is in MIME, so it is shown with a paper clip as Gmail's are.
                mimeType = if (n.path("hasAttachments").asBoolean(false)) "multipart/mixed" else null,
                headers = headers,
            )
        }

        /** Whom message [n] went to, as its To and Cc headers. */
        private fun recipients(n: JsonNode): Map<String, String> = buildMap {
            addresses(n.path("toRecipients"))?.let { put("to", it) }
            addresses(n.path("ccRecipients"))?.let { put("cc", it) }
        }

        private fun addresses(list: JsonNode): String? = list.mapNotNull(::address).ifEmpty { null }?.joinToString(", ")

        /** `{"emailAddress": {"name": …, "address": …}}` as a header's `"Name" <address>`. */
        private fun address(n: JsonNode): String? {
            val a = n.path("emailAddress")
            val address = a.path("address").asText("").trim().ifEmpty { return null }
            val name = a.path("name").asText("").trim().takeIf { it.isNotEmpty() && !it.equals(address, ignoreCase = true) }
            return if (name == null) "<$address>" else "\"${name.replace("\\", "\\\\").replace("\"", "\\\"")}\" <$address>"
        }
    }
}
