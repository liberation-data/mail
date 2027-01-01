package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.HistoryExpiredException
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.gmail.withThreading
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.LabelNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** An account's sync, whatever its provider: one round per [run], what it is doing in [progress]. */
interface MailSync {
    val progress: Progress
    /** The account's id, once a run has found it. */
    val account: String?
    /** One round: a first sync (carried on where it stopped) or an incremental one. Throws [SyncStoppedException] when stopped. */
    fun run()
    /** The same, looking for new mail meanwhile when [looks] says so, where a round can take hours: Gmail's first sync. */
    fun run(looks: Looks) = run()
    /** When its server stopped answering, while a round tries again and again to reach it; null when it answered last. */
    val silentSince: Long? get() = null
    /** Ends the wait before such a try ([silentSince]). Never a wait the server asked for (a rate limit). */
    fun retryNow() {}
}

/**
 * The looks for new mail inside a first sync, each as good as a round of its own to whoever waits for one
 * ([org.liberationdata.mail.accounts.AccountRun]).
 */
interface Looks {
    /** Whether it is time for one: the usual interval is over, or someone asked. Asked from any thread. */
    fun due(): Boolean
    /** One begins: what is asked for from now on is the next one's. */
    fun began()
    /** It worked: everything up to its beginning is here. */
    fun worked()

    companion object {
        /** None but the ones a first sync makes as it begins. */
        val NONE = object : Looks {
            override fun due() = false
            override fun began() {}
            override fun worked() {}
        }
    }
}

/**
 * Takes deleted messages' content off this computer beyond the store: their kept files (the paths
 * [MailStore.deleteMessages] gave) and their search index entries. Accounts gives the real one; none in tests.
 */
fun interface ForgetMessages {
    operator fun invoke(messageIds: Collection<String>, files: List<String>)

    /**
     * [block], which takes the store's lock and may delete messages in it: once an erase of the search index going on is
     * over ([org.liberationdata.mail.search.beside]), so the window's writes don't wait for that too (#815).
     */
    fun <T> beside(block: () -> T): T = block()
}

/** Deletes [ids] from [this] store and hands what is left of them to [forget]. */
fun MailStore.deleteMessages(ids: Collection<String>, forget: ForgetMessages) {
    if (ids.isNotEmpty()) forget(ids, deleteMessages(ids))
}

/**
 * How many messages one write stores, sets or deletes where a server may name any number at once: one write goes at a time, so a
 * long one keeps everything else that is saved waiting (#665). What is left when a sync stops between two is found again by the next.
 */
const val SHORT_WRITE = 50

/**
 * [MailStore.saveFetched], [SHORT_WRITE] at a time, each in a [write] of its own: the oldest first, as a reply goes on the
 * side of a split its parent is on, if that is stored (MailStore.place). [stored] is told of them once, all together;
 * should it stop or fail between two, of those stored by then, as the next sync finds them here and doesn't bring them again.
 */
fun MailStore.saveFetchedShortly(account: String, fetched: List<ParsedMessage>, stored: (List<ParsedMessage>) -> Unit = {}, write: (() -> Unit) -> Unit) {
    val oldest = fetched.sortedBy { it.node.at ?: Long.MAX_VALUE }
    var n = 0
    try {
        for (some in oldest.chunked(SHORT_WRITE)) {
            write { saveFetched(account, some) }
            n += some.size
        }
    } finally {
        if (n > 0) stored(oldest.take(n))
    }
}

/** [deleteMessages], [SHORT_WRITE] at a time, each in a [write] of its own, which takes the store's lock ([ForgetMessages.beside]). */
fun MailStore.deleteShortly(ids: Collection<String>, forget: ForgetMessages, write: (() -> Unit) -> Unit) {
    for (some in ids.chunked(SHORT_WRITE)) forget.beside { write { deleteMessages(some, forget) } }
}

/**
 * [MailStore.setLabels], [SHORT_WRITE] at a time, each in a [write] of its own: less those another write (a change made
 * here) has set the labels of since the first, which are newer than what the server said before. For a server that says at each
 * sync what the labels are (IMAP): what is left out here is found again. Not for Gmail's history, which says a change once.
 */
