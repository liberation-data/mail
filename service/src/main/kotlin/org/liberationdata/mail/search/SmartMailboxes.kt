package org.liberationdata.mail.search

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.liberationdata.mail.store.RevisedFile
import java.io.UncheckedIOException
import java.nio.file.Path

/**
 * A search kept as a mailbox (#7): its [name] in the sidebar and its [words] as typed, which the app reads afresh each
 * time it is opened, so "this year" moves on. [trash]: it lists conversations in the Trash too.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class SmartMailbox(val id: String, val name: String, val words: String, val trash: Boolean = false)

/** The [mailboxes] in the sidebar's order, as of [rev], one more with each change. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class SmartMailboxList(val rev: Long = 0, val mailboxes: List<SmartMailbox> = emptyList())

/** The smart mailboxes, in a [file] of their own ([RevisedFile]). */
class SmartMailboxes(file: Path?) {
    private val kept = RevisedFile(file, SmartMailboxList::class.java, SmartMailboxList()) { it.rev }

    fun get(): SmartMailboxList = kept.get()

    /**
     * Keeps [mailboxes] in place of those of [rev]; null, and nothing is kept, where another window has changed them since.
     *
     * @throws IllegalArgumentException one has no id, name or words, or too much of any, or there are too many
     * @throws UncheckedIOException they couldn't be written, and those before are kept
     */
    fun put(rev: Long, mailboxes: List<SmartMailbox>): SmartMailboxList? {
        require(mailboxes.size <= MOST) { "No more than $MOST smart mailboxes." }
        val all = mailboxes.map { it.copy(name = it.name.trim(), words = it.words.trim()) }
        for (m in all) {
            require(m.id.length in 1..LONGEST_ID) { "A smart mailbox needs an id." }
            require(m.name.length in 1..LONGEST_NAME) { "A smart mailbox needs a name, of $LONGEST_NAME characters at most." }
            require(m.words.length in 1..LONGEST_WORDS) { "A smart mailbox needs words, of $LONGEST_WORDS characters at most." }
        }
        require(all.distinctBy { it.id }.size == all.size) { "Two smart mailboxes have one id." }
        return kept.put(rev, SmartMailboxList(rev + 1, all))
    }

    companion object {
        /** The file's name, beside the store. */
        const val FILE = "smart-mailboxes.json"
        const val MOST = 100
        const val LONGEST_ID = 64
        const val LONGEST_NAME = 100
        const val LONGEST_WORDS = 500
    }
}
