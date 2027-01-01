package org.liberationdata.mail.store

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.liberationdata.mail.gmail.Addresses
import java.io.UncheckedIOException
import java.nio.file.Path
import java.text.Normalizer

/**
 * Mail the person keeps in the Inbox though it is filed for Quiet (#428): that [from] an address, or from anyone at a
 * domain and those under it ("@example.org"), with every word of [subject] in its subject (blank: any). Made at [madeAt].
 * [gmail]: Gmail is changed too ([org.liberationdata.mail.sync.QuietAtGmail]); false for one made when rules were Mail's alone, until it is saved again.
 * [suggestedBy]: the model that suggested it from the person's words, by the name it is shown under, or null: made by hand.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class QuietRule(val id: String, val from: String, val subject: String = "", val madeAt: Long = 0, val gmail: Boolean = false, val suggestedBy: String? = null) {
    private val sender = from.lowercase()
    private val words = wordsOf(subject)

    /** Whether it keeps mail from [email] about [about] in the Inbox. A word of its own is the start of one there: "receipt" of "Receipts". */
    fun keeps(email: String?, about: String?): Boolean {
        val e = email?.lowercase() ?: return false
        if (if (sender.startsWith("@")) !(e.endsWith(sender) || e.endsWith("." + sender.drop(1))) else e != sender) return false
        if (words.isEmpty()) return true
        val there = wordsOf(about.orEmpty())
        return words.all { w -> there.any { it.startsWith(w) } }
    }

    internal companion object {
        private val MARKS = Regex("\\p{M}+")
        private val BETWEEN = Regex("[^\\p{L}\\p{N}]+")

        /** The words of [text], without case or accents. */
        fun wordsOf(text: String): List<String> = Normalizer.normalize(text, Normalizer.Form.NFKD).replace(MARKS, "").lowercase().split(BETWEEN).filter { it.isNotEmpty() }
    }
}

/** The one of these rules that has mail from [email] about [subject] moved in Gmail too, or null. */
fun List<QuietRule>.atGmail(email: String?, subject: String?): QuietRule? = firstOrNull { it.gmail && it.keeps(email, subject) }

/** The [rules] in the order made, as of [rev], one more with each change. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class QuietRuleList(val rev: Long = 0, val rules: List<QuietRule> = emptyList())

/** What Quiet does with a message with [labels] from [email] about [subject]: the reason it is in Quiet, or the rule that keeps it out, or neither. */
data class Quiet(val reason: String?, val keptBy: QuietRule? = null) {
    companion object {
        fun of(labels: Set<String>, email: String?, subject: String?, rules: List<QuietRule>): Quiet {
            val reason = quietOf(labels) ?: return Quiet(null)
            return rules.firstOrNull { it.keeps(email, subject) }?.let { Quiet(null, it) } ?: Quiet(reason)
        }
    }
}

/** The rules over Quiet, in a [file] of their own ([RevisedFile]). The store sorts by them ([MailStore.applyQuietRules]). */
class QuietRules(file: Path?) {
    private val kept = RevisedFile(file, QuietRuleList::class.java, QuietRuleList()) { it.rev }

    fun get(): QuietRuleList = kept.get()

    /**
     * Keeps [rules] in place of those of [rev]; null, and nothing is kept, where another window has changed them since.
     *
     * @throws IllegalArgumentException one has no id or nobody it is from, or too much of any, or there are too many
     * @throws UncheckedIOException they couldn't be written, and those before are kept
     */
    fun put(rev: Long, rules: List<QuietRule>): QuietRuleList? {
        require(rules.size <= MOST) { "No more than $MOST rules." }
        val all = rules.map { it.copy(from = it.from.trim().lowercase(), subject = it.subject.trim()) }
        for (r in all) {
            require(r.id.length in 1..LONGEST_ID) { "A rule needs an id." }
            // Anyone at a domain is read as an address there. A sender's as written ([Addresses.written]): one with a mark that doesn't show is kept too (#776).
            require(Addresses.written(if (r.from.startsWith("@")) "a${r.from}" else r.from)) { "“${r.from.take(80)}” isn’t an email address, or a domain such as @example.org." }
            require(r.subject.length <= LONGEST_SUBJECT) { "A rule’s subject words have $LONGEST_SUBJECT characters at most." }
            require((r.suggestedBy?.length ?: 0) <= LONGEST_MODEL) { "A model’s name has $LONGEST_MODEL characters at most." }
            // Only marks would be no word, and so keep all of it.
            require(r.subject.isEmpty() || QuietRule.wordsOf(r.subject).isNotEmpty()) { "“${r.subject}” has no word to look for in a subject." }
        }
        require(all.distinctBy { it.id }.size == all.size) { "Two rules have one id." }
        return kept.put(rev, QuietRuleList(rev + 1, all))
    }

    companion object {
        /** The file's name, beside the store. */
        const val FILE = "quiet-rules.json"
        const val MOST = 500
        const val LONGEST_ID = 64
        const val LONGEST_SUBJECT = 200
        const val LONGEST_MODEL = 200
    }
}
