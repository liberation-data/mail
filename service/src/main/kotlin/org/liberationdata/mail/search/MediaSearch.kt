package org.liberationdata.mail.search

import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.FileKind
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.ThreadNode
import java.util.Locale

/*
 * Media's own kind and search, in the service: the grid asks for a page of the files that match, rather than loading
 * all of Media to find them itself. Matching is as the app's made-up mail does it (others.tsx `filesMatching`): every
 * word typed, case aside, somewhere in the file's name, its thread's subject or its sender (name or address). The
 * vision model's captions (#13) join these once it writes them.
 */

/** Media's kinds of file, as the grid offers them: photos, documents (not only PDFs), and every other file. */
enum class MediaKind(val id: String) {
    ALL("all"), PHOTO("photo"), DOCUMENT("document"), FILE("file");

    companion object {
        fun of(id: String): MediaKind? = entries.firstOrNull { it.id == id }

        /** Documents by their name's ending: PDFs, and office, text and spreadsheet files (the app's `DOCUMENT`). */
        private val DOCUMENT_NAME = Regex("""\.(pdf|docx?|xlsx?|pptx?|od[tsp]|rtf|txt|csv|pages|numbers|key|md)$""", RegexOption.IGNORE_CASE)

        /** A file's kind in Media: a photo as [FileKind] decides, a PDF or a document by name, or any other file. */
        fun ofFile(mimeType: String?, name: String?): MediaKind = when (FileKind.of(mimeType, name)) {
            FileKind.PHOTO -> PHOTO
            FileKind.PDF -> DOCUMENT
            else -> if (DOCUMENT_NAME.containsMatchIn(name?.ifEmpty { null } ?: "Attachment")) DOCUMENT else FILE
        }
    }
}

/** Where a page of Media ends: its last file's message time and id. The next page starts after it. */
data class MediaCursor(val at: Long, val id: String) {
    override fun toString() = "$at:$id"

    companion object {
        /** A cursor as [toString] gives it; null when it isn't one. */
        fun parse(s: String): MediaCursor? {
            val at = s.substringBefore(':', "").toLongOrNull() ?: return null
            val id = s.substringAfter(':', "").ifEmpty { return null }
            return MediaCursor(at, id)
        }
    }
}

class MediaSearch(private val store: MailStore, private val batch: Int = 500, private val scan: Int = 10_000) {
    /** A file found, with its thread (for the app to open). */
    data class Found(val file: AttachmentNode, val thread: ThreadNode)

    /** A page of files found, newest first; [next] is where the next page starts, null when there are no more. */
    data class Page(val files: List<Found>, val next: MediaCursor?)

    /**
     * The newest [limit] files of [accounts] of [kind] that hold every word of [query], after [after] when given. The
     * listed files are read newest first a batch at a time until a page is found or none are left: those of threads
     * outside Media (the Trash, Spam) and of messages in the Trash or Spam are passed, as the grid never shows them.
     * At most [scan] files are read for one page, so a rare word doesn't read a whole mailbox in one request: the page
     * then holds fewer (perhaps none), and [Page.next] is where reading goes on.
     */
    fun find(accounts: Set<String>, kind: MediaKind, query: String, limit: Int, after: MediaCursor? = null): Page {
        val words = words(query)
        val found = mutableListOf<Found>()
        var cursor = after?.let { it.at to it.id }
        var read = 0
        while (true) {
            if (read >= scan) return Page(found, cursor?.let { (at, id) -> MediaCursor(at, id) })
            val asked = minOf(batch, scan - read)
            val files = store.listedFiles(accounts, cursor, asked)
            read += files.size
            if (files.isEmpty()) return Page(found, null)
            val kinds = files.filter { kind == MediaKind.ALL || MediaKind.ofFile(it.mimeType, it.name) == kind }
            val ofKind = kinds.mapTo(HashSet()) { it.id }
            val messages = store.messages(kinds.map { it.messageId }.distinct()).associateBy { it.id }
            val threads = store.threadsById(kinds.mapNotNull { it.threadId }.distinct()).associateBy { it.id }
            val people = if (words.isEmpty()) emptyMap() else store.people(messages.values.mapNotNull { it.fromEmail }.toSet())
            for (a in files) {
                cursor = (a.at ?: 0L) to a.id
                if (a.id !in ofKind) continue
                val m = messages[a.messageId] ?: continue
                val t = a.threadId?.let(threads::get) ?: continue
                if (t.mailbox == null || t.mailbox == "trash" || t.mailbox == "spam") continue
                if (m.labelIds.orEmpty().any { it == Gmail.TRASH || it == Gmail.SPAM }) continue
                if (words.isNotEmpty()) {
                    val sender = listOfNotNull(m.fromName ?: m.fromEmail?.let { people[it]?.name }, m.fromEmail)
                    val text = (listOf(a.name ?: "Attachment", t.subject ?: "(no subject)") + sender).joinToString(" ").lowercase(Locale.ROOT)
                    if (!words.all { it in text }) continue
                }
                found += Found(a, t)
                if (found.size == limit) return Page(found, MediaCursor(a.at ?: 0L, a.id))
            }
            if (files.size < asked) return Page(found, null)
        }
    }

    companion object {
        /** The words of a Media search: split at any space (no-break and ideographic too, as the app's `\s`), case aside. */
        fun words(query: String): List<String> = query.lowercase(Locale.ROOT).split(Regex("""(?U)\s+""")).filter { it.isNotEmpty() }.take(MAX_WORDS)

        /** How many words of a search count: the first 12, as the app's `MEDIA_WORDS` (others.tsx), so both agree. */
        const val MAX_WORDS = 12
    }
}
