package org.liberationdata.mail.sync

import com.fasterxml.jackson.databind.JsonNode
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.Mime
import org.liberationdata.mail.gmail.MessageContent
import org.liberationdata.mail.gmail.MimeAttachment
import org.liberationdata.mail.html.HtmlSafety
import org.liberationdata.mail.html.Snippets
import org.liberationdata.mail.search.FileDoc
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.Attachments
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.Thumbnailer
import org.liberationdata.mail.store.Thumbs
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
 * Where a message's body and files come from: Gmail's API ([GmailContent]) or an IMAP server
 * ([org.liberationdata.mail.imap.ImapContent]). [ContentFetcher] stores what either gives the same way.
 */
interface ContentSource {
    /**
     * [m]'s body and files from its MIME tree, as [Mime.walk] gives Gmail's (with no [MessageContent.pending] left:
     * every text part read), inline pictures marked. A file may come without its data, to fetch by [download]. Null
     * when the provider no longer has the message; a [ContentRefusedException] when it won't give this one. [urgent]:
     * whether someone is waiting for it, asked as it goes, since they may come to while it waits its turn.
     */
    fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent?

    /** The bytes of [a], a file on [m]; null when the provider no longer has it. */
    fun download(m: MessageNode, a: AttachmentNode, urgent: () -> Boolean): ByteArray?

    /** A word on the pace for the log, if the source has one. */
    fun pace(): String? = null
}

/** The provider won't give this one message's content (Gmail's 400): skipped, never asked for again. */
class ContentRefusedException(message: String) : RuntimeException(message)

/** Bodies and files from Gmail (messages.get format=full and messages.attachments.get, both GETs). */
class GmailContent(private val gmail: GmailClient) : ContentSource {
    override fun fetch(m: MessageNode, urgent: () -> Boolean): MessageContent? {
        val full = gmail.messageFull(m.providerId, urgent) ?: return null
        return content(m, full, urgent)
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
}

/**
 * Bodies and attachments from the account's provider ([ContentSource]: Gmail or IMAP), read-only.
 *
 * In the background ([run]) it takes every message whose body isn't stored, newest first, [batch] at a time with
 * [concurrency] requests at once, so the mail you look at first is ready first and a stopped run carries on where it
 * was; then it fetches ahead the files [download] asks for ([Preload]: the last three months by default), each with
 * its thumbnail ([Thumbs]). Someone waiting goes first: [bodiesNow] (a thread opened) and [fileNow] (a file opened) go
 * ahead of the background (on Gmail, [GmailClient]'s `urgent`). A message the background has taken is fetched once all
 * the same: opened while it waits in the batch it goes at once instead, and opened while it is being fetched, that fetch
 * becomes urgent ([InFlight]). A file fetched because it was opened gets its thumbnail just after, on a
 * thread of its own, so the person waiting for it isn't kept.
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
    /** The oldest message time of the last background batch. */
    @Volatile private var oldestTaken: Long? = null

    override fun close() {
        pool.shutdownNow()
        urgentPool.shutdownNow()
        thumbPool.shutdownNow()
        // Those no thread had begun never will be: whoever waits for one is told. One begun ends by itself, and is stored
        // if it got its message: its files may be on the disk by now.
        inFlight.values.forEach { if (it.begun.compareAndSet(false, true)) it.content.completeExceptionally(SyncStoppedException()) }
    }

    /** Wakes the background loop now (new mail came in) rather than at its next look. */
    fun wake() = wake.release()

    /** The background loop: forever, unless [stop] says so. */
    fun run(account: () -> String?, stop: () -> Boolean = { false }, idleSeconds: Long = 60) {
        while (!stop()) {
            val acct = account()
            try {
                if (acct != null) runOnce(acct, stop)
                progress.lastError = null
            } catch (e: Exception) {
                progress.lastError = "${e.javaClass.simpleName}: ${e.message}"
                log("Content fetch stopped: ${progress.lastError}; trying again in a minute")
            } finally {
                progress.phase = "idle"
            }
            wake.tryAcquire(idleSeconds, TimeUnit.SECONDS)
            wake.drainPermits()
        }
    }

