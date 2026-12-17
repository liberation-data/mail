package org.liberationdata.mail.search

import org.liberationdata.mail.store.MailStore

/**
 * Search by Drivine's own full-text index on the Body nodes (`MAIL_SEARCH=drivine`): `loadMatching`, BM25, scores
 * in [0, 1]. The same words as [SearchIndex] (all of them, the last as a prefix), and the passage is the sentence
 * holding the most of them.
 */
class DrivineSearch(private val store: MailStore) : Search {
    override fun search(query: String, limit: Int): List<SearchHit> {
        val words = queryWords(query)
        if (words.isEmpty()) return emptyList()
        val text = words.mapIndexed { i, w -> if (i == words.lastIndex) "$w*" else w }.joinToString(" ")
        return store.matching(text, limit).map { (b, score) ->
            SearchHit(b.id, b.threadId, score, passage(b.text, words))
        }
    }

    companion object {
        /** The sentence of [text] with the most of [words] in it (a word's start counts), trimmed to about 200 characters. */
        fun passage(text: String?, words: List<String>): String? {
            if (text.isNullOrBlank()) return null
            val lower = words.map { it.lowercase() }
            val sentences = text.split(Regex("""(?<=[.!?])\s+|\n+""")).map { it.trim() }.filter { it.length > 3 }
            val best = sentences.maxByOrNull { s -> val l = s.lowercase(); lower.count { it in l } } ?: return null
            return if (best.length <= 200) best else best.take(199) + "…"
        }
    }
}