fun MailStore.setLabelsShortly(account: String, labels: Map<String, Set<String>>, write: (() -> Unit) -> Unit) {
    if (labels.isEmpty()) return
    // The ones written here are marked as changed too, each after it was looked at: every message is in one batch only.
    watchingLabels { changed ->
        for (some in labels.entries.chunked(SHORT_WRITE)) write { setLabels(account, some.filter { it.key !in changed }.associate { it.key to it.value }) }
    }
}

/** Stores [fetched], each in place of what is held under its provider id with another id: an older version of a draft. Within a write, that one is [ForgetMessages.beside]'s. */
fun MailStore.saveInPlace(account: String, fetched: List<ParsedMessage>, forget: ForgetMessages) = forget.beside {
    transaction {
        deleteMessages(heldAs(account, fetched.map { it.node.providerId }) - fetched.map { it.node.id }.toSet(), forget)
        saveFetched(account, fetched)
    }
}

/** What the sync is doing now, for `GET /api/sync/status`. */
data class Progress(
    @Volatile var running: Boolean = false,
    @Volatile var phase: String = "idle",
    val listed: AtomicLong = AtomicLong(),
    val fetchedThisRun: AtomicLong = AtomicLong(),
    @Volatile var runStartedAt: Long? = null,
    @Volatile var lastError: String? = null,
    @Volatile var lastIncrementalAt: Long? = null,
    /**
     * Messages stored before Mail kept threading headers, still to have them read, as the last run counted; null
     * until a run has. Kept here so the status needn't count on every request, and once 0 a run needn't count again.
     */
    @Volatile var threadingLeft: Long? = null,
)

/**
 * Gmail into the store, read-only. [run] does whatever the account's [SyncState] says is next: a first sync
 * (list every id, the newest ones' metadata fetched on the way, then fetch the rest's, newest first), carried on where it stopped if it was stopped, and then
 * incremental sync from the saved historyId. What is new is looked for during the first sync too ([look]), so new mail
 * doesn't wait for its end. Fetching runs [concurrency] requests at once under the client's quota
 * limiter, while the batch before is written.
 */
