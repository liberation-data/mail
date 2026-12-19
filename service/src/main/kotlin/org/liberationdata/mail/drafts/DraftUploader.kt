package org.liberationdata.mail.drafts

import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.Addresses
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.OutgoingMessage
import org.liberationdata.mail.html.HtmlSafety
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.sync.ForgetMessages
import org.liberationdata.mail.sync.deleteMessages
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock

/**
 * Keeps one account's drafts in its own Drafts (#43): on a thread of its own, it reads the store and makes each copy
 * follow its draft, slower than the page saves it (see docs/ARCHITECTURE.md, "The copy in the account's Drafts").
 *
 *  - A draft is uploaded [quietMillis] after it was last kept, at most [maxWaitMillis] after its first revision not
 *    yet uploaded, and at once once its window has closed; [flush] uploads every one due or not (quitting).
 *  - Removals owed (a tombstone's handle: Discard; an IMAP send) are made; a copy in this account of a draft now
 *    sent from another is removed here.
 *  - A draft opened from one made elsewhere ([DraftNode.adopt]) takes that one's handle.
 *  - Before a copy is replaced it is checked; changed or gone elsewhere, the conflict rule decides (ARCHITECTURE).
 *    Every [checkEveryMillis] each closed draft whose copy is up to date is checked the same way (never on a flush:
 *    quitting removes nothing here).
 *
 * Failures never touch the draft: each is tried again after [retryMillis] (by draft), and a refused sign-in stops the
 * uploader until the account's next run. The log names draft ids, counts and the kind of error only.
 */
