package org.liberationdata.mail.sync

import com.fasterxml.jackson.databind.JsonNode
import org.liberationdata.mail.gmail.GmailCall
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.Mime
import org.liberationdata.mail.gmail.MessageContent
import org.liberationdata.mail.gmail.MimeAttachment
import org.liberationdata.mail.html.HtmlSafety
import org.liberationdata.mail.html.Snippets
import org.liberationdata.mail.search.FileDoc
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.search.beside
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.Attachments
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.Splits
import org.liberationdata.mail.store.Thumbnailer
import org.liberationdata.mail.store.Thumbs
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.withLock

/**
 * Settings › Reading › Download attachments: which files are fetched ahead, before anyone opens them. Every file is
 * fetched when it is opened, whatever this says.
 */
enum class Download(val json: String) {
    /** Every file, newest first. */
    ALL("all"),
    /** The files of the last [Preload.RECENT_DAYS] days: the default. */
    RECENT("recent"),
    /** None: each file only when it is opened (with its thumbnail then). */
    OPENED("opened");

    companion object {
        val DEFAULT = RECENT
        fun of(json: String?): Download? = entries.firstOrNull { it.json == json }
    }
}

/** Which attachment files are fetched ahead, before anyone opens them, by the [Download] choice. */
object Preload {
    /** "Recent": about three months. */
    const val RECENT_DAYS = 90L
    private const val DAY = 86_400_000L
    /** Nothing more is fetched ahead while the disk holding the files has less free than this. */
    const val FREE_FLOOR_BYTES = 5L * 1024 * 1024 * 1024

    /** The earliest message time whose files are fetched ahead; null for none at all. */
    fun since(now: Long, choice: Download = Download.DEFAULT): Long? = when (choice) {
        Download.ALL -> Long.MIN_VALUE
        Download.RECENT -> now - RECENT_DAYS * DAY
        Download.OPENED -> null
    }

    /** A file is fetched ahead when its message is from the time [choice] covers and it isn't on disk or refused. */
    fun wanted(a: AttachmentNode, now: Long, choice: Download = Download.DEFAULT): Boolean {
        val since = since(now, choice) ?: return false
        return a.localPath == null && a.failed != true && a.at != null && a.at >= since
    }
}

/** What the content fetch is doing, for `GET /api/sync/status`. */
class ContentProgress {
    @Volatile var phase: String = "idle"
    val bodiesThisRun = AtomicLong()
    val filesThisRun = AtomicLong()
    val onDemand = AtomicLong()
    @Volatile var startedAt: Long? = null
    @Volatile var lastError: String? = null
}

/**
 * Where a message's body and files come from: Gmail's API ([GmailContent]), an IMAP server
 * ([org.liberationdata.mail.imap.ImapContent]) or Microsoft Graph ([org.liberationdata.mail.graph.GraphContent]).
 * [ContentFetcher] stores what any of them gives the same way.
 */
interface ContentSource {
    /**
     * [m]'s body and files as [Mime.walk] gives Gmail's from its MIME tree (with no [MessageContent.pending] left:
     * every text part read), inline pictures marked. A file may come without its data, to fetch by [download]. Null
     * when the provider no longer has the message; a [ContentRefusedException] when it won't give this one. [urgent]:
     * whether someone is waiting for it, asked as it goes, since they may come to while it waits its turn.
     */
    fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent?

    /** The bytes of [a], a file on [m]; null when the provider no longer has it. */
    fun download(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray?

    /**
     * A source for [ms], about to be fetched together, where this one can give several in one answer: it does so as they are
     * [fetch]ed. For that once: what it holds goes with it. Null when there is nothing to gain: they are fetched from this
     * one then. (Null rather than this one, so that a source that wraps another by delegation isn't passed over for it.)
     */
    fun together(ms: List<MessageNode>): ContentSource? = null

    /** Whether a message can have other files later, its id the same: one that no longer has a file is read again. */
    val filesChange: Boolean get() = false

    /** A word on the pace for the log, if the source has one. */
    fun pace(): String? = null
}

/** The provider won't give this one message's content (Gmail's 400): skipped, never asked for again. */
class ContentRefusedException(message: String) : RuntimeException(message)

/** Bodies and files from Gmail (messages.get and threads.get with format=full, and messages.attachments.get, all GETs). */
class GmailContent(private val gmail: GmailClient) : ContentSource {
    override fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent? {
        val full = gmail.messageFull(m.providerId, urgent) ?: return null
        return content(m, full, urgent)
    }

