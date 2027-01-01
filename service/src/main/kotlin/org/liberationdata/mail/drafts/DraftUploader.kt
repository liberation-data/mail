package org.liberationdata.mail.drafts

import org.liberationdata.mail.accounts.KeyringNotOpenException
import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.Addresses
import org.liberationdata.mail.gmail.FilesOf
import org.liberationdata.mail.gmail.Headers
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.NO_FILES
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.OutgoingMessage
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.html.HtmlSafety
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.Answered
import org.liberationdata.mail.store.DraftCopyNode
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.sync.ContentFetcher
import org.liberationdata.mail.sync.ForgetMessages
import org.liberationdata.mail.sync.deleteMessages
import org.liberationdata.mail.sync.saveInPlace
import java.net.ConnectException
import java.net.http.HttpConnectTimeoutException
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
 *  - What is in the account's Drafts is kept on its own nodes ([DraftCopyNode]), which only this uploader and the
 *    account's send write. One whose draft is gone (discarded, sent), or goes from another account now, is removed.
 *  - A copy carries its draft's files (#157), sent again only once the words or the files have changed; one with [LARGE]
 *    files or more, still being written, [largeQuietMillis] after it was last kept, not at each pause in typing.
 *  - A draft whose files its account's copy can't hold ([DraftServer.filesLimit], [CopyTooLarge]) has none: the copy it had
 *    is removed, as it would look current without them, and one is made again once they fit. [keptHere] says so.
 *  - A draft opened from one made elsewhere ([DraftNode.adopt]) takes that one as its copy.
 *  - Before a copy is replaced it is checked; changed or gone elsewhere, the conflict rule decides (ARCHITECTURE).
 *    Every [checkEveryMillis] each closed draft whose copy is up to date is checked the same way (never on a flush:
 *    quitting removes nothing here; before signing out, only for copies no longer there).
 *  - A draft whose copy has gone may have been sent on another device, under another Message-ID (#179): a message like it is
 *    looked for in Sent ([likelySent]). Found, the draft stays, and says so; Send asks first ([sentElsewhere]).
 *
 * Failures never touch the draft: each is tried again after [retryMillis] (by draft), and a refused sign-in stops the
 * uploader until the account's sync works again ([signInWorks]) or its next run. The log names draft ids, counts and the kind of error only.
 */
class DraftUploader(
    val account: String,
    private val store: MailStore,
    private val server: DraftServer,
    /** The name set in Mail for an address, if any: the copy's From, as a send's. */
    private val nameFor: (String) -> String? = { null },
    private val forget: ForgetMessages = ForgetMessages { _, _ -> },
    private val log: (String) -> Unit = ::println,
    private val quietMillis: Long = 15_000,
    private val maxWaitMillis: Long = 60_000,
    private val checkEveryMillis: Long = 5 * 60_000,
    private val retryMillis: List<Long> = listOf(30_000, 60_000, 120_000, 300_000, 600_000),
    private val largeQuietMillis: Long = 2 * 60_000,
    private val largeMaxWaitMillis: Long = 10 * 60_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val filesOf: FilesOf = NO_FILES,
    /** How long an Undo, or Compose asking after a draft made elsewhere, waits for the uploader's call under way, inside the page's 10 s for a save. */
    private val lookWaitMillis: Long = 5_000,
) : AutoCloseable {
    private val email = Ids.emailOf(account)
    private val lock get() = ServerDraftLocks.of(account)
    private val wake = LinkedBlockingQueue<Unit>()
    private val flushes = LinkedBlockingQueue<Flush>()

    /** A [flush] asked for, done once its round is over, with what it saw ([seen]). */
    private class Flush(val look: Boolean) : CompletableFuture<Map<String, CopyState>>()

    /** The drafts whose copy the last look before signing out found on the server, and as what: only [CopyState.SAME] says what the draft here does ([check]). */
    private var seen = emptyMap<String, CopyState>()

    /** When each draft's oldest revision not yet uploaded was first seen. */
    private val firstPending = HashMap<String, Long>()

    /** [n] failures in a row, tried again at [at]. [files]: the large files that were on their way, if any ([sending]). */
    private class Failure(val n: Int, val at: Long, val files: List<String>?)

    /** Failures by draft id. */
    private val failures = HashMap<String, Failure>()

    /** The large files the attempt under way has begun to send: failed, it may have sent them all. */
    private var sending: List<String>? = null
    private var lastCheck = 0L

    /** Drafts the server turned down for their size, by id, with their files then: not tried again with the same ones while Mail runs. */
    private val refusedFor = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** The last check kept a draft without its copy ([finishedElsewhere]): a new one is made at once. */
    private var copyAgain = false

    @Volatile private var stopped = false

    /** The account's sign-in was refused, or its keyring is locked: nothing more is uploaded until it works again ([signInWorks]). */
    @Volatile var refused = false
        private set

    @Volatile private var thread: Thread? = null
    private var askRound: () -> Unit = {}
    private var awaitRound: (Long) -> Unit = {}

    /**
     * [askRound]: asks the account's sync for a round soon, when the sign-in is refused here, for Settings to say the same.
     * [awaitRound]: asks for one now, and waits for it, so many milliseconds at most: what was just sent elsewhere is then here ([sentElsewhere]).
     */
    fun start(askRound: () -> Unit = {}, awaitRound: (Long) -> Unit = {}): DraftUploader {
        this.askRound = askRound
        this.awaitRound = awaitRound
        thread = Thread({ loop() }, "drafts ${Ids.providerOf(account)}").apply { isDaemon = true; start() }
        return this
    }

    /** A draft was kept, discarded or sent: the uploader reads the store again. */
    fun wake() {
        wake.offer(Unit)
    }

    /** A sync round worked, so the account's sign-in does: a refusal here has passed, and drafts are copied again. */
    fun signInWorks() {
        if (!refused) return
        refused = false
        wake.offer(Unit)
    }

    /**
     * Uploads every draft not yet uploaded and removes the copies no longer wanted, now; waits [millis] at most. [look]: then looks whether the copies up to date are still there ([check]),
     * and gives the drafts whose copy is, and as what ([seen]): none when that wasn't over in time, or nothing could be asked (stopped, its sign-in refused).
     */
    fun flush(millis: Long, look: Boolean = false): Map<String, CopyState> {
        if (thread == null || stopped || refused) return emptyMap()
        val done = Flush(look)
        flushes.offer(done)
        wake.offer(Unit)
        return runCatching { done.get(millis, TimeUnit.MILLISECONDS) }.getOrDefault(emptyMap())
    }

    /** Stops it: nothing more is uploaded (signing out, a new run). */
    override fun close() {
        stopped = true
        wake.offer(Unit)
        thread?.join(2_000)
    }

    private fun loop() {
        while (!stopped) {
            // Before looking whether it is refused: one asked for once the sign-in works again is never answered without a round (#444).
            val asked = generateSequence { flushes.poll() }.toList()
            if (refused) {
                asked.forEach { it.complete(emptyMap()) }
                wake.take()
                continue
            }
            seen = emptyMap()
            val next = try {
                round(all = asked.isNotEmpty(), look = asked.any { it.look })
            } catch (e: Exception) {
                log("Drafts: a round stopped (${e.javaClass.simpleName})")
                clock() + retryMillis.first()
            }
            asked.forEach { it.complete(seen) }
            if (stopped || refused) continue
            wake.poll(maxOf(1, next - clock()), TimeUnit.MILLISECONDS)
            wake.clear()
        }
        generateSequence { flushes.poll() }.forEach { it.complete(emptyMap()) }
    }

    /** One look at the store: what is due is done. Gives when to look again. [all]: due or not (a flush). [look]: as [flush]'s. */
    internal fun round(all: Boolean = false, look: Boolean = false): Long {
        val now = clock()
        var next = now + checkEveryMillis
        fun later(at: Long) {
            next = minOf(next, at)
        }

        val drafts = store.drafts().filter { it.account == account }
        val (whole, filed) = drafts.partition(::fits)
        val wanted = whole.map { it.id }.toSet()
        val withFiles = filed.map { it.id }.toSet()
        refusedFor.keys.retainAll(withFiles)
        // Without the files whose sending failed (or gone, its copy to be removed), it needn't wait as long as they do.
        val files = drafts.associate { it.id to it.attachments }
        failures.entries.removeIf { (id, f) -> f.files != null && f.files != files[id] }
        for (c in store.draftCopiesIn(account)) {
            if (stopped || refused) return next
            if (c.draftId in wanted || (c.messageId == null && c.draftId in withFiles)) continue
            if (waiting(c.draftId, now, all) == null) later(failures.getValue(c.draftId).at)
            else attempt(c.draftId, "removed from") { remove(c.draftId) }
            failures[c.draftId]?.let { later(it.at) }
        }

        firstPending.keys.retainAll(wanted)
        // Those with large files last: the others needn't wait for them, nor miss the few seconds quitting gives.
        for (d in drafts.partition(::large).let { (large, others) -> others + large }) {
            if (stopped || refused) return next
            if (d.adopt != null && d.adopted != DraftNode.APART && store.draftCopy(d.id, account) == null) {
                // Compose hasn't read the Bcc of the one it was opened from yet (#254): adopting now would find none
                // kept, and the copy would be a second draft. Neither until it has, while that one is still here.
                // Nor while a file of it is still to come from there (#157): taken over, its message goes from here, and its files.
                if ((awaits(d) || !d.bccFrom.isNullOrEmpty()) && store.draftOpened(d.adopt) != null) continue
                if (waiting(d.id, now, all) == null) {
                    later(failures.getValue(d.id).at)
                    continue
                }
                attempt(d.id, "adopted from") { adopt(d.id) }
                // Not asked (offline, quitting or not; the sign-in refused): a copy made now would be a second draft for good.
                if (store.draftCopy(d.id, account) == null) {
                    failures[d.id]?.let { later(it.at) }
                    if (unread(d, store.draftOpened(d.adopt))) later(now + retryMillis.first())
                    continue
                }
            }
            // Copied once its files are all here: without one, the copy would look whole.
            if (d.awaitsFiles) continue
            val kept = copied(d.id)
            if (kept == null) {
                // Its files came after the copy it took was made: that one goes at once.
                if (store.draftCopy(d.id, account)?.messageId != null && failures[d.id] == null) later(now)
                continue
            }
            if (!due(kept, store.draftCopy(d.id, account))) {
                firstPending.remove(d.id)
                continue
            }
            val first = firstPending.getOrPut(d.id) { now }
            val due = if (all || !kept.open) now else large(kept).let { l -> minOf(kept.modifiedAt + if (l) largeQuietMillis else quietMillis, first + if (l) largeMaxWaitMillis else maxWaitMillis) }
            val retry = failures[d.id]?.at
            val at = maxOf(due, if (all) now else retry ?: 0)
            if (at > now) {
                later(at)
                continue
            }
            attempt(d.id, "copied to") { upload(d.id) }
            failures[d.id]?.let { later(it.at) }
        }

        // Not on a flush: quitting only pushes what is left, and never removes a draft here (rule 3).
        if (!all && now - lastCheck >= checkEveryMillis) {
            lastCheck = now
            copyAgain = false
            check()
            if (copyAgain) later(now)
        }
        if (look) check(missingOnly = true)
        return next
    }

    /** Null when [id] waits for its retry (not on a flush); else Unit. */
    private fun waiting(id: String, now: Long, all: Boolean): Unit? {
        val at = failures[id]?.at ?: return Unit
        return if (all || at <= now) Unit else null
    }

    private fun attempt(id: String, what: String, block: () -> Unit) {
        sending = null
        try {
            block()
            failures.remove(id)
        } catch (e: DraftSignInRefused) {
            refused = true
            // Waits its turn as any failure, should the sync's rounds work while this is still turned down.
            fail(id, e, "", quiet = true)
            log("Drafts: the account's sign-in was turned down, so drafts stay on this computer until it works again")
            askRound()
        } catch (_: KeyringNotOpenException) {
            // As above, but nothing to ask: the sync waits for the keyring too, and works once it is open.
            refused = true
        } catch (_: CopyTooLarge) {
            // Said where the draft is listed ([keptHere]); the copy it had goes next round.
            failures.remove(id)
            log("Drafts: draft $id is too large for the account's Drafts, so it stays on this computer only")
            wake.offer(Unit)
        } catch (e: NoDraftsFolder) {
            fail(id, e, "Drafts: the account has no Drafts folder Mail can find; draft $id stays on this computer only", quiet = failures.containsKey(id))
        } catch (e: Exception) {
            fail(id, e, "Drafts: draft $id couldn't be $what the account's Drafts (${e.javaClass.simpleName})")
        }
    }

    private fun fail(id: String, e: Exception, words: String, quiet: Boolean = false) {
        // Offline as they were to go, none of them went.
        val files = sending.takeIf { e !is ConnectException && e !is HttpConnectTimeoutException }
        val n = (failures[id]?.takeIf { it.files == files }?.n ?: 0) + 1
        // Large files may have been sent again whole each time: from 10 minutes, twice as long each time, a day at most.
        val wait = if (files != null) minOf(FILES_RETRY_MILLIS shl minOf(n - 1, 8), DAY_MILLIS) else retryMillis[minOf(n - 1, retryMillis.size - 1)]
        failures[id] = Failure(n, clock() + wait, files)
        if (!quiet) log("$words; trying again in ${wait / 1000} s")
    }

    // ---- the work, each under the account's draft lock --------------------------------------------------------------

    /** Draft [id] as kept now, if it goes from this account: its copy is wanted here. */
    private fun mine(id: String): DraftNode? = store.draft(id)?.takeIf { it.account == account && !store.hasGone(it) }

    /** Draft [id] as kept now, if this account's copy of it was found gone, whichever account it goes from since (#434): what it was sent as is in Sent here. */
    private fun goneHere(id: String): DraftNode? = store.draft(id)?.takeIf { account in it.goneAccounts().orEmpty() && !store.hasGone(it) }

    /** [mine], if its copy can say all it does: none when its files don't fit ([fits]). */
    private fun copied(id: String): DraftNode? = mine(id)?.takeIf(::fits)

    /** The bytes of [d]'s files, as they were recorded; one no longer here counts for nothing (the copy then isn't made: [filesOf]). */
    private fun filesSize(d: DraftNode): Long = if (d.attachments.isEmpty()) 0 else store.outgoing(d.attachments).sumOf { it.size }

    /** Whether the account's Drafts can hold [d], its files too. */
    private fun fits(d: DraftNode): Boolean = d.attachments.isEmpty() ||
        (server.filesLimit?.let { it > 0 && filesSize(d) <= it } != false && refusedFor[d.id] != d.attachments)

    /**
     * Whether a file of [d] isn't here: still to come ([DraftNode.awaitsFiles]), or let go of since, nothing having named it
     * for a day (its window left as it opened). Compose fetches it from the one made elsewhere, so that one isn't taken over yet.
     */
    private fun awaits(d: DraftNode): Boolean = d.awaitsFiles || (d.tookFiles == true && store.outgoing(d.attachments).size < d.attachments.distinct().size)

    /**
     * Whether [m], the one made elsewhere [d] was opened from, was flagged from Mail since, its text still to be read as the
     * version it is now (#379): not taken without it, the copy would be a second draft, so it is waited for. Not one of another account's, never taken here.
     */
    private fun unread(d: DraftNode, m: MessageNode?): Boolean = m != null && m.account == account && m.id != d.adopt && m.bodyFetched == null

    private fun large(d: DraftNode) = d.attachments.isNotEmpty() && filesSize(d) >= LARGE

    /** Why draft [d] is kept on this computer only, in words to show, when its files are too large for its account's Drafts; else null. */
    fun keptHere(d: DraftNode): String? =
        if (d.account != account || server.filesLimit == 0L || fits(d)) null else "Kept on this computer only: too large for ${server.service}’s Drafts"

    /** Whether [d] says more than its copy [c] holds. */
    private fun due(d: DraftNode, c: DraftCopyNode?) = c == null || c.rev < d.rev

    private fun upload(id: String): Unit = lock.withLock {
        if (copied(id) == null) return
        val c = settled(id)
        val d = copied(id) ?: return
        if (!due(d, c)) return
        var h = c?.handle()
        // A copy whose making's answer was lost: found by its Message-ID, it is ours; not found, it is made now.
        if (h != null && h.id == null) h = server.find(h.messageId) ?: return create(d, c, c!!.messageId!!)
        val state = h?.let(server::state)
        if (h != null && state == CopyState.SAME) {
            // Discarded, moved or signed out since it was asked: left as it is (a copy not wanted is removed next).
            if (copied(id) == null || store.draftCopy(id, account) != c) return
            // Only its window or its revision changed: its files aren't sent again.
            if (d.attachments.isNotEmpty() && c!!.says == d.says()) {
                firstPending.remove(id)
                store.updateDraftCopy(c) { it.copy(rev = d.rev) }
                return
            }
            val version = if (server.versionsApart) java.util.UUID.randomUUID().toString() else null
            if (version != null && !store.updateDraftCopy(c!!) { it.copy(serverId = h.id, making = version) }) return
            return made(c!!, sent(d) { server.replace(h, copyOf(d, h.messageId, version)) }, d)
        }
        if (h != null) {
            noteAdopted(id, h, state!!)
            noteGone(c!!, d, state)
        }
        // Newer here, but saying what was sent there (a Discard undone before it could be looked for): nothing changed here.
        if (state == CopyState.SENT && !d.open && c!!.says == d.says()) return finishedElsewhere(c, sent = true)
        // None yet; or changed, sent or missing elsewhere, and changed here since: both are kept. The server's stays as
        // it is, and this one is a new copy.
        create(d, c, Outgoing.draftMessageId(email), theirs = h?.takeIf { state == CopyState.CHANGED }?.let(server::changed))
    }

    /** Draft [id]'s copy, once what became of a new version of it whose answer was lost is known ([DraftServer.unanswered]). */
    private fun settled(id: String): DraftCopyNode? {
        val c = store.draftCopy(id, account) ?: return null
        val version = c.making ?: return c
        val now = c.handle()?.let { server.unanswered(it, version) }
        // Its rev stays the older one's: it is copied again, whatever went. What the new version says wasn't kept: not what the older one did.
        if (store.updateDraftCopy(c) { if (now == null) it.copy(making = null) else it.copy(serverId = now.id, says = null, making = null) } && now != null) forgetStored(now)
        return store.draftCopy(id, account)
    }

    /**
     * Makes a copy of [d] carrying [messageId], written to its node first, in place of [before]. None is made when the
     * draft went, or goes from another account, or its copy isn't [before] any more: the server was asked about it since.
     * [theirs]: what [before] is now, changed elsewhere, stored as the server's own draft ([DraftServer.changed]).
     */
    private fun create(d: DraftNode, before: DraftCopyNode?, messageId: String, theirs: ParsedMessage? = null) {
        val c = storing(theirs) {
            if (copied(d.id) == null || store.draftCopy(d.id, account) != before) null
            else store.saveDraftCopy(DraftCopyNode(DraftCopyNode.idOf(d.id, account), d.id, account, messageId, madeAt = clock())).also { keepTheirs(theirs) }
        } ?: return
        made(c, sent(d) { server.create(copyOf(d, messageId), messageId) }, d)
    }

    /** [block], which sends [d] and its files: noted, should it fail, as [d]'s files then, which may have changed here since. */
    private fun sent(d: DraftNode, block: () -> CopyHandle): CopyHandle {
        sending = d.attachments.takeIf { large(d) }
        try {
            return block()
        } catch (e: CopyTooLarge) {
            refusedFor[d.id] = d.attachments
            throw e
        }
    }

    /**
     * Copy [c] is made or replaced, as [h], from [d]. Its draft may have gone meanwhile: the next round removes
     * it. The account signed out meanwhile ([c] gone), it stays in its Drafts, the only text left, the server's own draft.
     */
    private fun made(c: DraftCopyNode, h: CopyHandle, d: DraftNode) {
        firstPending.remove(c.draftId)
        if (store.updateDraftCopy(c) { it.copy(serverId = h.id, serverMessage = h.message, rev = d.rev, says = d.says(), making = null, madeAt = clock()) }) forgetStored(h)
    }

    /** The sync may have stored the copy before its handle was kept: it isn't the server's draft, so it goes. */
    private fun forgetStored(h: CopyHandle) {
        val pid = server.storedAs(h) ?: return
        store.deleteMessages(store.heldAs(account, listOf(pid)), forget)
    }

    /** Whether draft [id], or what a Discard left of it (for its Undo), took a draft from another app, not known to be changed there since. */
    private fun tookOne(id: String) = (store.draft(id)?.adopted ?: store.draftTombstone(id)?.adopted) == DraftNode.TAKEN

    /**
     * Copy [c], of draft [d] if it is still here, found as [state]: gone, so it may have been sent, which is noted (#179), and what
     * it was most likely sent as, if that is here. Its own Message-ID in Sent says it was, for certain. Noted once for a copy:
     * found gone again later, it went no later than it was first. The time noted is the last account's ([DraftNode.goneIn]): of another's copy it says nothing.
     */
    private fun noteGone(c: DraftCopyNode, d: DraftNode?, state: CopyState) {
        if (state != CopyState.MISSING && state != CopyState.SENT) return
        val noted = d?.goneAt?.let { it >= (c.madeAt ?: 0) } == true && account == d.goneAccounts()?.lastOrNull()
        if (!noted || state == CopyState.SENT) store.noteGone(c.draftId, account, c.madeAt ?: d?.modifiedAt ?: return, clock(), sent = state == CopyState.SENT)
        lookFor(c.draftId)
    }

    /** Notes the message in Sent that draft [id], its copy gone, was most likely sent as, if it is here now. */
    private fun lookFor(id: String) {
        val d = goneHere(id)?.takeIf { it.goneFrom != null && it.sentAs.isNullOrEmpty() } ?: return
        likelySent(d)?.let {
            store.noteSentAs(id, it)
            log("Drafts: draft $id may have been sent from another device, so it is kept here and says so")
        }
    }

    /**
     * The newest message in Sent, from [DraftNode.goneFrom] to [DraftNode.goneAt], that says it is [d] as another device sent it:
     * the same subject, and each person [d] goes to in its To or Cc (someone may have been added there; its Bcc isn't stored).
     * With no subject here, none there either, and exactly the same people. An hour more each way, as this computer's
     * clock may not be the server's. Never a proof: a person is asked, and nothing is removed for it.
     */
    private fun likelySent(d: DraftNode): String? {
        fun words(subject: String?) = subject.orEmpty().trim().replace(Regex("\\s+"), " ").lowercase()
        val about = words(d.subject)
        val to = (Addresses.lenient(d.to) + Addresses.lenient(d.cc)).map { mailbox(it.email) }.toSet()
        if (about.isEmpty() && to.isEmpty()) return null
        return store.sentBetween(account, d.goneFrom!! - CLOCKS_MILLIS, (d.goneAt ?: clock()) + CLOCKS_MILLIS).firstOrNull { m ->
            val theirs = m.to.map(::mailbox).toSet()
            words(m.subject) == about && if (about.isEmpty()) theirs == to else theirs.containsAll(to)
        }?.id
    }

    /** A draft that may have been sent on another device: [message], what it was most likely sent as, by its store id, if that is here. */
    data class SentElsewhere(val message: String?)

    /**
     * Whether draft [id] may have been sent on another device, asked before it is sent from here (#179): its copy is looked at
     * now, unless it was made a moment ago; that gone, Sent is looked through, after a sync round when it was only just sent.
     * Null: nothing says so, or the server couldn't be asked, which is no reason not to send. Asked too of an account it went from
     * before (#434), whose copy may still be there to look at.
     */
    fun sentElsewhere(id: String): SentElsewhere? {
        val d = store.draft(id)?.takeUnless(store::hasGone) ?: return null
        // Known to be sent, but not as which message: that may be here by now.
        if (d.sentAs.isNullOrEmpty()) {
            try {
                if (!stopped && !refused && lock.tryLock(lookWaitMillis, TimeUnit.MILLISECONDS)) try {
                    lookAtCopy(id)
                } finally {
                    lock.unlock()
                }
            } catch (e: Exception) {
                log("Drafts: draft $id is sent without its copy looked at (${e.javaClass.simpleName})")
            }
            lookFor(id)
            // Sent there a moment ago: the sync may not have brought it yet.
            if (goneHere(id)?.let { it.sentAs.isNullOrEmpty() && clock() - it.goneAt!! < JUST_GONE_MILLIS } == true) {
                awaitRound(lookWaitMillis)
                lookFor(id)
            }
        }
        return store.draft(id)?.sentAs?.let { SentElsewhere(it.ifEmpty { null }) }
    }

    /**
     * Draft [id]'s copy, looked at as it is about to be sent: gone, that is noted. Only looked at: it stays linked, as sending
     * goes by that too (a retry says that the copy has gone, so it probably went), until the uploader's own check.
     */
    private fun lookAtCopy(id: String) {
        val c = store.draftCopy(id, account)?.takeIf { it.serverId != null && it.making == null && clock() - (it.madeAt ?: 0) >= FRESH_MILLIS } ?: return
        val h = c.handle() ?: return
        noteGone(c, store.draft(id), server.state(h))
    }

    /** Draft [id]'s copy [h], the draft it took from another app, found as [state]: changed or gone there since, it is noted (#347). */
    private fun noteAdopted(id: String, h: CopyHandle, state: CopyState) {
        if (!tookOne(id)) return
        when (state) {
            CopyState.SAME -> Unit
            CopyState.CHANGED -> store.noteAdopted(id, DraftNode.CHANGED, server.changedTo(h))
            CopyState.SENT, CopyState.MISSING -> store.noteAdopted(id, DraftNode.GONE)
        }
    }

    /**
     * Whether the draft made elsewhere that draft [id] was opened from is still the version Compose read (#347), asked of
     * the server now: [opened] is its message's store id, for a draft not kept yet, and [messageId] its Message-ID as
     * Compose read it, to find its newer version by once the sync has put that in its place. Throws when the server can't
     * be asked. Mail's own changes to it, a flag (#379) or any once taken over, are no change. With an upload under way, which can take minutes
     * with files (#157), only that it is as it was can be told ([stillAsOpened]); else it throws.
     */
    fun asOpened(id: String, opened: String?, messageId: String? = null): Opened {
        if (stopped || refused) throw java.io.IOException("the drafts are busy")
        if (!lock.tryLock(lookWaitMillis, TimeUnit.MILLISECONDS)) return if (stillAsOpened(id, opened)) Opened.SAME else throw java.io.IOException("the drafts are busy")
        try {
            // Taken before that was noted: its message went from here as it was. A copy Mail made (or none) doesn't say it was.
            if (store.draftCopy(id, account)?.messageId?.startsWith("<d-") == false && store.draft(id)?.let { it.adopted == null && it.adopt != null && store.draftOpened(it.adopt) == null } == true) store.noteAdopted(id, DraftNode.TAKEN)
            val c = if (tookOne(id)) settled(id) else null
            val h = c?.handle()?.takeIf { it.id != null }
            if (h != null) {
                val state = server.state(h)
                val theirs = if (state == CopyState.CHANGED) server.changed(h) else null
                noteAdopted(id, h, state)
                // Passed over by the sync as Mail's copy (Outlook's keeps its id): stored now, so it can be opened, the copy let go.
                if (theirs != null) storing(theirs) { if (store.updateDraftCopy(c) { it.unlinked() }) keepTheirs(theirs) }
            }
            val d = store.draft(id)
            when (d?.adopted) {
                DraftNode.TAKEN -> return Opened.SAME
                DraftNode.CHANGED, DraftNode.GONE -> return Opened(false, d.adopted == DraftNode.CHANGED, d.changedTo?.let { store.heldAs(account, listOf(it)).firstOrNull() })
            }
            val from = d?.adopt ?: opened ?: return Opened.SAME
            val m = store.draftOpened(from)?.takeIf { it.account == account }
            if (m != null && server.adopt(m) != null) return Opened.SAME
            // Its newer version, if the sync has brought it: an Outlook draft keeps its id, others may keep their Message-ID.
            val now = (m?.messageId ?: messageId)?.let { server.find("<${Headers.utf8(it).trim().removeSurrounding("<", ">")}>") }
                // Later than where it was as it was opened too: moved to Trash in Mail, it keeps its id here, its provider id another folder's.
                ?.takeIf { found -> listOfNotNull(m?.providerId, from.substringAfter(":m:")).all { server.after(found, it) } }
            val latest = now?.let(server::storedAs)?.let { store.heldAs(account, listOf(it)) }.orEmpty().firstOrNull { it != from && it != m?.id }
            return Opened(false, now != null, latest)
        } finally {
            lock.unlock()
        }
    }

    /** [asOpened], asked without the lock: the server has it as it was. False says nothing: it may be the uploader's own change. */
    private fun stillAsOpened(id: String, opened: String?): Boolean {
        val d = store.draft(id)
        if (d?.adopted == DraftNode.CHANGED || d?.adopted == DraftNode.GONE) return false
        if (tookOne(id)) return store.draftCopy(id, account)?.handle()?.takeIf { it.id != null }?.let(server::state) == CopyState.SAME
        val from = d?.adopt ?: opened ?: return true
        return store.draftOpened(from)?.takeIf { it.account == account }?.let(server::adopt) != null
    }

    /** [same]: as Compose read it. Else [changed] when it is known to be changed, not deleted; [latest], the newer version's message here, if known. */
    data class Opened(val same: Boolean, val changed: Boolean = false, val latest: String? = null) {
        companion object {
            val SAME = Opened(true)
        }
    }

    /** Removes draft [id]'s copy, the draft gone, going from another account, or with files it can't hold. An Undo meanwhile makes a new one. */
    private fun remove(id: String): Unit = lock.withLock {
        if (copied(id) != null) return
        val c = settled(id) ?: return
        noteIfSent(c)
        // Undone, or signed out of, while it was asked.
        if (copied(id) != null || store.draftCopy(id, account) != c) return
        // Going from another account or with files now, still in a window, or discarded and perhaps undone: Compose is to know if it was changed there.
        // Still here, with files its copy can't have: if that was sent there, Send is to ask, and couldn't once it is let go (#179).
        // Going from another account now, the same: sent there, it is asked about before it goes from here too (#434).
        val here = store.draft(id)?.takeUnless(store::hasGone)
        if (here != null || tookOne(id)) c.handle()?.takeIf { it.id != null }?.let { h ->
            val state = server.state(h)
            noteAdopted(id, h, state)
            if (here != null) noteGone(c, here, state)
            // Wanted here again, or signed out of, while that was asked: then it isn't Mail's to remove.
            if (copied(id) != null || store.draftCopy(id, account) != c) return
        }
        // Left there if it was changed elsewhere: the server's own draft from now on.
        val theirs = c.handle()?.let { server.remove(it); server.changed(it) }
        storing(theirs) {
            // Still a draft here (with files), it keeps its node: the one made elsewhere it may have taken isn't looked for again.
            if (store.updateDraftCopy(c) { if (mine(id)?.attachments.isNullOrEmpty()) null else it.unlinked(DraftCopyNode.NONE) }) keepTheirs(theirs)
        }
    }

    /** The draft of copy [c] was discarded: noted if the copy was sent on another device before that, for an Undo. */
    private fun noteIfSent(c: DraftCopyNode) {
        val says = c.says ?: return
        val h = c.handle()?.takeIf { it.id != null } ?: return
        if (store.draftTombstone(c.draftId)?.reason != DraftTombstoneNode.DISCARDED) return
        val state = server.state(h)
        if (state == CopyState.SENT) store.noteSentElsewhere(c.draftId, says)
        noteGone(c, null, state)
    }

    /**
     * An Undo of draft [id]'s Discard is about to be kept: its copy, if not looked at and removed yet, is looked at first
     * ([noteIfSent]). Not reached in time, or its Drafts away, the draft is kept, and [upload] looks before it copies it.
     */
    fun lookForSent(id: String) {
        if (stopped || refused || !lock.tryLock(lookWaitMillis, TimeUnit.MILLISECONDS)) return
        try {
            if (store.draft(id) == null) store.draftCopy(id, account)?.let(::noteIfSent)
        } catch (e: Exception) {
            log("Drafts: draft $id is kept again without its copy looked at (${e.javaClass.simpleName})")
        } finally {
            lock.unlock()
        }
    }

    /**
     * The Bcc of draft [message] made elsewhere, in [account]'s Drafts, read from the server now (#254), under the draft
     * lock if it is free in time (an upload can hold it for minutes, #157; never one of a draft whose Bcc is still to be read): what Compose shows in its Bcc field as that draft opens, so it is never sent without them. Null when the
     * server no longer has it, or it isn't one of this account's drafts made elsewhere. Throws when the server can't be asked.
     */
    fun bccOf(message: MessageNode): List<Address>? {
        if (message.account != account || Gmail.DRAFT !in message.labelIds.orEmpty()) return null
        val locked = lock.tryLock(lookWaitMillis, TimeUnit.MILLISECONDS)
        try {
            return server.bcc(message)
        } finally {
            if (locked) lock.unlock()
        }
    }

    /** Whether every Bcc of draft [m] made elsewhere, as its server has it now, is one draft [d] goes to: else adopting it would drop them. */
    private fun bccHeld(m: MessageNode, d: DraftNode): Boolean {
        // Not reached: thrown, as the adopt after it would be, and tried again.
        val bcc = server.bcc(m) ?: return false
        val kept = listOf(d.to, d.cc, d.bcc).flatMap { Addresses.lenient(it) }.map { it.email.lowercase() }.toSet()
        return bcc.all { it.email.lowercase() in kept }
    }

    /**
     * Draft [id] takes the draft made elsewhere it was opened from as its copy; or, when it can't, an unlinked one, so
     * it isn't asked again and is copied as any other.
     */
    private fun adopt(id: String): Unit = lock.withLock {
        val d = mine(id)?.takeIf { it.adopt != null && store.draftCopy(id, account) == null && (!awaits(it) || store.draftOpened(it.adopt) == null) } ?: return
        val opened = store.draftOpened(d.adopt!!)
        if (unread(d, opened)) return
        val m = opened?.takeIf { it.account == account && Gmail.DRAFT in it.labelIds.orEmpty() && copyHoldsAll(it, d) }
        // Its Bcc, read from the server as it isn't stored (#254): each of them must still be one this draft goes to.
        val h = m?.takeIf { bccHeld(it, d) }?.let { server.adopt(it) }
        val adopted = store.transaction {
            // As it is now: gone, or its From or an address changed, while the server was asked.
            val now = mine(id)?.takeIf { store.draftCopy(id, account) == null && (m == null || !awaits(it)) } ?: return@transaction false
            val none = DraftCopyNode(DraftCopyNode.idOf(id, account), id, account)
            val ours = m != null && h != null && copyHoldsAll(m, now)
            store.saveDraftCopy(if (ours) none.copy(messageId = h!!.messageId, serverId = h.id, serverMessage = h.message, madeAt = clock()) else none)
            // Not taken because it goes from another account now, or was taken before and has gone with that: nothing new is known of it.
            if (ours) store.noteAdopted(id, DraftNode.TAKEN)
            else if (now.adopted == null && Ids.accountOf(now.adopt!!) == account) store.noteAdopted(id, DraftNode.LEFT)
            ours
        }
        // Now this computer's draft: listed once, as it. Not adopted, it stays the server's draft, listed.
        // By its provider id: flagged just before, the sync may have stored its new version meanwhile (#379).
        if (adopted) store.deleteMessages(store.heldAs(account, listOf(m!!.providerId)), forget)
    }

    /**
     * Whether Mail's copy can stand in for draft [m] made elsewhere without dropping anything: its copy holds text, HTML
     * and files (no inline pictures; [m]'s files only when Compose put them on [d], and they fit: [filesHeld]), is a reply to the same message as draft [d] if it is one ([answersSame]), and
     * every address [m] goes to is still one draft [d] goes to. Else it isn't adopted: the server's draft stays as it is, and this one is a copy of its own. Its Bcc
     * isn't stored, so it is read from the server ([bccHeld]).
     *
     * Its body must have been read, and whole ([ContentFetcher.MAX_TEXT]): else Compose had only the start of it, and
     * the copy would put that in place of the rest. Plain text that is markup is kept as its words only (`plain` false). Nor may it have words Compose didn't show ([org.liberationdata.mail.store.BodyNode.textApart]). One part of text holds nothing else. A multipart/alternative may
     * hold a picture in a multipart/related inside it (Apple Mail writes them so), which its type doesn't show: adopted
     * only when no part of it was kept as an inline picture, or a file [d] hasn't. So a multipart/mixed with files. Any other type isn't.
     */
    private fun copyHoldsAll(m: MessageNode, d: DraftNode): Boolean {
        if (!answersSame(m, d)) return false
        // Written from another address of the account's (an alias) than [d] goes from: the copy would go from that one.
        if (m.fromEmail != null && mailbox(m.fromEmail) !in listOfNotNull(email, d.fromAddress).map(::mailbox)) return false
        val kept = listOf(d.to, d.cc, d.bcc).flatMap { Addresses.lenient(it) }.map { it.email.lowercase() }.toSet()
        if ((m.toEmails.orEmpty() + m.ccEmails.orEmpty()).any { it.lowercase() !in kept }) return false
        if (m.bodyFetched != true) return false
        val body = store.bodies(listOf(m.id))[m.id]
        if (body != null && wordsLeftOut(body)) return false
        val type = m.mimeType?.lowercase()
        return when {
            type == null || type.startsWith("text/") -> m.hasAttachments != true
            type == "multipart/alternative" -> m.hasAttachments != true && store.attachmentsOf(listOf(m.id))[m.id].isNullOrEmpty() || filesHeld(m, d)
            type == "multipart/mixed" -> filesHeld(m, d)
            else -> false
        }
    }

    /**
     * Whether [m] has files, all of them ones Compose lists, and [d] took them ([DraftNode.tookFiles]) and can be copied with those it has now. Never where copies hold no files (Microsoft): replaced there, the copy would keep one the person took off.
     * Nor one read before words Compose doesn't show were noted ([org.liberationdata.mail.store.BodyNode.textApart] null): it may have some, which would go with it.
     */
    private fun filesHeld(m: MessageNode, d: DraftNode): Boolean =
        m.hasAttachments == true && d.tookFiles == true && server.filesLimit != 0L && fits(d) &&
            store.bodies(listOf(m.id))[m.id].let { it?.htmlFile == null || it.textApart == false } &&
            store.attachmentsOf(listOf(m.id))[m.id].orEmpty().all { it.listed == true && it.inline != true }

    /** [address], to compare: googlemail.com is gmail.com's other name, and Google may give either for one mailbox. */
    private fun mailbox(address: String) = address.lowercase().let { if (it.endsWith("@googlemail.com")) it.substringBeforeLast('@') + "@gmail.com" else it }

    /**
     * Whether the copy of [d] says what [m] does of the message answered: nothing, or the same In-Reply-To ([d] answers
     * the message [m]'s names, held by this account with an id the copy can carry). [m]'s References may differ: the
     * copy has the answered message's, and that message.
     */
    private fun answersSame(m: MessageNode, d: DraftNode): Boolean {
        if (m.inReplyTo == null && m.references.isNullOrEmpty()) return true
        val named = m.answersId ?: return false
        return answered(d)?.messageId == named && Outgoing.messageId(named) == "<${Headers.utf8(named)}>"
    }

    /** What [d] says of the message it answers, if this account holds it, or did. */
    private fun answered(d: DraftNode): Answered? = d.inReplyTo?.let { store.answered(account, it, d) }

    /**
     * Each closed draft whose copy is up to date, checked: one changed or sent elsewhere was finished there, so it goes
     * from here (rule 3), but for one changed there that holds more here than its copy could ([finishedElsewhere]). One
     * whose copy is only missing (nothing says why: deleted elsewhere, or a renamed or another Drafts folder, a new UIDVALIDITY) is kept and unlinked: it makes a new copy once it changes. An open one is
     * never checked here.
     *
     * [missingOnly], before signing out (#66): open ones too, and only a missing copy is acted on, so its draft is counted as
     * one that would be lost ([MailStore.draftsCopied]) and none is removed here. The others are [seen], changed or sent there as well.
     */
    private fun check(missingOnly: Boolean = false) {
        // What was sent elsewhere may come here after its copy was found gone.
        if (!missingOnly) for (d in store.drafts()) if (account in d.goneAccounts().orEmpty() && d.goneAt != null && d.sentAs.isNullOrEmpty() && clock() - d.goneAt < DAY_MILLIS) lookFor(d.id)
        // Before signing out, one not copied again (no Drafts folder, say) but whose copy says the same too: it may be there.
        fun checked(d: DraftNode, c: DraftCopyNode) = if (missingOnly) !due(d, c) || c.says == d.says() else !d.open && !due(d, c)
        for (listed in store.draftCopiesIn(account)) {
            if (stopped || refused) return
            if (listed.serverId == null) continue
            // Nothing to ask of one open or still to be uploaded; and done with nothing asked, it would end that one's wait after a failure.
            if (mine(listed.draftId)?.takeIf { checked(it, listed) } == null) continue
            attempt(listed.draftId, "checked in") {
                lock.withLock {
                    val c = store.draftCopy(listed.draftId, account) ?: return@withLock
                    if (mine(c.draftId)?.takeIf { checked(it, c) } == null) return@withLock
                    val h = c.handle()?.takeIf { it.id != null } ?: return@withLock
                    // Asked, and it has no Drafts any more: nor the copy.
                    val state = try { server.state(h) } catch (e: NoDraftsFolder) { if (missingOnly) CopyState.MISSING else throw e }
                    if (missingOnly && state != CopyState.MISSING) {
                        seen = seen + (c.draftId to state)
                        return@withLock
                    }
                    noteAdopted(c.draftId, h, state)
                    noteGone(c, mine(c.draftId), state)
                    when (state) {
                        CopyState.SAME -> Unit
                        CopyState.CHANGED -> finishedElsewhere(c, sent = false, theirs = server.changed(h))
                        CopyState.SENT -> finishedElsewhere(c, sent = true)
                        CopyState.MISSING -> if (store.updateDraftCopy(c) { it.unlinked() }) {
                            log("Drafts: draft ${c.draftId}'s copy isn't in the account's Drafts where Mail left it, and nothing says it was sent or changed there, so it is kept here")
                        }
                    }
                }
            }
        }
    }

    /** Copy [c] was changed or sent elsewhere, its draft unchanged here when it was looked at: rule 3. [sent] is noted too: the page may list it a while yet, to be deleted and undone. [theirs]: what it is now, stored as the server's own draft ([DraftServer.changed]). */
    private fun finishedElsewhere(c: DraftCopyNode, sent: Boolean, theirs: ParsedMessage? = null): Unit = storing(theirs) {
        val d = mine(c.draftId)
        // Changed or opened here meanwhile: kept, and copied anew once it changes.
        val same = d != null && !d.open && (!due(d, c) || c.says == d.says())
        // A recipient half typed is only here, the copy without it: both are kept, this one copied anew at once (#341).
        val more = same && !sent && listOf(d!!.to, d.cc, d.bcc).any(Addresses::halfTyped)
        val goes = same && !more
        if (!store.updateDraftCopy(c) { if (goes) null else if (more) it.unlinked(DraftCopyNode.NONE) else it.unlinked() }) return@storing
        keepTheirs(theirs)
        if (more) copyAgain = true
        if (goes) {
            store.removeDraft(c.draftId, DraftTombstoneNode.DISCARDED)
            if (sent) c.says?.let { store.noteSentElsewhere(c.draftId, it) }
            log("Drafts: draft ${c.draftId} was changed or sent in the account's Drafts elsewhere, so it is removed here")
        }
    }

    /** [block] in one transaction, which may store [theirs] ([keepTheirs]) in place of an older version of it. */
    private fun <T> storing(theirs: ParsedMessage?, block: () -> T): T =
        if (theirs == null) store.transaction(block) else forget.beside { store.transaction(block) }

    /**
     * Stores [theirs], what a copy let go in this transaction is now ([DraftServer.changed]): a message of its own,
     * not the version a draft here may have been opened from, so none adopts it again (after an Undo, say) and puts its
     * words in place of theirs.
     */
    private fun keepTheirs(theirs: ParsedMessage?) {
        if (theirs != null) store.saveInPlace(account, listOf(theirs), forget)
    }

    private fun DraftCopyNode.handle(): CopyHandle? = messageId?.let { CopyHandle(serverId, serverMessage, it) }

    /** The copy's message: as a send would write it, with Bcc, recipients that aren't addresses yet left out. */
    private fun copyOf(d: DraftNode, messageId: String, version: String? = null): CopyMessage {
        val reply = answered(d)
        val message = OutgoingMessage(
            from = (d.fromAddress ?: email).let { Address(it, nameFor(it)) },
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
            draftVersion = version,
            files = filesOf(d.attachments),
        )
        return CopyMessage(Outgoing.written(message), reply?.thread)
    }

    private companion object {
        /** Files of this many bytes or more aren't uploaded at each pause in typing. */
        const val LARGE = 1024L * 1024
        const val FILES_RETRY_MILLIS = 10 * 60_000L
        const val DAY_MILLIS = 24 * 60 * 60_000L
        /** How far apart this computer's clock and a server's may be ([likelySent]). */
        const val CLOCKS_MILLIS = 60 * 60_000L
        /** A copy made this lately isn't asked about as its draft is sent: nobody has opened and sent it elsewhere since. */
        const val FRESH_MILLIS = 60_000L
        /** A copy found gone this lately may have been sent a moment ago. */
        const val JUST_GONE_MILLIS = 10 * 60_000L
    }
}

/**
 * Whether a draft made elsewhere with [body] says something Compose doesn't get to show: the end of a long plain text, of which only
 * the start is kept, the markup of one that is markup, or words its HTML doesn't have ([BodyNode.textApart]). Compose says so (#438).
 */
fun wordsLeftOut(body: BodyNode): Boolean =
    if (body.htmlFile == null) body.plain == false || body.text.orEmpty().length >= ContentFetcher.MAX_TEXT else body.textApart == true