    /** Every body not stored yet, newest first, then the files [download] asks for; then returns. */
    fun runOnce(account: String, stop: () -> Boolean = { false }) {
        try {
            reindexIfEmpty()
            // Newest first: once the bodies reach past the recent months, those months' files are fetched before the rest
            // (with All too, so choosing more doesn't keep the recent files waiting for every body).
            var preloaded = false
            while (!stop() && backfill(account, stop) > 0) {
                val recent = Preload.since(clock(), download())?.let { Preload.since(clock(), Download.RECENT) }
                if (!preloaded && recent != null && (oldestTaken ?: Long.MAX_VALUE) < recent) {
                    preload(account, stop)
                    preloaded = true
                }
            }
            if (!stop()) preload(account, stop)
        } catch (_: SyncStoppedException) {
            // Signing out: nothing went wrong.
        } finally {
            progress.phase = "idle"
        }
    }

    /**
     * One batch of bodies, newest first. Returns how many messages it took (0: none left). [stop] ends it between
     * messages, those fetched stored, with a [SyncStoppedException]: a batch takes half a minute at Gmail's pace, and signing out waits for it.
     */
    fun backfill(account: String, stop: () -> Boolean = { false }): Int {
        progress.phase = "bodies"
        if (progress.startedAt == null) progress.startedAt = clock()
        val messages = store.unbodied(account, batch * 2).filter { !inFlight.containsKey(it.id) }.take(batch)
        if (messages.isEmpty()) return 0
        oldestTaken = messages.mapNotNull { it.at }.minOrNull()
        fetchAndSave(messages, urgent = false, stop)
        val n = progress.bodiesThisRun.addAndGet(messages.size.toLong())
        if (n % 1000 < batch) {
            val secs = maxOf(1L, (clock() - (progress.startedAt ?: clock())) / 1000)
            log("Bodies: $n this run (%.1f/s${source.pace()?.let { ", $it" } ?: ""})".format(n.toDouble() / secs))
        }
        return messages.size
    }

    /** The bodies of these messages (node ids) now, those not stored yet, ahead of the background. */
    fun bodiesNow(messageIds: Collection<String>) {
        val missing = store.messages(messageIds).filter { it.fetched == true && it.bodyFetched == null }
        if (missing.isEmpty()) return
        progress.onDemand.addAndGet(missing.size.toLong())
        fetchAndSave(missing, urgent = true)
    }

    private fun fetchAndSave(messages: List<MessageNode>, urgent: Boolean, stop: () -> Boolean = { false }) {
        val begun = mutableListOf<InFlight>()
        try {
            val results = fetchAll(messages, urgent, stop, begun)
            save(results)
            if (!urgent && results.size < messages.size) throw SyncStoppedException()
        } finally {
            begun.forEach(InFlight::saved)
        }
    }

    /**
     * Fetches [messages], each once however many ask; returns each one's content, or null for none to be had. Those it is the first to ask for are added to [begun].
     * A background batch ended by signing out gives those it had got, the rest left out: their HTML and files are on the
     * disk already, and only what is stored is removed with the account.
     */
    private fun fetchAll(messages: List<MessageNode>, urgent: Boolean, stop: () -> Boolean, begun: MutableList<InFlight>): Map<MessageNode, MailStore.Content?> {
        val futures = messages.associateWith { m ->
            val mine = InFlight(m.id, stop)
            val theirs = inFlight.putIfAbsent(m.id, mine)
            if (theirs == null) begun += mine
            val it = theirs ?: mine
            if (urgent) it.wanted = true
            // Theirs and not begun: it goes on the urgent threads too, and whichever comes to it first fetches it.
            if (theirs == null || (urgent && !it.begun.get())) (if (urgent) urgentPool else pool).submit { it.fetch(m) }
            it.content
        }
        val results = LinkedHashMap<MessageNode, MailStore.Content?>()
        for ((m, f) in futures) {
            results[m] = try {
                f.get()
            } catch (e: java.util.concurrent.ExecutionException) {
                val cause = e.cause
                // The provider refusing one message (Gmail's 400) is that message's problem, not the run's.
                if ((cause is GmailException && cause.status == 400) || cause is ContentRefusedException) {
                    log("The mail server refuses one message's body: skipped")
                    store.markBodyless(listOf(m.id))
                    null
                } else if (cause is SyncStoppedException && !urgent) continue
                else throw cause ?: e
            }
        }
        return results
    }

