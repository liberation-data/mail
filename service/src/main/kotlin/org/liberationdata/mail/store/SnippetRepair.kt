package org.liberationdata.mail.store

import org.liberationdata.mail.html.HtmlSafety
import org.liberationdata.mail.html.Snippets
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.search.beside
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files

/**
 * Snippets stored before [Snippets] made them all, which can hold markup (a Gmail snippet of a message whose text was
 * HTML, or an IMAP one from a text/plain part that was really HTML) or a preview's padding as codes (`&zwnj;`, #644),
 * made again: from the message's body when it is kept, else from the stored snippet with its markup taken out. One left with nothing visible is cleared, so the body,
 * when it comes, gives it one ([org.liberationdata.mail.sync.ContentFetcher]). Bodies kept from a text/plain part
 * that was really HTML are kept again as its words (as [org.liberationdata.mail.sync.ContentFetcher] now keeps them),
 * and indexed again for search.
 *
 * Safe to run at every start: once a run has finished, a file in the data directory ([DONE], named for the rules' version) says so and later runs
 * read nothing (only mail stored before #27, or with padding codes before #644, needs it, and finding it reads every message and body). It reads [batch]
 * messages (or bodies) at a time and writes at most [maxBatches] batches of each a run (the rest at the next start);
 * only what changes is written, so its threads are summarised again (and the windows told) only then. It logs only how
 * many it changed.
 */
class SnippetRepair(
    private val store: MailStore,
    private val files: ContentFiles,
    private val index: SearchIndex?,
    private val log: (String) -> Unit,
) {

    private val done = files.root.resolve(DONE)
    private var unfinished = false

    fun run(batch: Int = 200, maxBatches: Int = 50): Int {
        if (Files.exists(done)) return 0
        val changed = snippets(batch, maxBatches) + bodies(batch, maxBatches)
        // Made whole at once (it is empty), so a crash never leaves one that says done; another start's is as good.
        if (!unfinished) runCatching { Files.createFile(done) }.onFailure { if (it !is FileAlreadyExistsException) throw it }
        return changed
    }

    private fun snippets(batch: Int, maxBatches: Int): Int {
        var changed = 0
        var written = 0
        // Their ids read once, then a batch at a time by them (#298).
        for (some in store.snippetIdsWithBracket().chunked(batch)) {
            if (written >= maxBatches) break
            val page = store.messages(some)
            // Markup, or padding left as a code (#644).
            val marked = page.filter { m -> m.snippet?.let { Snippets.hasMarkup(it) || Snippets.hasPaddingCode(it) } == true }
            val bodies = store.bodies(marked.map { it.id })
            val fixed = marked.associate { m -> m.id to snippetOf(m.snippet!!, bodies[m.id]) }.filter { (id, s) -> s != marked.first { it.id == id }.snippet }
            if (fixed.isEmpty()) continue
            store.setSnippets(fixed)
            changed += fixed.size
            written++
        }
        if (written >= maxBatches) unfinished = true
        if (changed > 0) log("Snippets made again without markup: $changed")
        return changed
    }

    private fun bodies(batch: Int, maxBatches: Int): Int {
        var changed = 0
        var written = 0
        for (some in store.plainBodyIdsStartingWithBracket().chunked(batch)) {
            if (written >= maxBatches) break
            val page = store.bodies(some).values
            val fixed = page.filter { b -> b.text?.let(Snippets::isHtml) == true }.map { b -> b.copy(text = HtmlSafety.text(b.text!!), plain = false) }
            if (fixed.isEmpty()) continue
            // After an erase of the search index going on, not with the store's lock held waiting for it.
            index.beside(store) { store.alone {
                // Not one deleted, or signed out of, since it was read; and with the sender and subject it has now, as they may have been put right (#601).
                val still = store.bodies(fixed.map { it.id }).let { kept -> fixed.mapNotNull { b -> kept[b.id]?.copy(text = b.text, plain = b.plain) } }
                // Searched as words first: kept as words, a body isn't looked at again.
                index?.index(still)
                store.saveBodies(still)
            } }
            changed += fixed.size
            written++
        }
        if (written >= maxBatches) unfinished = true
        if (changed > 0) log("Bodies kept as markup made text again: $changed")
        return changed
    }

    private fun snippetOf(stored: String, body: BodyNode?): String? {
        // A body's text is its text/plain part's, or (with no HTML kept) the words of the HTML it had.
        val fromBody = body?.let { b -> Snippets.ofBody(b.text.takeIf { b.plain == true || b.htmlFile == null }, b.htmlFile?.let(files::html)) }
        return fromBody ?: Snippets.ofProvider(stored, escaped = false)
    }

    companion object {
        /** The file, in the data directory, saying a run with these [Snippets.RULES] has finished: new rules run it again. */
        const val DONE = "snippets-repaired-${Snippets.RULES}"
    }
}
