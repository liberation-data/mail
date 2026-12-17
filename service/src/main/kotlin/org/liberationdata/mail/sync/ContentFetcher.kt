package org.liberationdata.mail.sync

import com.fasterxml.jackson.databind.JsonNode
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.Mime
import org.liberationdata.mail.gmail.MimeAttachment
import org.liberationdata.mail.html.HtmlSafety
import org.liberationdata.mail.search.FileDoc
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.Attachments
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Which attachment files are fetched ahead, before anyone opens them. */
object Preload {
    const val DAYS = 14L
    private const val DAY = 86_400_000L

    /** The earliest message time whose files are fetched ahead. */
    fun since(now: Long): Long = now - DAYS * DAY

    /** A file is fetched ahead when its message is from the last [DAYS] days and it isn't on disk or refused. */
    fun wanted(a: AttachmentNode, now: Long): Boolean =
        a.localPath == null && a.failed != true && a.at != null && a.at >= since(now)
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
 * Bodies and attachments from Gmail, read-only (messages.get format=full and messages.attachments.get, both GETs).
 *
 * In the background ([run]) it takes every message whose body isn't stored, newest first, [batch] at a time with
 * [concurrency] requests at once, so the mail you look at first is ready first and a stopped run carries on where it
 * was; then it fetches ahead the files of the last 14 days ([Preload]). Someone waiting goes first: [bodiesNow] (a
 * thread opened) and [fileNow] (a file opened) take the quota ahead of the background ([GmailClient]'s `urgent`),
 * and a message the background is already fetching is waited for rather than fetched twice.
 */
class ContentFetcher(
    private val gmail: GmailClient,
    private val store: MailStore,
    private val files: ContentFiles,
    private val index: SearchIndex?,
    private val concurrency: Int = 4,
    private val batch: Int = 40,
    private val log: (String) -> Unit = ::println,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    val progress = ContentProgress()
    private val pool: ExecutorService = Executors.newFixedThreadPool(concurrency)
    /** Someone's waiting: their own threads, so they never queue behind a background batch. */
    private val urgentPool: ExecutorService = Executors.newFixedThreadPool(concurrency)
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<MailStore.Content?>>()
    private val fileLocks = ConcurrentHashMap<String, Any>()
    private val wake = Semaphore(0)
    /** The oldest message time of the last background batch. */
    @Volatile private var oldestTaken: Long? = null

    override fun close() {
        pool.shutdownNow()
        urgentPool.shutdownNow()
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

    /** Every body not stored yet, newest first, then the last 14 days' files; then returns. */
    fun runOnce(account: String, stop: () -> Boolean = { false }) {
        try {
            reindexIfEmpty()
            // Newest first: once the bodies reach past the 14 days, those days' files are fetched before the rest.
            var preloaded = false
            while (!stop() && backfill(account) > 0) {
                if (!preloaded && (oldestTaken ?: Long.MAX_VALUE) < Preload.since(clock())) {
                    preload(account, stop)
                    preloaded = true
                }
            }
            if (!stop()) preload(account, stop)
        } finally {
            progress.phase = "idle"
        }
    }

    /** One batch of bodies, newest first. Returns how many messages it took (0: none left). */
    fun backfill(account: String): Int {
        progress.phase = "bodies"
        if (progress.startedAt == null) progress.startedAt = clock()
        val messages = store.unbodied(account, batch * 2).filter { !inFlight.containsKey(it.id) }.take(batch)
        if (messages.isEmpty()) return 0
        oldestTaken = messages.mapNotNull { it.at }.minOrNull()
        val results = fetchAll(messages, urgent = false)
        save(results)
        val n = progress.bodiesThisRun.addAndGet(messages.size.toLong())
        if (n % 1000 < batch) {
            val secs = maxOf(1L, (clock() - (progress.startedAt ?: clock())) / 1000)
            log("Bodies: $n this run (%.1f/s, quota rate %d units/s)".format(n.toDouble() / secs, gmail.limiter.rate.toInt()))
        }
        return messages.size
    }

    /** The bodies of these messages (node ids) now, those not stored yet, ahead of the background. */
    fun bodiesNow(messageIds: Collection<String>) {
        val missing = store.messages(messageIds).filter { it.fetched == true && it.bodyFetched == null }
        if (missing.isEmpty()) return
        progress.onDemand.addAndGet(missing.size.toLong())
        save(fetchAll(missing, urgent = true))
    }

    /** Fetches [messages], each once however many ask; returns each one's content, or null for none to be had. */
    private fun fetchAll(messages: List<MessageNode>, urgent: Boolean): Map<MessageNode, MailStore.Content?> {
        val futures = messages.associateWith { m ->
            val mine = CompletableFuture<MailStore.Content?>()
            val theirs = inFlight.putIfAbsent(m.id, mine)
            if (theirs != null) theirs
            else {
                (if (urgent) urgentPool else pool).submit {
                    try {
                        mine.complete(fetch(m, urgent))
                    } catch (e: Throwable) {
                        mine.completeExceptionally(e)
                    } finally {
                        inFlight.remove(m.id, mine)
                    }
                }
                mine
            }
        }
        return futures.mapValues { (m, f) ->
            try {
                f.get()
            } catch (e: java.util.concurrent.ExecutionException) {
                val cause = e.cause
                // Gmail refusing one message (400) is that message's problem, not the run's.
                if (cause is GmailException && cause.status == 400) {
                    log("Gmail refuses one message's body: skipped")
                    store.markBodyless(listOf(m.id))
                    null
                } else throw cause ?: e
            }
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

    /** One message's body and attachments; null when Gmail no longer has it. */
    internal fun fetch(m: MessageNode, urgent: Boolean): MailStore.Content? {
        val full = gmail.messageFull(m.providerId, urgent) ?: return null
        return content(m, full, urgent)
    }

    /** The store's view of a format=full answer: large body parts fetched, the HTML and small files on disk. */
    internal fun content(m: MessageNode, full: JsonNode, urgent: Boolean): MailStore.Content {
        val walked = Mime.walk(full.path("payload"))
        val texts = mutableListOf<String>().apply { walked.text?.let(::add) }
        val htmls = mutableListOf<String>().apply { walked.html?.let(::add) }
        for (p in walked.pending) {
            val bytes = gmail.attachment(m.providerId, p.attachmentId, urgent) ?: continue
            (if (p.html) htmls else texts) += Mime.decodeText(bytes, p.charset)
        }
        val html = htmls.takeIf { it.isNotEmpty() }?.joinToString("\n")
        val text = texts.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
        val attachments = (if (walked.pending.isEmpty()) walked.attachments else Mime.markInline(walked.attachments, html))
            .map { attachmentNode(m, it) }
        val now = clock()
        val body = if (text == null && html == null) null else BodyNode(
            id = m.id,
            threadId = m.threadId,
            account = m.account,
            at = m.at,
            subject = m.subject,
            sender = listOfNotNull(m.fromName, m.fromEmail).joinToString(" ").ifBlank { null },
            text = (text ?: html?.let(HtmlSafety::text))?.take(MAX_TEXT),
            plain = text != null,
            htmlFile = html?.let { files.saveHtml(m.id, it) },
            fetchedAt = now,
        )
        return MailStore.Content(m.id, m.threadId, body, attachments)
    }

    private fun attachmentNode(m: MessageNode, a: MimeAttachment): AttachmentNode {
        val id = "${m.id}:a:${a.partId}"
        // A small file Gmail sent in the message is kept now: there is nothing more to fetch.
        val path = a.data?.let { files.saveFile(id, it) }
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
        )
    }

    /** Fetches ahead the files of the last 14 days, newest first; [stop] (signing out) ends it between files. */
    fun preload(account: String, stop: () -> Boolean = { false }) {
        progress.phase = "files"
        while (true) {
            val now = clock()
            val wanted = store.filesToPreload(account, Preload.since(now), 20).filter { Preload.wanted(it, now) }
            if (wanted.isEmpty()) return
            for (a in wanted) {
                if (stop()) return
                if (fileOf(a, urgent = false) != null) progress.filesThisRun.incrementAndGet()
            }
        }
    }

    /** An attachment's file, fetched now if it isn't on disk; null when Gmail no longer has it. */
    fun fileNow(attachmentId: String): Pair<AttachmentNode, Path>? {
        val a = store.attachment(attachmentId) ?: return null
        val path = fileOf(a, urgent = true) ?: return null
        return a to path
    }

    private fun fileOf(a: AttachmentNode, urgent: Boolean): Path? = synchronized(fileLocks.computeIfAbsent(a.id) { Any() }) {
        try {
            // Fetched meanwhile by whoever held the lock.
            val current = store.attachment(a.id) ?: return null
            current.localPath?.let(files::file)?.let { return it }
            val m = store.messages(listOf(a.messageId)).firstOrNull() ?: return null
            val bytes = download(m, current, urgent)
            if (bytes == null) {
                store.markFileFailed(a.id)
                return null
            }
            val rel = files.saveFile(a.id, bytes)
            store.setFile(a.id, rel, clock())
            files.file(rel)
        } finally {
            fileLocks.remove(a.id)
        }
    }

    /**
     * The bytes of [a]. Gmail's attachmentIds are not stable between fetches of a message; when the stored one no
     * longer works, the message is read again for a fresh one (by part id).
     */
    private fun download(m: MessageNode, a: AttachmentNode, urgent: Boolean): ByteArray? {
        a.providerAttachmentId?.let { id -> gmail.attachment(m.providerId, id, urgent)?.let { return it } }
        val full = gmail.messageFull(m.providerId, urgent) ?: return null
        val part = Mime.walk(full.path("payload")).attachments.firstOrNull { it.partId == a.partId } ?: return null
        return part.data ?: part.attachmentId?.let { gmail.attachment(m.providerId, it, urgent) }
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