    /**
     * A Gmail thread with [WHOLE_FROM] or more of [ms] is read whole, once, as the first of them is fetched (#182): what it
     * costs is the same however many it holds. It brings those already here too, whose bodies are then left. One it doesn't
     * hold (Gmail may leave out what is in Trash or Spam), or any when it can't be had, is asked for alone as ever.
     */
    override fun together(ms: List<MessageNode>): ContentSource? {
        val whole = ms.groupBy { Splits.providerThread(it.threadId) }.filterValues { it.size >= WHOLE_FROM }.mapValues { (thread, of) -> Whole(thread, of.map { it.providerId }.toSet()) }
        if (whole.isEmpty()) return null
        return object : ContentSource by this {
            override fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent? {
                val full = whole[Splits.providerThread(m.threadId)]?.take(m.providerId, urgent) ?: return this@GmailContent.fetch(m, urgent)
                return content(m, full, urgent)
            }
        }
    }

    /** The messages [ids] of a Gmail [thread], read together once. */
    private inner class Whole(private val thread: String, private val ids: Set<String>) {
        /** Those not taken yet; null until asked for. */
        private var held: MutableMap<String, JsonNode>? = null
        /** Whoever comes for one, so that the answer is urgent once any of them is. */
        private val urgent = CopyOnWriteArrayList<() -> Boolean>()

        /** The message as Gmail gave it, once: null when it isn't there (any more). */
        fun take(id: String, urgent: () -> Boolean): JsonNode? {
            this.urgent += urgent
            return synchronized(this) {
                val left = held ?: mutableMapOf<String, JsonNode>().also { held = it }.apply {
                    try {
                        putAll(gmail.threadFull(thread) { this@Whole.urgent.any { it() } }.filterKeys(ids::contains))
                    } catch (_: IOException) {
                        // Gmail's own errors too: each is asked for alone, and says what is wrong if that fails as well.
                    }
                }
                left.remove(id)
            }
        }
    }

    /** A format=full answer with its large body parts fetched. */
    internal fun content(m: MessageNode, full: JsonNode, urgent: () -> Boolean): MessageContent {
        val walked = Mime.walk(full.path("payload"))
        if (walked.pending.isEmpty()) return walked
        val texts = mutableListOf<String>().apply { walked.text?.let(::add) }
        val htmls = mutableListOf<String>().apply { walked.html?.let(::add) }
        for (p in walked.pending) {
            val bytes = gmail.attachment(m.providerId, p.attachmentId, urgent) ?: continue
            (if (p.html) htmls else texts) += Mime.bodyText(bytes, p.html, p.contentType)
        }
        val html = htmls.takeIf { it.isNotEmpty() }?.joinToString("\n")
        return MessageContent(
            text = texts.takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
            html = html,
            attachments = Mime.markInline(walked.attachments, html),
            textApart = walked.textApart,
        )
    }