    /**
     * A message being fetched, waiting in a batch to be, or fetched and not stored yet (a batch is stored once all of it
     * is in), so opening it then fetches it no second time; [wanted] once someone waits for it.
     */
    private inner class InFlight(private val id: String, private val stop: () -> Boolean) {
        val content = CompletableFuture<MailStore.Content?>()
        val begun = AtomicBoolean()
        @Volatile var wanted = false

        /** Fetches [m], unless that has begun. */
        fun fetch(m: MessageNode) {
            if (!begun.compareAndSet(false, true)) return
            try {
                if (!wanted && stop()) throw SyncStoppedException()
                // Gone, or failed (below): nothing to keep for whoever asks next.
                content.complete(fetch(m) { wanted }.also { if (it == null) inFlight.remove(id, this) })
            } catch (e: Throwable) {
                inFlight.remove(id, this)
                // Closed, whatever the interrupt made of it is the stop.
                content.completeExceptionally(if (pool.isShutdown) SyncStoppedException() else e)
            }
        }

        /** Its batch is stored, or won't be: forgotten, once it is in. */
        fun saved() {
            content.whenComplete { _, _ -> inFlight.remove(id, this) }
        }
    }

    private fun save(results: Map<MessageNode, MailStore.Content?>) {
        val got = results.values.filterNotNull()
        store.saveContent(got)
        // Gone since: nothing to fetch, ever.
        store.markBodyless(results.filterValues { it == null }.keys.map { it.id }.filter { id -> got.none { it.messageId == id } })
        index?.index(got.mapNotNull { it.body })
        index?.indexFiles(got.flatMap(::fileDocs))
    }

    /** One message's body and attachments; null when the provider no longer has it. */
    internal fun fetch(m: MessageNode, urgent: () -> Boolean): MailStore.Content? = source.fetch(m, urgent)?.let { content(m, it) }

    /** The store's view of a walked message: the HTML and the files that came with it on disk. */
    internal fun content(m: MessageNode, walked: MessageContent): MailStore.Content {
        val html = walked.html
        val text = walked.text
        val attachments = walked.attachments.map { attachmentNode(m, it) }
        val now = clock()
        // A text/plain part that is really HTML is kept, searched and read as its words, not its markup (#27).
        val textIsHtml = text != null && Snippets.isHtml(text)
        val body = if (text == null && html == null) null else BodyNode(
            id = m.id,
            threadId = m.threadId,
            account = m.account,
            at = m.at,
            subject = m.subject,
            sender = listOfNotNull(m.fromName, m.fromEmail).joinToString(" ").ifBlank { null },
            text = (if (textIsHtml) HtmlSafety.text(text!!) else text ?: html?.let(HtmlSafety::text))?.take(MAX_TEXT),
            plain = text != null && !textIsHtml,
            htmlFile = html?.let { files.saveHtml(m.id, it) },
            fetchedAt = now,
        )
        // A message listed without a snippet (IMAP gives none, Gmail's may have been all markup) gets one from its body.
        val snippet = if (m.snippet == null && body != null) Snippets.ofBody(text, html) else null
        return MailStore.Content(m.id, m.threadId, body, attachments, snippet)
    }