class SyncEngine(
    private val gmail: GmailClient,
    private val store: MailStore,
    private val concurrency: Int = 4,
    private val batchSize: Int = 200,
    private val pageSize: Int = 500,
    private val log: (String) -> Unit = ::println,
    /**
     * True ends the run at once ([SyncStoppedException]), as on signing out: checked between pages, while a batch is
     * fetched, and inside every write ([write]), so nothing is written once it is true.
     */
    private val stop: () -> Boolean = { false },
    /** Told of the messages an incremental sync or a look brings (never those the first sync listed), once they are stored: see OwnReplies. */
    private val arrived: (account: String, messages: List<ParsedMessage>) -> Unit = { _, _ -> },
    /**
     * The most messages stored before Mail kept threading headers whose headers one run reads again (see
     * [readThreading]): a cap, so new mail never waits long behind it; the rest come in later runs.
     */
    private val threadingPerRun: Int = 1000,
    /** Deleted messages' files and search entries taken away: see [ForgetMessages]. */
    private val forget: ForgetMessages = ForgetMessages { _, _ -> },
    /** Which account this is, for the log: its place in the list of accounts, never its address. */
    private val number: () -> Int = { 1 },
    /** A first sync says in the log how far it is each time it has fetched this many more. */
    private val logEvery: Int = 2000,
    private val clock: () -> Long = System::currentTimeMillis,
) : MailSync {
    override val progress = Progress()
    override val silentSince get() = gmail.silentSince
    override fun retryNow() = gmail.retryNow()

    /** Ends a run between pages or batches, before anything more is written. */
    private fun check() {
        if (stop()) throw SyncStoppedException()
    }

    /**
     * [block], which writes to the store, not once [stop] says so: looked at under the store's lock, which signing out
     * takes after it has said stop and before it removes the account's mail. So what this writes is there by then and goes with
     * the rest, or is never written, whichever thread it is on and however late.
     */
    private fun <T> write(block: () -> T): T = store.alone {
        check()
        block()
    }

    @Volatile override var account: String? = null
        private set

    /** Messages Gmail announced and couldn't give: saved with the historyId that says up to where they were announced. */
    private var notYet = NotYet()

    /** Whether this run has begun to list everything again, Gmail's history being too old. */
    private var resynced = false

    override fun run() = run(Looks.NONE)

    override fun run(looks: Looks) {
        progress.running = true
        progress.runStartedAt = System.currentTimeMillis()
        progress.lastError = null
        try {
            var profile = gmail.profile()
            check()
            val id = Ids.account(profile.email)
            account = id
            var acct = store.account(id) ?: AccountNode(id = id, provider = "gmail", email = profile.email, subjectsJoined = true)
            acct = acct.copy(messagesTotal = profile.messagesTotal, threadsTotal = profile.threadsTotal)
            write { store.saveAccount(acct) }
            val labels = gmail.labels().map { LabelNode(id = MailStore.labelId(id, it.id), account = id, providerId = it.id, name = it.name, type = it.type) }
            write { store.saveLabels(labels) }

            var state = stateOf(acct)
            notYet = NotYet.of(acct.notYet)
            resynced = false
            var inStep = false
            while (state !is SyncState.Ready || !inStep) {
                check()
                try {
                    state = when (state) {
                        is SyncState.New -> {
                            log("First sync: ${profile.messagesTotal} messages, ${profile.threadsTotal} threads in the mailbox")
                            acct = acct.copy(firstSyncStartedAt = acct.firstSyncStartedAt ?: System.currentTimeMillis())
                            SyncSteps.begin(state, profile.historyId, holds = store.holdsFetched(id))
                        }
                        is SyncState.Listing -> list(id, state, looks)
                        is SyncState.Fetching -> fetchAll(id, state, looks).also { acct = acct.copy(firstSyncFinishedAt = System.currentTimeMillis()) }
                        is SyncState.Ready -> {
                            progress.phase = "incremental"
                            incremental(id, state, state.historyId).also {
                                acct = acct.copy(lastSyncAt = System.currentTimeMillis())
                                inStep = true
                            }
                        }
                    }
                } catch (e: HistoryExpiredException) {
                    // Once a run: a resync starts from a fresh historyId, so a second expiry is a fault.
                    if (resynced) throw e
                    resynced = true
                    log("Gmail's history no longer goes back far enough: listing everything again")
                    // Asked again, as the run may have begun long ago (a laptop asleep for days).
                    profile = gmail.profile()
                    state = SyncSteps.historyExpired(state)
                }
                acct = save(acct, state)
            }
            if (acct.conversationsJoined != true) {
                check()
                val joined = store.joinStoredConversations(id, stop = stop)
                check()
                log("Joined the conversations of $joined stored messages")
                acct = acct.copy(conversationsJoined = true).also { write { store.saveAccount(it) } }
            }
            if (acct.subjectsJoined != true) {
                check()
                val joined = store.joinStoredSubjects(id, stop = stop)
                check()
                log("Joined $joined stored replies without threading headers by their subjects")
                acct = acct.copy(subjectsJoined = true).also { write { store.saveAccount(it) } }
            }
            readThreading(id)
            compareThreading(id)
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

    private fun stateOf(a: AccountNode) = SyncState.of(a.phase, a.startHistoryId, a.listPageToken, a.listed, a.historyId, a.relabel)

    private fun save(a: AccountNode, s: SyncState): AccountNode {
        val next = when (s) {
            is SyncState.New -> a.copy(phase = s.name, listPageToken = null, startHistoryId = null, relabel = null)
            is SyncState.Listing -> a.copy(phase = s.name, startHistoryId = s.startHistoryId, listPageToken = s.pageToken, listed = s.listed, historyId = s.historyId, relabel = s.relabel)
            is SyncState.Fetching -> a.copy(phase = s.name, startHistoryId = s.startHistoryId, listPageToken = null, listed = s.listed, historyId = s.historyId, relabel = s.relabel)
            is SyncState.Ready -> a.copy(phase = s.name, historyId = s.historyId, listPageToken = null, relabel = null)
        }
        return next.copy(notYet = notYet.kept()).also { write { store.saveAccount(it) } }
    }

    /**
     * A look for new mail while a first sync runs: what changed since the last one, applied and its place saved. Only
     * between two pages or batches with nothing left to write, so what a batch read is never put over something newer.
     * Too old a history lists everything again ([HistoryExpiredException]), but once a run: when Gmail says so even of the
     * id it has just given, the old mail goes on coming, each look is tried and passed over until one works, and the round
     * after it says what is wrong if none does.
     */
    private fun <S : SyncState.Under> look(account: String, state: S, looks: Looks): S {
        check()
        looks.began()
        val waiting = notYet
        @Suppress("UNCHECKED_CAST")
        val next = try {
            incremental(account, state, state.historyId, listing = state.startHistoryId) as S
        } catch (e: HistoryExpiredException) {
            if (!resynced || state.historyId != state.startHistoryId) throw e
            log("Gmail says its history doesn't go back to where this listing began: carrying on, and asking what is new again at the next look")
            return state
        }
        if (next != state || notYet != waiting) save(store.account(account)!!, next)
        looks.worked()
        return next
    }

    /** Lists every id, a page at a time, each page saved with the token of the next. */
    private fun list(account: String, start: SyncState.Listing, looks: Looks): SyncState {
        progress.phase = "listing"
        var state: SyncState = look(account, start, looks)
        var times = 1
        var from = start.startHistoryId
        /** Those the history says were deleted since the listing began. */
        val deleted = HashSet<String>()
        while (state is SyncState.Listing) {
            check()
            if (looks.due()) state = look(account, state, looks)
            val page = gmail.listMessages(state.pageToken, pageSize)
            check()
            val base = state.listed
            val run = state.startHistoryId
            val stubs = page.ids.mapIndexed { i, (mid, tid) ->
                MessageNode(id = Ids.message(account, mid), account = account, providerId = mid, threadId = Ids.thread(account, tid), listOrder = base + i, listedIn = run)
            }
            write { store.saveStubs(account, stubs) }
            if (base < NEWEST_PAGES * pageSize) state = newest(account, state, stubs.map { it.id }, looks)
            state = SyncSteps.listedPage(state, page.ids.size, page.nextPageToken)
            if (state is SyncState.Fetching) {
                // One deleted while the pages were read may have moved another past them unseen ([LIST_TIMES]).
                val (since, latest) = sinceListing(state, from)
                from = latest
                val went = since.filterIsInstance<HistoryChange.Deleted>().map { Ids.message(account, it.messageId) }
                deleted += went
                var gone = store.unlisted(account, run)
                if (times < LIST_TIMES && (went.isNotEmpty() || times == 1 && gone.isNotEmpty())) {
                    times++
                    log("Listing everything once more, as messages have gone: one that only moved between two pages is not to be missed")
                    state = SyncSteps.listAgain(state)
                } else {
                    // Every reading may have missed one, as messages went during each: asked for, where the history doesn't say.
                    if (went.isNotEmpty()) gone = gone.filter { it in deleted } + notThere(account, gone.filter { it !in deleted })
                    // A resync: what is stored and no longer listed is gone from the mailbox.
                    if (gone.isNotEmpty()) log("${gone.size} stored messages are no longer in the mailbox: deleting them")
                    store.deleteShortly(gone, forget, ::write)
                }
            }
            progress.listed.set(when (state) { is SyncState.Listing -> state.listed; is SyncState.Fetching -> state.listed; else -> 0 })
            // The token is saved after the page's stubs, and the newest pages' headers, so a page is never skipped (at worst listed twice).
            if (state is SyncState.Listing) save(store.account(account)!!, state)
            if (progress.listed.get() % 5000 < 500) log("Listed ${progress.listed.get()} messages")
        }
        return state
    }

    /**
     * The headers of those on [page] (node ids) that aren't here, before anything more is listed (#210): the mailbox's newest,
     * which is what someone back after a while, or with a new account, wants to see. First a look, for the same reason as
     * before [fetchAll]: what came since the listing began may be on this page, and is told of by a look only.
     */
    private fun newest(account: String, state: SyncState.Listing, page: List<String>, looks: Looks): SyncState.Listing {
        fun toCome() = store.messages(page).filter { it.fetched == null }.sortedBy { it.listOrder }
        if (toCome().isEmpty()) return state
        progress.phase = "fetching"
        return fetchHeaders(account, look(account, state, looks), looks, minOf(batchSize, NEWEST_BATCH)) { toCome() }.also { progress.phase = "listing" }
    }

    /** Those of [ids] (node ids) that Gmail says aren't there, each asked for by itself. */
    private fun notThere(account: String, ids: List<String>): List<String> {
        val pool = Executors.newFixedThreadPool(concurrency)
        try {
            return ids.chunked(batchSize).flatMap { batch ->
                val results = fetch(pool, batch.map { it.substringAfter("$account:m:") })
                batch.filter { results[it.substringAfter("$account:m:")] is Fetch.Gone }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Fetches the metadata of every stub, newest first. */
    private fun fetchAll(account: String, start: SyncState.Fetching, looks: Looks): SyncState {
        progress.phase = "fetching"
        // Before any header: what came since the listing began and is listed too is told of by this look.
        val state = relabel(account, look(account, start, looks))
        return SyncSteps.fetchedAll(fetchHeaders(account, state, looks, batchSize) { store.unfetched(account, it) })
    }

    /**
     * Fetches the metadata of the stubs [toCome] gives (the next of them, as many as it is asked for or more), [size] at
     * a time, until it gives none but those taken already, writing each batch while the next is fetched. When a look is due the
     * batch is cut short: those on their way are waited for and written, and the rest come after it.
     */
    private fun <S : SyncState.Under> fetchHeaders(account: String, start: S, looks: Looks, size: Int, toCome: (Int) -> List<MessageNode>): S {
        var state = start
        val pool = Executors.newFixedThreadPool(concurrency)
        val writer = Executors.newSingleThreadExecutor()
        var pending: Future<*>? = null
        val started = clock()
        val toFetch = store.unfetchedCount(account)
        var n = 0L
        try {
            // Ids taken this run: the batch being written is still unfetched in the store, and is not taken again.
            val seen = HashSet<String>()
            while (true) {
                check()
                if (looks.due()) {
                    pending?.let(::await)
                    pending = null
                    state = look(account, state, looks)
                }
                val stubs = toCome(size * 2).filter { it.id !in seen }.take(size)
                if (stubs.isEmpty()) break
                val results = fetch(pool, stubs.map { it.providerId }, cut = looks::due)
                check()
                seen += stubs.filter { it.providerId in results }.map { it.id }
                val notThere = stubs.filter { results[it.providerId] is Fetch.Gone }
                val gone = notThere.map { it.id }
                if (gone.isNotEmpty()) {
                    // Kept before its stub goes, so a stop between the two loses none.
                    notYet += notThere.map { it.providerId }
                    write { store.saveAccount(store.account(account)!!.copy(notYet = notYet.kept())) }
                }
                val refused = stubs.filter { results[it.providerId] is Fetch.Refused }
                val parsed = results.values.filterIsInstance<Fetch.Got>().map { Mapping.parse(account, it.message) }
                pending?.let(::await)
                pending = writer.submit {
                    store.saveFetchedShortly(account, parsed, write = ::write)
                    store.deleteShortly(gone, forget, ::write)
                    if (refused.isNotEmpty()) write { store.markUnfetchable(refused) }
                }
                progress.fetchedThisRun.addAndGet(results.size.toLong())
                // Counted from here, as the clock is: the status's count goes on from one round to the next.
                val before = n
                n += results.size
                if (n / logEvery > before / logEvery) {
                    val rate = n * 1000.0 / maxOf(1, clock() - started)
                    log("Fetched $n headers of account ${number()} this run (%.1f/s since it began), ${maxOf(0, toFetch - n)} left; quota rate ${gmail.limiter.rate.toInt()} units/s".format(rate))
                }
            }
            pending?.let(::await)
        } finally {
            pool.shutdownNow()
            writer.shutdown()
            // The next run begins with a look: not with a batch of this one still to be written over it.
            runCatching { writer.awaitTermination(30, TimeUnit.SECONDS) }
        }
        return state
    }

    /**
     * Once everything is listed again, the labels Gmail has now for the mail that was here before ([SyncState.Under.relabel]),
     * read-only: who has each of [Gmail.SHOWN] is listed, the history since the listing began is laid over it, and what
     * differs is written. A label some would lose is listed again first ([LIST_TIMES]). No look meanwhile: its changes,
     * newer than the lists, would be written over.
     */
    private fun relabel(account: String, state: SyncState.Fetching): SyncState.Fetching {
        if (!state.relabel) return state
        progress.phase = "reading labels"
        store.watchingLabels { changedHere ->
            val held = store.held(account).filter { it.fetched }.associateBy { it.providerId }
            val had = held.mapValues { it.value.labelIds }
            var (listed, pages) = listLabels(Gmail.SHOWN)
            var (since, latest) = sinceListing(state, state.startHistoryId)
            var news = since
            for (time in 2..LIST_TIMES) {
                val lost = History.relabel(had, listed, since).flatMapTo(HashSet()) { (id, labels) -> had.getValue(id) - labels }
                val unsure = if (time == 2) lost else lost.filter { l -> news.any { it is HistoryChange.Deleted || it is HistoryChange.LabelsRemoved && l in it.labelIds } }
                if (unsure.isEmpty()) break
                val (again, more) = listLabels(unsure)
                listed = listed.mapValues { (label, ids) -> ids + again[label].orEmpty() }
                pages += more
                sinceListing(state, latest).let { (changes, upTo) -> news = changes; latest = upTo }
                since = since + news
            }
            val now = History.relabel(had, listed, since).filter { (id, labels) -> labels != had[id] }.mapKeys { held.getValue(it.key).id }
            for (batch in now.entries.chunked(minOf(batchSize, SHORT_WRITE))) write {
                store.setLabels(account, batch.filter { it.key !in changedHere }.associate { it.key to it.value })
            }
            log("Read the labels of ${held.size} messages already here again, in $pages requests: ${now.size} had changed")
        }
        val next = SyncSteps.relabelled(state)
        save(store.account(account)!!, next)
        progress.phase = "fetching"
        return next
    }

    /** The messages (provider ids) with each of [labels], and how many requests that took. A label Gmail doesn't know is left out. */
    private fun listLabels(labels: Collection<String>): Pair<Map<String, Set<String>>, Int> {
        val pages = AtomicInteger()
        val pool = Executors.newFixedThreadPool(concurrency)
        try {
            val lists = labels.map { label ->
                label to pool.submit(Callable {
                    val ids = HashSet<String>()
                    var token: String? = null
                    try {
                        do {
                            check()
                            val page = gmail.listMessages(token, pageSize, label)
                            pages.incrementAndGet()
                            page.ids.mapTo(ids) { it.first }
                            token = page.nextPageToken
                        } while (token != null)
                        ids
                    } catch (e: GmailException) {
                        if (e.status != 400) throw e
                        null
                    }
                })
            }
            return lists.mapNotNull { (label, ids) -> await(ids)?.let { label to it } }.toMap() to pages.get()
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Reads again, read-only, the Message-ID, In-Reply-To and References of up to [threadingPerRun] messages stored
     * before Mail kept them, and links them (threads from headers). Once every message has them, it costs one count.
     */
    private fun readThreading(account: String) {
        if (threadingPerRun <= 0) return
        if (progress.threadingLeft == 0L) return
        var left = store.threadingUnreadCount(account)
        progress.threadingLeft = left
        if (left == 0L) return
        progress.phase = "reading threading headers"
        val pool = Executors.newFixedThreadPool(concurrency)
        try {
            var done = 0
            while (done < threadingPerRun) {
                check()
                val nodes = store.threadingUnread(account, minOf(batchSize, threadingPerRun - done))
                if (nodes.isEmpty()) break
                val results = fetch(pool, nodes.map { it.providerId }, gmail::threadingHeaders)
                // Gone or refused: marked read with none, so it isn't asked for again.
                val got = nodes.map { n -> (results[n.providerId] as? Fetch.Got)?.let { n.withThreading(it.message.headers) } ?: n.copy(idsRead = true, answersId = n.answersId.orEmpty()) }
                check()
                write { store.saveThreading(got) }
                done += nodes.size
                left -= nodes.size
                progress.threadingLeft = maxOf(0, left)
            }
            log("Read threading headers of $done messages; ${maxOf(0, left)} to go")
        } finally {
            pool.shutdownNow()
        }
    }

    /** Whether this engine has logged [compareThreading]'s counts: once a start, as they change slowly. */
    @Volatile private var compared = false

    /**
     * Logs, counts only, how the conversations from headers differ from Gmail's threads in [account]
     * ([MailStore.threadingComparison]): once every stored message's headers are read, once a start.
     */
    private fun compareThreading(account: String) {
        if (compared || progress.threadingLeft != 0L) return
        compared = true
        val c = store.threadingComparison(account)
        log("Threads from headers against Gmail's: of ${c.threads} threads, ${c.joined} are joined with another of this account's, ${c.unlinked} hold messages no header links")
    }

    /** What fetching one message gave. */
    private sealed interface Fetch {
        data class Got(val message: GmailMessage) : Fetch
        /** Deleted since it was listed. */
        data object Gone : Fetch
        /** Gmail refuses it for good (400 failedPrecondition, seen for a handful of messages): kept as a stub. */
        data object Refused : Fetch
    }

    /**
     * Gets [ids] [concurrency] at a time, by [get] (a message's metadata unless told otherwise; null when gone). [stop]
     * ends it partway. Once [cut] says so those not begun are left out of what it gives, but for the first few: a batch
     * always comes to something.
     */
    private fun fetch(pool: java.util.concurrent.ExecutorService, ids: List<String>, get: (String) -> GmailMessage? = gmail::message, cut: () -> Boolean = { false }): Map<String, Fetch> =
        ids.mapIndexed { i, id ->
            id to pool.submit(Callable {
                check()
                if (i >= concurrency && cut()) null
                else try {
                    get(id)?.let { Fetch.Got(it) } ?: Fetch.Gone
                } catch (e: GmailException) {
                    if (e.status != 400) throw e
                    log("Gmail refuses one message (${e.message?.substringAfter(": ")}): skipped")
                    Fetch.Refused
                }
            })
        }.mapNotNull { (id, f) -> await(f)?.let { id to it } }.toMap()

    /** What [f] comes to, not waited for once [stop] says so. */
    private fun <T> await(f: Future<T>): T {
        while (true) {
            check()
            try {
                return f.get(STOP_LOOK_MILLIS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
            } catch (e: ExecutionException) {
                throw if (e.cause is SyncStoppedException) SyncStoppedException() else e
            }
        }
    }

    /**
     * Applies Gmail's history since [from], [state]'s historyId; throws [HistoryExpiredException] when it is too old.
     * [listing]: the first sync still going on ([SyncState.Under.startHistoryId]), null for none.
     */
    private fun incremental(account: String, state: SyncState, from: String, listing: String? = null): SyncState {
        val (changes, latest) = changesSince(from)
        if (changes.isNotEmpty() || !notYet.isEmpty) {
            val stored = store.labelsOf((changes.map { it.messageId } + notYet.ids).map { Ids.message(account, it) }.toSet())
            val plan = History.plan(changes, toCome = listing != null) { Ids.message(account, it) in stored }
            // Those deleted meanwhile, as a draft's earlier copies are, cost nothing more.
            val again = notYet.ids.filterTo(LinkedHashSet()) { it !in plan.delete && Ids.message(account, it) !in stored }
            val old = notYet.listed - changes.filterIsInstance<HistoryChange.Added>().map { it.messageId }.toSet()
            val gone = apply(account, plan.copy(fetch = plan.fetch + again), listing, old)
            val found = again.count { it !in gone }
            if (found > 0) log("$found of ${again.size} messages Gmail couldn't give at first are there, asked for again")
            notYet = notYet.after(gone)
            log("Incremental: ${plan.fetch.size + again.count { it !in plan.fetch }} fetched, ${plan.delete.size} deleted, ${plan.labels.size} relabelled")
        }
        progress.lastIncrementalAt = System.currentTimeMillis()
        return SyncSteps.appliedHistory(state, latest)
    }

    /** Every change in Gmail's history since [from], and the historyId that goes up to. */
    private fun changesSince(from: String): Pair<List<HistoryChange>, String> {
        val changes = mutableListOf<HistoryChange>()
        var token: String? = null
        var latest = from
        do {
            check()
            val page = gmail.history(from, token)
            changes += page.changes
            latest = SyncSteps.newer(latest, page.historyId)
            token = page.nextPageToken
        } while (token != null)
        return changes to latest
    }

    /** [changesSince] for a listing still going on; none when that is too old even from where the listing began, as in [look]. */
    private fun sinceListing(state: SyncState.Under, from: String): Pair<List<HistoryChange>, String> = try {
        changesSince(from)
    } catch (e: HistoryExpiredException) {
        if (!resynced || state.historyId != state.startHistoryId) throw e
        emptyList<HistoryChange>() to from
    }

    /** Does what [plan] says, telling of none of [old] as arrived, and gives those of its messages to fetch that Gmail says aren't there. */
    private fun apply(account: String, plan: HistoryPlan, listing: String?, old: Set<String>): Set<String> {
        val notThere = HashSet<String>()
        store.deleteShortly(plan.delete.map { Ids.message(account, it) }, forget, ::write)
        // Applied to the labels as they are by each write: another between two may have set some, and the history says each change once.
        for (some in plan.labels.entries.chunked(SHORT_WRITE)) write {
            val edits = some.associate { Ids.message(account, it.key) to it.value }
            store.setLabels(account, store.labelsOf(edits.keys).mapValues { (id, now) -> History.applyLabels(now, edits.getValue(id)) })
        }
        if (plan.fetch.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(concurrency)
            try {
                for (chunk in plan.fetch.chunked(batchSize)) {
                    check()
                    val results = fetch(pool, chunk)
                    check()
                    // Marked as the listing's, whose end deletes what it didn't see.
                    val parsed = results.values.filterIsInstance<Fetch.Got>().map { Mapping.parse(account, it.message) }
                        .map { p -> if (listing == null) p else p.copy(node = p.node.copy(listedIn = listing)) }
                    store.saveFetchedShortly(account, parsed, { here -> arrived(account, here.filter { it.node.providerId !in old }) }, ::write)
                    // Listed in history and gone by now: deleted since, all but always ([NotYet]).
                    val gone = results.filterValues { it is Fetch.Gone }.keys
                    store.deleteShortly(gone.map { Ids.message(account, it) }, forget, ::write)
                    notThere += gone
                }
            } finally {
                pool.shutdownNow()
            }
        }
        return notThere
    }
}

/**
 * How often a list is read at most when something seems gone from it. Google doesn't say what a page token stands for: if
 * a place in the list, then one that goes while the pages are read moves another, unchanged, past them unseen, and no
 * history would ever bring that one back. So nothing is taken for gone, or for having lost a label, unless two readings
 * lack it, and the last had nothing go meanwhile by Gmail's history. With mail going all the time, this many: a label all
 * of them lack is then taken off, as any later change puts that right, but a message is asked for before it is deleted here.
 */
private const val LIST_TIMES = 5

/**
 * How many pages of a listing have the headers of what isn't here fetched at once, before the next page ([SyncEngine.newest]):
 * the newest 1,000 messages. Each new one takes a quarter of a second of Gmail's quota, or a little more once bodies
 * take their fifth, so no more than some five minutes go by before the rest is listed and the labels of older mail are put right.
 */
private const val NEWEST_PAGES = 2

/** How many of those are written at once: the first show after six seconds, not after the 47 that a batch of 200 takes. */
private const val NEWEST_BATCH = 25

/** How often a sync waiting for Gmail, or for its own writes, looks whether it is to stop. */
private const val STOP_LOOK_MILLIS = 50L

/** A sync ended by its stop check (signing out): nothing went wrong. */
class SyncStoppedException : RuntimeException("The sync was stopped")