    /**
     * Gmail's attachmentIds are not stable between fetches of a message; when the stored one no longer works, the
     * message is read again for a fresh one (by part id).
     */
    override fun download(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray? {
        a.providerAttachmentId?.let { id -> gmail.attachment(m.providerId, id, urgent)?.let { return it } }
        val full = gmail.messageFull(m.providerId, urgent) ?: return null
        val part = Mime.walk(full.path("payload")).attachments.firstOrNull { it.partId == a.partId } ?: return null
        return part.data ?: part.attachmentId?.let { gmail.attachment(m.providerId, it, urgent) }
    }

    override fun pace() = "quota rate ${gmail.limiter.rate.toInt()} units/s"

    private companion object {
        /** From so many messages a thread costs less whole than each alone ([GmailCall]: 120 units, or 60 each). */
        val WHOLE_FROM = GmailCall.THREADS_GET_FULL.units / GmailCall.MESSAGES_GET_FULL.units + 1
    }
}

/**
 * Bodies and attachments from the account's provider ([ContentSource]: Gmail or IMAP), read-only.
 *
 * In the background ([run]) it takes every message whose body isn't stored, newest first, [batch] at a time with
 * [concurrency] requests at once, so the mail you look at first is ready first and a stopped run carries on where it
 * was. Each is stored as it comes, its files put in their places as it is (no message is fetched and not stored), in a
 * transaction of its own: 13 to 15 ms each against 1.5 in batches of 40, on 10,000 messages (SaveContentBench), where
 * Gmail gives one read alone every 700 ms at most and an IMAP server some tens a second. The window is told of them a batch at a
 * time. One that can't be fetched is put off ([PutOff]) and the rest go on. Once the bodies are there it fetches ahead
 * the files [download] asks for ([Preload]: the last three months by default), each with its thumbnail ([Thumbs]). Someone waiting goes first: [bodiesNow] (a thread opened) and [fileNow] (a file opened) go
 * ahead of the background (on Gmail, [GmailClient]'s `urgent`). A message the background has taken is fetched once all
 * the same: opened while it waits in the batch it goes at once instead, and opened while it is being fetched, that fetch
 * becomes urgent ([InFlight]). One put off that someone opens is tried at once. A file fetched because it was opened gets its thumbnail just after, on a
 * thread of its own, so the person waiting for it isn't kept.
 *
 * Everything is written by [writing]: once [close] has returned nothing more is, whatever still runs.
 */
class ContentFetcher(
    private val source: ContentSource,
    private val store: MailStore,
    private val files: ContentFiles,
    private val index: SearchIndex?,
    private val concurrency: Int = 4,
    private val batch: Int = 40,
    private val log: (String) -> Unit = ::println,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Settings › Reading › Download attachments, read at each pass. */
    private val download: () -> Download = { Download.DEFAULT },
    /** Free bytes on the disk the files are kept on: no fetching ahead under [Preload.FREE_FLOOR_BYTES]. */
    private val freeSpace: () -> Long = { runCatching { java.nio.file.Files.getFileStore(files.root).usableSpace }.getOrDefault(Long.MAX_VALUE) },
) : AutoCloseable {
    /** Gmail's, as before sources. */
    constructor(
        gmail: GmailClient,
        store: MailStore,
        files: ContentFiles,
        index: SearchIndex?,
        concurrency: Int = 4,
        batch: Int = 40,
        log: (String) -> Unit = ::println,
        clock: () -> Long = System::currentTimeMillis,
        download: () -> Download = { Download.DEFAULT },
    ) : this(GmailContent(gmail), store, files, index, concurrency, batch, log, clock, download)

    private val thumbs = Thumbs(store, files, log)
    /** Thumbnails of files someone opened: made after the file is given to them. */
    private val thumbPool: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "thumbnails-opened").apply { isDaemon = true } }

    val progress = ContentProgress()
    private val pool: ExecutorService = Executors.newFixedThreadPool(concurrency)
    /** Someone's waiting: their own threads, so they never queue behind a background batch. */
    private val urgentPool: ExecutorService = Executors.newFixedThreadPool(concurrency)
    private val inFlight = ConcurrentHashMap<String, InFlight>()
    /** Files someone waits for, so the background's fetch of one of them becomes urgent. */
    private val filesWanted: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val fileLocks = ConcurrentHashMap<String, Any>()
    private val wake = Semaphore(0)
    internal val putOff = PutOff(clock)
    @Volatile private var closed = false
    /** New mail is here since the last batch was chosen. */
    @Volatile private var newer = false
    /** The oldest message time of the last background batch. */
    @Volatile private var oldestTaken: Long? = null

    /**
     * Ends it: waits for what is being written (a message, at most: some ms) and for nothing else, and lets nothing be
     * written after. Whoever waits for a message is told at once; what still comes in is dropped.
     */
    override fun close() {
        closed = true
        store.alone { }
        pool.shutdownNow()
        urgentPool.shutdownNow()
        thumbPool.shutdownNow()
        inFlight.values.forEach { it.end(SyncStoppedException()) }
    }

    /**
     * [block], which writes to the store, the search index or the disk, with nothing else written meanwhile: not once this
     * is closed. [close] waits for this lock, so it is looked at inside it.
     */
    private fun <T> writing(block: () -> T): T = index.beside(store) {
        // After an erase of the search index going on, not with the store's lock held waiting for it.
        store.alone {
            if (closed) throw SyncStoppedException()
            block()
        }
    }

    /** Wakes the background loop now (new mail came in) rather than at its next look. */
    fun wake() = wake.release()

    /** New mail has been stored: its bodies go next, before the rest of a batch of older ones, or of files fetched ahead. */
    fun newMail() {
        newer = true
        wake()
    }

    /** Get new mail: what couldn't be fetched is tried now. */
    fun retryNow() {
        putOff.retry()
        wake()
    }

    /** The account's server answered its sync: what it fails to give from now on is that message's or file's own. */
    fun serverAnswered() = putOff.answered()

