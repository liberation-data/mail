package org.liberationdata.mail.store

import org.liberationdata.mail.html.Snippets

/**
 * Snippets stored before [Snippets] made them all, which can hold markup (a Gmail snippet of a message whose text was
 * HTML, or an IMAP one from a text/plain part that was really HTML), made again: from the message's body when it is
 * kept, else from the stored snippet with its markup taken out. One left with nothing visible is cleared, so the body,
 * when it comes, gives it one ([org.liberationdata.mail.sync.ContentFetcher]).
 *
 * Safe to run at every start: once done it changes nothing. It reads [batch] messages at a time, at most [maxBatches]
 * batches a run (the rest at the next start), and logs only how many it changed.
 */
class SnippetRepair(private val store: MailStore, private val files: ContentFiles, private val log: (String) -> Unit) {

    fun run(batch: Int = 200, maxBatches: Int = 50): Int {
        var after: String? = null
        var changed = 0
        repeat(maxBatches) {
            val page = store.snippetsWithBracket(after, batch)
            if (page.isEmpty()) return done(changed)
            after = page.last().id
            val marked = page.filter { m -> m.snippet?.let(Snippets::hasMarkup) == true }
            val bodies = store.bodies(marked.map { it.id })
            val fixed = marked.associate { m -> m.id to snippetOf(m.snippet!!, bodies[m.id]) }
            store.setSnippets(fixed)
            changed += fixed.size
        }
        return done(changed)
    }

    private fun done(n: Int): Int {
        if (n > 0) log("Snippets made again without markup: $n")
        return n
    }

    private fun snippetOf(stored: String, body: BodyNode?): String? {
        val fromBody = body?.let { b -> Snippets.ofBody(b.text.takeIf { b.plain == true }, b.htmlFile?.let(files::html)) }
        return fromBody ?: Snippets.ofProvider(stored, escaped = false)
    }
}