    private fun attachmentNode(m: MessageNode, a: MimeAttachment): AttachmentNode {
        val id = "${m.id}:a:${a.partId}"
        // A file that came in the message (a small one, from Gmail) is kept now, whatever Download says: it is here
        // already, and there is nothing more to fetch. Its thumbnail is made now too.
        val path = a.data?.let { files.saveFile(id, it) }
        val (thumb, noThumb) = if (path != null) thumbs.forNew(id, a.mimeType, a.name, files.file(path)) else null to null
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
     * between files, and so does a disk with less than [Preload.FREE_FLOOR_BYTES] free.
     */
    fun preload(account: String, stop: () -> Boolean = { false }) {
        progress.phase = "files"
        var lowSaid = false
        while (true) {
            val now = clock()
            val choice = download()
            val since = Preload.since(now, choice) ?: return
            val wanted = store.filesToPreload(account, since, 20).filter { Preload.wanted(it, now, choice) }
            if (wanted.isEmpty()) return
            for (a in wanted) {
                if (stop()) return
                if (freeSpace() < Preload.FREE_FLOOR_BYTES) {
                    if (!lowSaid) log("Files aren't fetched ahead: the disk has under ${Preload.FREE_FLOOR_BYTES shr 30} GB free. Each is fetched when opened.")
                    lowSaid = true
                    return
                }
                if (fileOf(a, urgent = false) != null) progress.filesThisRun.incrementAndGet()
            }
        }
    }

    /** An attachment's file, fetched now if it isn't on disk; null when Gmail no longer has it. */
    fun fileNow(attachmentId: String): Pair<AttachmentNode, Path>? {
        val a = store.attachment(attachmentId) ?: return null
        filesWanted += a.id
        val path = try {
            fileOf(a, urgent = true)
        } finally {
            filesWanted -= a.id
        } ?: return null
        return a to path
    }

    private fun fileOf(a: AttachmentNode, urgent: Boolean): Path? = synchronized(fileLocks.computeIfAbsent(a.id) { Any() }) {
        try {
            // Fetched meanwhile by whoever held the lock.
            val current = store.attachment(a.id) ?: return null
            current.localPath?.let(files::file)?.let { return it }
            val m = store.messages(listOf(a.messageId)).firstOrNull() ?: return null
            val bytes = source.download(m, current) { urgent || a.id in filesWanted }
            if (bytes == null) {
                store.markFileFailed(a.id)
                return null
            }
            val rel = files.saveFile(a.id, bytes)
            store.setFile(a.id, rel, clock())
            val path = files.file(rel)
            if (path != null && current.thumbPath == null && current.noThumb == null && Thumbnailer.drawable(current.mimeType, current.name)) {
                // Background: the thumbnail now, as this one fetch's work. Opened: just after, so the file isn't held up.
                if (urgent) runCatching { thumbPool.submit { runCatching { thumbs.make(current, path) } } } else thumbs.make(current, path)
            }
            path
        } finally {
            fileLocks.remove(a.id)
        }
    }

    /** The search index is built again from the Body nodes when it is new (deleted, or from before it existed). */
    private fun reindexIfEmpty() {
        val idx = index ?: return
        if (idx.fileCount() == 0L) reindexFiles(idx)
        if (idx.count() > 0) return
        var after: String? = null
        var n = 0
        while (true) {
            val page = store.bodiesAfter(after, 500)
            if (page.isEmpty()) break
            idx.index(page)
            n += page.size
            after = page.last().id
        }
        if (n > 0) log("Search index built again: $n bodies")
    }

    /** Files are indexed from the bodies kept (a file's message gives its subject and sender), a page at a time. */
    private fun reindexFiles(idx: SearchIndex) {
        var after: String? = null
        var n = 0
        while (true) {
            val page = store.bodiesAfter(after, 500)
            if (page.isEmpty()) break
            val files = store.attachmentsOf(page.map { it.id })
            val docs = page.flatMap { b -> fileDocs(MailStore.Content(b.id, b.threadId, b, files[b.id].orEmpty())) }
            idx.indexFiles(docs)
            n += docs.size
            after = page.last().id
        }
        if (n > 0) log("File search built again: $n files")
    }

    companion object {
        /** The files of [c] as search finds them: listed ones with a name. */
        internal fun fileDocs(c: MailStore.Content): List<FileDoc> = c.attachments
            .filter { it.listed == true && !it.name.isNullOrBlank() }
            .map { FileDoc(it.id, c.messageId, c.threadId, it.name!!, c.body?.subject, c.body?.sender) }

        /** The most text kept per body for search and the plain reader. */
        const val MAX_TEXT = 100_000
    }
}