    /** The background loop: forever, unless [stop] says so. */
    fun run(account: () -> String?, stop: () -> Boolean = { false }, idleSeconds: Long = 60) {
        while (!stop()) {
            val acct = account()
            try {
                if (acct != null) runOnce(acct, stop)
                progress.lastError = null
            } catch (e: Exception) {
                // Whatever signing out made of it.
                if (stop()) return
                progress.lastError = "${e.javaClass.simpleName}: ${e.message}"
                log("Content fetch stopped: ${progress.lastError}; trying again in a minute")
            } finally {
                progress.phase = "idle"
            }
            try {
                wake.tryAcquire(idleSeconds, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                if (stop()) return
            }
            wake.drainPermits()
        }
    }

    /** Every body not stored yet, newest first, then the files [download] asks for; then returns. */
    fun runOnce(account: String, stop: () -> Boolean = { false }) {
        putOff.begin()
        forgetGone()
        try {
            reindex()
            // Newest first: once the bodies reach past the recent months, those months' files are fetched before the rest
            // (with All too, so choosing more doesn't keep the recent files waiting for every body).
            var preloaded = false
            while (!stop() && backfill(account, stop) > 0) {
                val recent = Preload.since(clock(), download())?.let { Preload.since(clock(), Download.RECENT) }
                if (!preloaded && recent != null && (oldestTaken ?: Long.MAX_VALUE) < recent) {
                    preload(account, stop)
                    // Left for new mail: they come after it, not after every body.
                    preloaded = !newer
                }
            }
            if (!stop()) preload(account, stop)
        } catch (_: SyncStoppedException) {
            // Signing out: nothing went wrong.
        } finally {
            progress.phase = "idle"
        }
    }

    /** What is put off goes with its message, or its file: kept, it would stay until a restart (#279). */
    private fun forgetGone() {
        val held = putOff.ids
        if (held.isEmpty()) return
        val messages = store.messages(held).mapTo(HashSet()) { it.id }
        putOff.forget(held.filter { it !in messages && store.attachment(it) == null })
    }

    /**
     * One batch of bodies, newest first, each stored as it comes. Returns how many messages it took (0: none left but those
     * put off). [stop] ends it at once, with a [SyncStoppedException]: those being fetched are stored if they come before it
     * is closed. Throws what the last one failed with when the server doesn't answer ([PutOff.down]).
     */
    fun backfill(account: String, stop: () -> Boolean = { false }): Int {
        progress.phase = "bodies"
        if (progress.startedAt == null) progress.startedAt = clock()
        newer = false
        val messages = store.unbodied(account, batch + inFlight.size + putOff.size).filter { !inFlight.containsKey(it.id) && !putOff.waits(it.id) }.sortedBy { putOff.order(it.id) }.take(batch)
        if (messages.isEmpty()) return 0
        oldestTaken = messages.mapNotNull { it.at }.minOrNull()
        val changed = Changed()
        var failure: Throwable? = null
        var got = 0L
        try {
            val from = source.together(messages) ?: source
            for (one in messages.map { begin(it, from, urgent = false, stop, changed) }) when (val e = one.outcome(stop)) {
                null -> got++
                is SyncStoppedException -> if (closed || stop()) throw e
                else -> failure = e
            }
        } finally {
            changed.tell()
        }
        val n = progress.bodiesThisRun.addAndGet(got)
        if (got > 0 && n % 1000 < got) {
            val secs = maxOf(1L, (clock() - (progress.startedAt ?: clock())) / 1000)
            log("Bodies: $n this run (%.1f/s${source.pace()?.let { ", $it" } ?: ""})".format(n.toDouble() / secs))
        }
        // Down by what openings met alone, too: those left of the batch weren't asked for, nor would be the next one's.
        if (putOff.down) throw failure.let { it as? Exception ?: IOException("the mail server doesn't answer", it) }
        return messages.size
    }

    /**
     * The bodies of these messages (node ids) now, those not stored yet and those whose HTML is gone from the disk, ahead of the background. Throws what one failed
     * with once the rest are in, or a [SyncStoppedException] at once when it is closed.
     */
    fun bodiesNow(messageIds: Collection<String>) {
        // Looked at again in the lock, as another opening may have had it fetched since: only those few, not a long conversation's all.
        htmlGone(messageIds).takeIf { it.isNotEmpty() }?.let { gone -> writing { store.forgetHtml(htmlGone(gone)) } }
        val missing = store.messages(messageIds).filter { it.fetched == true && it.bodyFetched == null }
        if (missing.isEmpty()) return
        progress.onDemand.addAndGet(missing.size.toLong())
        val changed = Changed()
        val never = { false }
        var failure: Throwable? = null
        try {
            val from = source.together(missing) ?: source
            for ((m, first) in missing.map { it to begin(it, from, urgent = true, never, changed) }) {
                var one = first
                var e = one.outcome(never)
                // The background gave it up unfetched just as this came to wait for it.
                while (e is SyncStoppedException && !closed) {
                    one = begin(m, from, urgent = true, never, changed)
                    e = one.outcome(never)
                }
                if (e is SyncStoppedException) throw e
                failure = failure ?: e
            }
        } finally {
            changed.tell()
        }
        failure?.let { throw it }
    }

    /** Those of [messageIds] whose HTML the store says is here and isn't: removed in error, or the store put back from before. */
    private fun htmlGone(messageIds: Collection<String>) = store.htmlFiles(messageIds).filterValues { files.file(it) == null }.keys

    /** The threads whose bodies one batch, or one opening, has stored: the window is told of them together. */
    private inner class Changed {
        private val threads: MutableSet<String> = ConcurrentHashMap.newKeySet()

        operator fun plusAssign(thread: String) {
            threads += thread
        }

        fun tell() {
            if (!closed) store.changes.publish(Changes.Kind.CONTENT, threads.toSet())
        }
    }

    /** [m]'s fetch [from] the source: begun now, or the one that has it already, made urgent if this is. */
    private fun begin(m: MessageNode, from: ContentSource, urgent: Boolean, stop: () -> Boolean, changed: Changed): InFlight {
        val mine = InFlight(m.id, from, stop, changed)
        val one = inFlight.putIfAbsent(m.id, mine) ?: mine
        if (urgent) one.wanted = true
        // One of a batch, to be asked for alone: with these instead.
        if (one.from === source) one.from = from
        // Another's and not begun: it goes on the urgent threads too, and whichever comes to it first fetches it.
        if (one === mine || (urgent && !one.begun.get())) try {
            (if (urgent) urgentPool else pool).execute(one::run)
        } catch (_: RejectedExecutionException) {
            one.end(SyncStoppedException())
        }
        return one
    }

    /**
     * A message being fetched and stored, or waiting in a batch to be, so that opening it then fetches it no second time;
     * [wanted] once someone waits for it. It is over once it is stored.
     */
    private inner class InFlight(private val id: String, @Volatile var from: ContentSource, private val stop: () -> Boolean, private val changed: Changed) {
        private val over = CompletableFuture<Unit>()
        val begun = AtomicBoolean()
        @Volatile var wanted = false

        /** Waits for it: null when it is stored (or not to be had), else what it failed with. [stop] ends the wait. */
        fun outcome(stop: () -> Boolean): Throwable? {
            while (true) try {
                over.get(LOOK_MILLIS, TimeUnit.MILLISECONDS)
                return null
            } catch (_: TimeoutException) {
                if (stop()) return SyncStoppedException()
            } catch (e: ExecutionException) {
                return e.cause ?: e
            }
        }

        fun end(failure: Throwable?) {
            inFlight.remove(id, this)
            if (failure == null) over.complete(Unit) else over.completeExceptionally(failure)
        }

        /** Fetches and stores it, unless that has begun. */
        fun run() {
            if (!begun.compareAndSet(false, true)) return
            end(try {
                // The rest of a batch that signing out, new mail or a server that doesn't answer ended.
                if (!wanted && (stop() || newer || putOff.down)) SyncStoppedException()
                else {
                    fetchAndStore()
                    null
                }
            } catch (e: Throwable) {
                if (closed || e is SyncStoppedException) SyncStoppedException()
                else {
                    log("A message couldn't be fetched (${e.javaClass.simpleName}): tried again in ${putOff.failed(id) / 60_000} min")
                    e
                }
            })
        }

        private fun fetchAndStore() {
            // As it is now: another may have fetched it just before this took it, or the sync deleted it.
            val m = store.messages(listOf(id)).firstOrNull()?.takeIf { it.bodyFetched == null } ?: return
            val found = try {
                fetched(m)
            } catch (e: Exception) {
                if (!refused(e)) throw e
                // The provider refusing one message (Gmail's 400) is that message's problem, not the run's.
                log("The mail server refuses one message's body: skipped")
                null
            }
            // Gone since, or refused: nothing to fetch, ever.
            if (found == null) writing { store.markBodyless(listOf(id)) } else store(m, found)
            putOff.worked(id)
        }

        private fun refused(e: Exception) = (e is GmailException && e.status == 400) || e is ContentRefusedException

        /** From the provider. One that fails just as someone came to wait for it is tried once more for them. */
        private fun fetched(m: MessageNode): MessageContent? {
            val waited = wanted
            return try {
                from.fetch(m) { wanted }
            } catch (e: Exception) {
                if (waited || !wanted || closed || refused(e)) throw e
                from.fetch(m) { true }
            }
        }

        /** The message, its files and its words for search: all of it, or nothing. Not once it is deleted, or this closed. */
        private fun store(m: MessageNode, found: MessageContent) = files.staging().use { staged ->
            val made = content(m, found, staged)
            writing {
                // Its conversation may have been split, or joined, meanwhile, and its sender or subject put right.
                val held = store.messages(listOf(m.id)).firstOrNull() ?: return@writing
                val thread = held.threadId
                val c = made.copy(
                    threadId = thread, body = made.body?.copy(threadId = thread, subject = held.subject, sender = held.sender()),
                    attachments = if (thread == made.threadId) made.attachments else made.attachments.map { it.copy(threadId = thread) },
                )
                var kept = c
                staged.keep { kept = store.saveContent(listOf(c), tell = false).single() }
                changed += thread
                index?.index(listOfNotNull(c.body))
                index?.indexFiles(fileDocs(kept))
            }
        }
    }

    /** The store's view of a walked message: the HTML and the files that came with it [staged]. */
    private fun content(m: MessageNode, walked: MessageContent, staged: ContentFiles.Staging): MailStore.Content {
        val html = walked.html
        val text = walked.text
        val attachments = walked.attachments.map { attachmentNode(m, it, staged) }
        val now = clock()
        // A text/plain part that is really HTML is kept, searched and read as its words, not its markup (#27).
        val textIsHtml = text != null && Snippets.isHtml(text)
        val body = if (text == null && html == null) null else BodyNode(
            id = m.id,
            threadId = m.threadId,
            account = m.account,
            at = m.at,
            subject = m.subject,
            sender = m.sender(),
            text = (if (textIsHtml) HtmlSafety.text(text!!) else text ?: html?.let(HtmlSafety::text))?.take(MAX_TEXT),
            plain = text != null && !textIsHtml,
            htmlFile = html?.let { staged.html(m.id, it) },
            fetchedAt = now,
            textApart = walked.textApart,
        )
        // A message listed without a snippet (IMAP gives none, Gmail's may have been all markup) gets one from its body.
        val snippet = if (m.snippet == null && body != null) Snippets.ofBody(text, html) else null
        return MailStore.Content(m.id, m.threadId, body, attachments, snippet)
    }

    private fun attachmentNode(m: MessageNode, a: MimeAttachment, staged: ContentFiles.Staging): AttachmentNode {
        val id = "${m.id}:a:${a.partId}"
        // A file that came in the message (a small one, from Gmail) is kept now, whatever Download says: it is here
        // already, and there is nothing more to fetch. Its thumbnail is made now too.
        val path = a.data?.let { staged.file(id, it) }
        val (thumb, noThumb) = if (path != null) thumbs.forNew(id, a.mimeType, a.name, staged.path(path), staged) else null to null
        return AttachmentNode(
            id = id,
            messageId = m.id,
            account = m.account,
            threadId = m.threadId,
            at = m.at,
            partId = a.partId,
            providerAttachmentId = a.attachmentId,
            name = a.name,
            mimeType = a.mimeType,
            size = a.size,
            contentId = a.contentId,
            inline = a.inline,
            listed = Attachments.listed(a.inline, a.mimeType, a.size),
            localPath = path,
            fetchedAt = path?.let { clock() },
            thumbPath = thumb,
            noThumb = noThumb,
        )
    }

    /**
     * Fetches ahead the files [download] asks for, newest first, each with its thumbnail; [stop] (signing out) ends it
     * between files, and so do new mail and a disk with less than [Preload.FREE_FLOOR_BYTES] free. One that can't be fetched is put off, as a message is.
     */
    fun preload(account: String, stop: () -> Boolean = { false }) {
        progress.phase = "files"
        var lowSaid = false
        while (true) {
            val now = clock()
            val choice = download()
            val since = Preload.since(now, choice) ?: return
            val wanted = store.filesToPreload(account, since, 20 + putOff.size).filter { Preload.wanted(it, now, choice) && !putOff.waits(it.id) }.sortedBy { putOff.order(it.id) }
            if (wanted.isEmpty()) return
            for (a in wanted) {
                if (stop() || newer) return
                if (freeSpace() < Preload.FREE_FLOOR_BYTES) {
                    if (!lowSaid) log("Files aren't fetched ahead: the disk has under ${Preload.FREE_FLOOR_BYTES shr 30} GB free. Each is fetched when opened.")
                    lowSaid = true
                    return
                }
                try {
                    if (fileOf(a, urgent = false) != null) progress.filesThisRun.incrementAndGet()
                } catch (e: Exception) {
                    if (closed || stop() || e is SyncStoppedException) return
                    log("A file couldn't be fetched (${e.javaClass.simpleName}): tried again in ${putOff.failed(a.id) / 60_000} min")
                    if (putOff.down) throw e
                }
            }
        }
    }

    /**
     * An attachment's file, fetched now if it isn't on disk; null when the provider no longer has it. An [IOException] when
     * it doesn't answer (an IMAP connection throws its own exceptions instead), or this is closed meanwhile. [urgent] false: for work in the background (a guest's reply read,
     * #244), paced as the files fetched ahead are, behind anyone waiting.
     */
    fun fileNow(attachmentId: String, urgent: Boolean = true): Pair<AttachmentNode, Path>? {
        val a = store.attachment(attachmentId) ?: return null
        if (urgent) filesWanted += a.id
        val path = try {
            fileOf(a, urgent)
        } catch (e: SyncStoppedException) {
            throw IOException("signed out of meanwhile", e)
        } finally {
            if (urgent) filesWanted -= a.id
        } ?: return null
        return a to path
    }

    /** [a]'s file, downloaded unless it is here. [forTile]: only its thumbnail stays, and this is null, unless it is [kept]. */
    private fun fileOf(a: AttachmentNode, urgent: Boolean, forTile: Boolean = false): Path? = synchronized(fileLocks.computeIfAbsent(a.id) { Any() }) {
        try {
            // Fetched meanwhile by whoever held the lock.
            var current = store.attachment(a.id) ?: return null
            current.localPath?.let(files::file)?.let { return it }
            val m = store.messages(listOf(a.messageId)).firstOrNull() ?: return null.also { writing { store.markFileFailed(a.id) } }
            val bytes = source.download(m, current) { urgent || a.id in filesWanted }
            if (bytes == null) {
                writing {
                    store.markFileFailed(a.id)
                    // Its message has other files now: read again, so those listed are right.
                    if (source.filesChange) store.readAgain(m.id)
                }
                putOff.worked(a.id)
                return null
            }
            if (forTile && !kept(current)) {
                thumbs.makeAlone(current, bytes)
                // Opened while it was drawn, it is kept after all, not downloaded again.
                if (a.id !in filesWanted) {
                    putOff.worked(a.id)
                    return null
                }
                current = store.attachment(a.id) ?: return null
            }
            val rel = files.staging().use { staged ->
                val rel = staged.file(a.id, bytes)
                writing {
                    // Its message deleted meanwhile: nothing would know of it.
                    if (store.attachment(a.id) == null) null else rel.also { staged.keep { store.setFile(a.id, it, clock()) } }
                }
            }
            // Once it is kept: fetched and not kept, for want of room say, they would all be fetched again each minute.
            putOff.worked(a.id)
            if (rel == null) return null
            val path = files.file(rel)
            if (path != null && current.thumbPath?.let(files::file) == null && current.noThumb == null && Thumbnailer.drawable(current.mimeType, current.name)) {
                // Background: the thumbnail now, as this one fetch's work. Opened: just after, so the file isn't held up.
                if (urgent) runCatching { thumbPool.submit { runCatching { thumbs.make(current, path) } } } else thumbs.make(current, path)
            }
            path
        } finally {
            fileLocks.remove(a.id)
        }
    }

    /**
     * [a]'s thumbnail, gone from the disk though the store has it: drawn again from its file. Null when that is gone too:
     * both are forgotten then, to be fetched again as if they never had been (a list of files mustn't wait for that).
     */
    fun thumbAgain(a: AttachmentNode): Path? {
        val path = a.localPath?.let(files::file)
        if (path != null) thumbs.make(a, path)
        else writing { thumbs.forgetGone(a.id) }
        return store.attachment(a.id)?.thumbPath?.let(files::file)
    }

    /** One file at a time for the tiles ([thumbNow]), in the order asked. */
    private val tiles = ReentrantLock(true)

    /** A picture for a tile ([thumbNow]): its thumbnail, or the file itself where none can be made of it. */
    data class ForTile(val path: Path, val thumbnail: Boolean)

    /**
     * What a tile shows of a picture with no thumbnail yet (#658): made now, the file downloaded first if it isn't here. One
     * at a time for the account and paced as the background's, so whoever opens something waits behind one file at most, and
     * the server isn't asked for a grid of them at once. A file downloaded for this alone isn't kept, only its thumbnail
     * ([kept]). With no thumbnail to be had, a file that is here is itself; one that isn't is never downloaded for that.
     * Null when there is neither, or the provider no longer has it; an [IOException] as [fileNow]'s.
     */
    fun thumbNow(attachmentId: String): ForTile? {
        val a = store.attachment(attachmentId) ?: return null
        // Nothing to make, so it waits for no other's download.
        if (a.noThumb == true || !Thumbnailer.drawable(a.mimeType, a.name)) return a.localPath?.let(files::file)?.let { ForTile(it, thumbnail = false) }
        return tiles.withLock {
            val was = store.attachment(attachmentId) ?: return null
            // Made while this waited its turn.
            was.thumbPath?.let(files::file)?.let { return ForTile(it, thumbnail = true) }
            val here = was.localPath?.let(files::file)
            if (here == null && was.failed == true) return null
            val path = here ?: try {
                fileOf(was, urgent = false, forTile = true)
            } catch (e: SyncStoppedException) {
                throw IOException("signed out of meanwhile", e)
            }
            if (here != null) try {
                thumbs.make(was, here)
            } catch (_: IOException) {
                // Drawn and not kept, for want of room say.
            }
            store.attachment(attachmentId)?.thumbPath?.let(files::file)?.let { ForTile(it, thumbnail = true) } ?: path?.let { ForTile(it, thumbnail = false) }
        }
    }

    /**
     * Whether file [a], downloaded for its tile, stays: someone opens it meanwhile, or it would be fetched ahead ([preload]).
     * A path it still has is of one gone from the disk.
     */
    private fun kept(a: AttachmentNode): Boolean = a.id in filesWanted || Preload.wanted(a.copy(localPath = null), clock(), download()) && freeSpace() >= Preload.FREE_FLOOR_BYTES

    /**
     * The search index is built again from the Body nodes, their files with them, until it has been built in full
     * ([SearchIndex.built]): when it is new (deleted, or from before it existed), from before messages' times were kept, or
     * stopped part way. However many of either are in it already: what is stored meanwhile is indexed as it comes (#610).
     */
    private fun reindex() {
        val idx = index ?: return
        if (idx.built()) return
        var n = 0
        var f = 0
        // Every body's id read once, and those of messages with files and no words, then a page at a time by them (#298).
        for (some in (store.bodyIds() + store.idsWithFiles()).distinct().chunked(PAGE)) {
            // Read and indexed in one, so none of an account signed out of between the two is.
            writing {
                val page = store.bodies(some)
                n += page.values.also(idx::index).size
                f += indexFiles(some, page).size
            }
        }
        idx.builtInFull()
        if (n > 0) log("Search index built again: $n bodies")
        if (f > 0) log("File search built again: $f files")
    }

    /** [bodies], of messages whose sender or subject was put right ([MailStore.saveAddresses]), are found by those now, and so are their files (#601). */
    fun searchedBy(bodies: List<BodyNode>) = writing {
        index?.index(bodies)
        indexFiles(bodies.map { it.id }, bodies.associateBy { it.id })
    }

    /** The files of the messages [ids] indexed, those there are, by the subject and sender its body in [bodies] has: one with no words has none. */
    private fun indexFiles(ids: Collection<String>, bodies: Map<String, BodyNode>): List<FileDoc> =
        store.attachmentsOf(ids).flatMap { (id, files) ->
            val body = bodies[id]
            (body?.threadId ?: files.first().threadId)?.let { fileDocs(MailStore.Content(id, it, body, files)) }.orEmpty()
        }.also { index?.indexFiles(it) }

    companion object {
        /** The files of [c] as search finds them: listed ones with a name. */
        internal fun fileDocs(c: MailStore.Content): List<FileDoc> = c.attachments
            .filter { it.listed == true && !it.name.isNullOrBlank() }
            .map { FileDoc(it.id, c.messageId, c.threadId, it.name!!, c.body?.subject, c.body?.sender) }

        /** How many bodies a page of the search index built again holds: read and indexed with the store's lock held. */
        private const val PAGE = 100

        /** How often whoever waits for a message looks whether it is to stop. */
        private const val LOOK_MILLIS = 50L

        /** The most text kept per body for search and the plain reader. */
        const val MAX_TEXT = 100_000
    }
}