class DraftUploader(
    val account: String,
    private val store: MailStore,
    private val server: DraftServer,
    /** The name set in Mail for an address, if any: the copy's From, as a send's. */
    private val nameFor: (String) -> String? = { null },
    private val forget: ForgetMessages = { _, _ -> },
    private val log: (String) -> Unit = ::println,
    private val quietMillis: Long = 15_000,
    private val maxWaitMillis: Long = 60_000,
    private val checkEveryMillis: Long = 5 * 60_000,
    private val retryMillis: List<Long> = listOf(30_000, 60_000, 120_000, 300_000, 600_000),
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val email = Ids.emailOf(account)
    private val lock get() = ServerDraftLocks.of(account)
    private val wake = LinkedBlockingQueue<Unit>()
    private val flushes = LinkedBlockingQueue<CompletableFuture<Unit>>()

    /** When each draft's oldest revision not yet uploaded was first seen. */
    private val firstPending = HashMap<String, Long>()

    /** Failures by draft (or tombstone) id: how many in a row, and when to try again. */
    private val failures = HashMap<String, Pair<Int, Long>>()
    private var lastCheck = 0L

    @Volatile private var stopped = false

    /** The account's sign-in was refused: nothing more is uploaded this run. */
    @Volatile var refused = false
        private set

    @Volatile private var thread: Thread? = null

    fun start(): DraftUploader {
        thread = Thread({ loop() }, "drafts ${Ids.providerOf(account)}").apply { isDaemon = true; start() }
        return this
    }

    /** A draft was kept, discarded or sent: the uploader reads the store again. */
    fun wake() {
        wake.offer(Unit)
    }

    /** Uploads every draft not yet uploaded and makes the removals owed, now; waits [millis] at most. */
    fun flush(millis: Long) {
        if (thread == null || stopped || refused) return
        val done = CompletableFuture<Unit>()
        flushes.offer(done)
        wake.offer(Unit)
        runCatching { done.get(millis, TimeUnit.MILLISECONDS) }
    }

    /** Stops it: nothing more is uploaded (signing out, a new run). */
    override fun close() {
        stopped = true
        wake.offer(Unit)
        thread?.join(2_000)
    }

    private fun loop() {
        while (!stopped && !refused) {
            val asked = generateSequence { flushes.poll() }.toList()
            val next = try {
                round(all = asked.isNotEmpty())
            } catch (e: Exception) {
                log("Drafts: a round stopped (${e.javaClass.simpleName})")
                clock() + retryMillis.first()
            }
            asked.forEach { it.complete(Unit) }
            if (stopped || refused) break
            wake.poll(maxOf(1, next - clock()), TimeUnit.MILLISECONDS)
            wake.clear()
        }
        generateSequence { flushes.poll() }.forEach { it.complete(Unit) }
    }

    /** One look at the store: what is due is done. Gives when to look again. [all]: due or not (a flush). */
    internal fun round(all: Boolean = false): Long {
        val now = clock()
        var next = now + checkEveryMillis
        fun later(at: Long) {
            next = minOf(next, at)
        }

        for (g in store.owedDraftRemovals(account)) {
            if (stopped || refused) return next
            if (waiting(g.id, now, all) == null) {
                later(failures.getValue(g.id).second)
                continue
            }
            attempt(g.id, "removed from") { removeOwed(g) }
            failures[g.id]?.let { later(it.second) }
        }

        val drafts = store.drafts()
        firstPending.keys.retainAll(drafts.filter { it.account == account }.map { it.id }.toSet())
        for (d in drafts) {
            if (stopped || refused) return next
            // Its copy is here but it now goes from another account: the copy goes from here (the other makes its own).
            if (d.serverAccount == account && d.account != account) {
                if (waiting(d.id, now, all) == null) later(failures.getValue(d.id).second)
                else attempt(d.id, "moved from") { moveAway(d.id) }
                failures[d.id]?.let { later(it.second) }
                continue
            }
            if (d.account != account) continue
            // Its copy is still in the account it went from before: made here once that one has removed it.
            if (d.serverAccount != null && d.serverAccount != account) continue
            if (d.adopt != null && d.serverId == null && d.serverMessageId == null) {
                if (waiting(d.id, now, all) == null) {
                    later(failures.getValue(d.id).second)
                    continue
                }
                attempt(d.id, "adopted from") { adopt(d.id) }
            }
            val kept = store.draft(d.id) ?: continue
            if (kept.rev <= kept.serverRev) {
                firstPending.remove(d.id)
                continue
            }
            val first = firstPending.getOrPut(d.id) { now }
            val due = if (all || !kept.open) now else minOf(kept.modifiedAt + quietMillis, first + maxWaitMillis)
            val retry = failures[d.id]?.second
            val at = maxOf(due, if (all) now else retry ?: 0)
            if (at > now) {
                later(at)
                continue
            }
            attempt(d.id, "copied to") { upload(d.id) }
            failures[d.id]?.let { later(it.second) }
        }

        // Not on a flush: quitting only pushes what is left, and never removes a draft here (rule 3).
        if (!all && now - lastCheck >= checkEveryMillis) {
            lastCheck = now
            check()
        }
        return next
    }

    /** Null when [id] waits for its retry (not on a flush); else Unit. */
    private fun waiting(id: String, now: Long, all: Boolean): Unit? {
        val at = failures[id]?.second ?: return Unit
        return if (all || at <= now) Unit else null
    }

    private fun attempt(id: String, what: String, block: () -> Unit) {
        try {
            block()
            failures.remove(id)
        } catch (e: DraftSignInRefused) {
            refused = true
            log("Drafts: the account's sign-in was turned down, so drafts stay on this computer until it is signed in to again")
        } catch (e: NoDraftsFolder) {
            fail(id, e, "Drafts: the account has no Drafts folder Mail can find; draft $id stays on this computer only", quiet = failures.containsKey(id))
        } catch (e: Exception) {
            fail(id, e, "Drafts: draft $id couldn't be $what the account's Drafts (${e.javaClass.simpleName})")
        }
    }

    private fun fail(id: String, e: Exception, words: String, quiet: Boolean = false) {
        val n = (failures[id]?.first ?: 0) + 1
        val wait = retryMillis[minOf(n - 1, retryMillis.size - 1)]
        failures[id] = n to clock() + wait
        if (!quiet) log("$words; trying again in ${wait / 1000} s")
    }

    // ---- the work, each under the account's draft lock --------------------------------------------------------------

    private fun upload(id: String): Unit = lock.withLock {
        val d = store.draft(id)?.takeIf { copiedHere(it) && it.rev > it.serverRev } ?: return
        var h = handleOf(d)
        // A copy whose making's answer was lost: found by its Message-ID, it is ours; not found, it is made now.
        if (h != null && h.id == null) h = server.find(h.messageId)
        val made = if (h?.id != null) {
            when (server.state(h)) {
                CopyState.SAME -> server.replace(h, copyOf(d, h.messageId))
                // Changed, sent or missing elsewhere, and changed here since (rev > serverRev): both are kept. The
                // server's stays as it is; this one is a new copy.
                CopyState.CHANGED, CopyState.SENT, CopyState.MISSING -> create(d, fresh = true) ?: return
            }
        } else {
            create(d, fresh = false) ?: return
        }
        record(d.id, made, d.rev)
    }

    /** Whether draft [d]'s copy is this account's to make: it goes from here, and no copy is left in another account. */
    private fun copiedHere(d: DraftNode) = d.account == account && (d.serverAccount == null || d.serverAccount == account)

    /**
     * A new copy of [d], its Message-ID written to the store before it is made ([fresh]: a new one, not [d]'s own).
     * Null, none made, when the draft went or moved to another account while the server was asked about its copy.
     */
    private fun create(d: DraftNode, fresh: Boolean): CopyHandle? {
        val mid = d.serverMessageId?.takeIf { !fresh && d.serverAccount == account } ?: Outgoing.draftMessageId(email)
        val kept = store.updateDraft(d.id) { if (!copiedHere(it)) it else it.copy(serverAccount = account, serverId = null, serverMessage = null, serverMessageId = mid) }
        if (kept == null || !copiedHere(kept)) return null
        return server.create(copyOf(d, mid), mid)
    }

    /**
     * The copy [h] of draft [id], at revision [rev], kept on the draft; the draft gone meanwhile (sent, discarded), its
     * removal owed. Not when the account was signed out meanwhile (this run stopped: perhaps signed in to again since):
     * its copies stay in its Drafts, the only text left, listed as the server's drafts, and a draft that goes from
     * another account by then keeps the copy made there. One transaction, so no Undo or sign-out comes in between.
     */
    private fun record(id: String, h: CopyHandle, rev: Long) {
        val ours = store.transaction {
            // Signing out clears the handle: one still this account's is the copy just made or replaced.
            val kept = store.updateDraft(id) {
                if (it.serverAccount != account) it
                else it.copy(serverId = h.id, serverMessage = h.message, serverMessageId = h.messageId, serverRev = rev, adopt = null)
            }
            when {
                kept != null -> kept.serverAccount == account
                // A sign-out stops the run before it deletes the account's drafts.
                stopped || store.account(account) == null -> false
                else -> {
                    store.oweDraftRemoval(id, account, h.id, h.message, h.messageId)
                    true
                }
            }
        }
        firstPending.remove(id)
        if (ours) forgetStored(h)
    }

    /** The sync may have stored the copy before its handle was kept: it isn't the server's draft, so it goes. */
    private fun forgetStored(h: CopyHandle) {
        val pid = server.storedAs(h) ?: return
        val stored = store.messages(listOf(Ids.message(account, pid)))
        if (stored.isNotEmpty()) store.deleteMessages(stored.map { it.id }, forget)
    }

    private fun removeOwed(g: DraftTombstoneNode): Unit = lock.withLock {
        val now = store.draftTombstone(g.id)?.takeIf { it.serverAccount == account } ?: return
        val mid = now.serverMessageId
        if (now.serverId != null || mid != null) server.remove(CopyHandle(now.serverId, now.serverMessage, mid ?: ""))
        store.draftRemovalDone(g.id, account)
    }

    private fun moveAway(id: String): Unit = lock.withLock {
        val d = store.draft(id)?.takeIf { it.serverAccount == account && it.account != account } ?: return
        handleOf(d)?.let { server.remove(it) }
        // Only while the copy is still this account's: signed out meanwhile, the account it goes from may have made its own.
        store.updateDraft(id) { if (it.serverAccount != account) it else it.copy(serverAccount = null, serverId = null, serverMessage = null, serverMessageId = null, serverRev = 0) }
        // The account it goes from now makes its copy.
        firstPending.remove(id)
    }

    private fun adopt(id: String): Unit = lock.withLock {
        val d = store.draft(id)?.takeIf { it.adopt != null && it.serverId == null && it.serverMessageId == null } ?: return
        val m = store.messages(listOf(d.adopt!!)).firstOrNull()?.takeIf { it.account == account && d.account == account && Gmail.DRAFT in it.labelIds.orEmpty() && copyHoldsAll(it, d) }
        val h = m?.let { server.adopt(it) }
        val kept = store.updateDraft(id) {
            // As it is now: its From or an address may have changed while the server was asked.
            if (m == null || h == null || it.account != account || !copyHoldsAll(m, it)) it.copy(adopt = null)
            else it.copy(adopt = null, serverAccount = account, serverId = h.id, serverMessage = h.message, serverMessageId = h.messageId, serverRev = 0)
        }
        // Now this computer's draft: listed once, as it. Not when the draft went meanwhile (discarded, sent, signed out):
        // then nothing took its place, and it stays the server's draft, listed.
        if (m != null && h != null && kept?.serverId == h.id) store.deleteMessages(listOf(m.id), forget)
    }

    /**
     * Whether Mail's copy can stand in for draft [m] made elsewhere without dropping anything: its copy holds only text
     * and HTML (no files, no inline pictures), isn't a reply (Compose opens one made elsewhere as a new message), and
     * every address [m] goes to is still one draft [d] goes to (the page can't tell a draft to the account's own address
     * from one to no one, and leaves the address out). Else it isn't adopted: the server's draft stays as it is, and this one is a copy of its own. A Bcc is the
     * provider's to look for ([DraftServer.adopt]): it isn't stored.
     *
     * One part of text holds nothing else. A multipart/alternative may hold a picture in a multipart/related inside it
     * (Apple Mail writes them so), which its type doesn't show: adopted only once its body has been read and no part
     * of it was kept as a file or an inline picture. Any other type isn't.
     */
    private fun copyHoldsAll(m: org.liberationdata.mail.store.MessageNode, d: DraftNode): Boolean {
        if (m.inReplyTo != null || !m.references.isNullOrEmpty() || m.hasAttachments == true) return false
        val kept = listOf(d.to, d.cc, d.bcc).flatMap { Addresses.lenient(it) }.map { it.email.lowercase() }.toSet()
        if ((m.toEmails.orEmpty() + m.ccEmails.orEmpty()).any { it.lowercase() !in kept }) return false
        val type = m.mimeType?.lowercase()
        return when {
            type == null || type.startsWith("text/") -> true
            type == "multipart/alternative" -> m.bodyFetched == true && store.attachmentsOf(listOf(m.id))[m.id].isNullOrEmpty()
            else -> false
        }
    }

    /**
     * Each closed draft whose copy is up to date, checked: one changed or sent elsewhere was finished there, so it goes
     * from here (rule 3). One whose copy is only missing (nothing says why: deleted elsewhere, or a renamed or another
     * Drafts folder, a new UIDVALIDITY) is kept and unlinked: it makes a new copy once it changes. An open one is
     * never checked here.
     */
    private fun check() {
        val linked = store.drafts().filter { it.account == account && it.serverAccount == account && it.serverId != null && it.rev <= it.serverRev && !it.open }
        for (d in linked) {
            if (stopped || refused) return
            attempt(d.id, "checked in") {
                lock.withLock {
                    val h = store.draft(d.id)?.takeIf { it.serverId == d.serverId && it.rev == d.rev }?.let(::handleOf) ?: return@withLock
                    when (server.state(h)) {
                        CopyState.SAME -> Unit
                        CopyState.CHANGED, CopyState.SENT -> settleElsewhere(d.id, d.rev)
                        CopyState.MISSING -> {
                            unlink(d.id, d.rev)
                            log("Drafts: draft ${d.id}'s copy isn't in the account's Drafts where Mail left it, and nothing says it was sent or changed there, so it is kept here")
                        }
                    }
                }
            }
        }
    }

    /** Draft [id]'s copy was changed or sent elsewhere while it was unchanged here at [rev]: rule 3. */
    private fun settleElsewhere(id: String, rev: Long): Unit = store.transaction {
        val now = store.draft(id) ?: return@transaction
        if (now.rev == rev && !now.open) {
            store.removeDraft(id, DraftTombstoneNode.DISCARDED, owesCopy = false)
            log("Drafts: draft $id was changed or sent in the account's Drafts elsewhere, so it is removed here")
        } else {
            unlink(id, rev)
        }
    }

    /** Draft [id] no longer names a copy in this account: it makes a new one once it changes past [rev]. */
    private fun unlink(id: String, rev: Long) {
        store.updateDraft(id) { if (it.serverAccount != account) it else it.copy(serverAccount = null, serverId = null, serverMessage = null, serverMessageId = null, serverRev = rev) }
    }

    private fun handleOf(d: DraftNode): CopyHandle? =
        if (d.serverAccount == account && (d.serverId != null || d.serverMessageId != null)) CopyHandle(d.serverId, d.serverMessage, d.serverMessageId ?: "") else null

    /** The copy's message: as a send would write it, with Bcc, recipients that aren't addresses yet left out. */
    private fun copyOf(d: DraftNode, messageId: String): CopyMessage {
        val reply = d.inReplyTo?.let { store.messages(listOf(it)).firstOrNull()?.takeIf { m -> m.account == account } }
        val message = OutgoingMessage(
            from = Address(email, nameFor(email)),
            to = Addresses.lenient(d.to),
            cc = Addresses.lenient(d.cc),
            bcc = Addresses.lenient(d.bcc),
            subject = d.subject,
            text = HtmlSafety.text(d.html),
            html = d.html,
            inReplyTo = reply?.messageId,
            references = reply?.references.orEmpty(),
            messageId = messageId,
            draft = true,
        )
        val thread = reply?.let { store.thread(it.threadId)?.providerId }
        return CopyMessage(Outgoing.rfc5322(message).toByteArray(StandardCharsets.UTF_8), thread)
    }
}
