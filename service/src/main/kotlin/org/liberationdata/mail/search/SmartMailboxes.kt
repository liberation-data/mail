package org.liberationdata.mail.search

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.KotlinFeature
import com.fasterxml.jackson.module.kotlin.jsonMapper
import com.fasterxml.jackson.module.kotlin.kotlinModule
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.accounts.writeOwnerOnly
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * A search kept as a mailbox (#7): its [name] in the sidebar and its [words] as typed, which the app reads afresh each
 * time it is opened, so "this year" moves on. [trash]: it lists conversations in the Trash too.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class SmartMailbox(val id: String, val name: String, val words: String, val trash: Boolean = false)

/** The [mailboxes] in the sidebar's order, as of [rev], one more with each change. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class SmartMailboxList(val rev: Long = 0, val mailboxes: List<SmartMailbox> = emptyList())

/**
 * The smart mailboxes, in a [file] of their own (null: in memory only, as in tests): an older Mail, which doesn't know
 * them, would leave them out of the settings' as it writes that.
 */
class SmartMailboxes(private val file: Path?) {
    /** Strict: by default a null in the list would be taken for a mailbox. */
    private val json = jsonMapper { addModule(kotlinModule { enable(KotlinFeature.StrictNullChecks) }) }
    private var cached: SmartMailboxList? = null

    @Synchronized
    fun get(): SmartMailboxList = cached ?: read().also { cached = it }

    /**
     * Someone made these: a damaged file is kept beside the new one, not written over. One the disk doesn't give, or
     * that can't be put aside, is no empty list: that is thrown, and it is read again when next asked for.
     */
    private fun read(): SmartMailboxList = onDisk {
        val file = file?.takeIf { Files.exists(it) } ?: return@onDisk SmartMailboxList()
        val bytes = Files.readAllBytes(file)
        runCatching { json.readValue<SmartMailboxList>(bytes) }.getOrElse {
            Files.move(file, file.resolveSibling("${file.fileName}.damaged"), StandardCopyOption.REPLACE_EXISTING)
            SmartMailboxList()
        }
    }

    /** What the disk fails at, told apart from a window that went away (an [IOException] too, which the API doesn't answer). */
    private fun <T> onDisk(work: () -> T): T = try {
        work()
    } catch (e: IOException) {
        throw UncheckedIOException(e)
    }

    /**
     * Keeps [mailboxes] in place of those of [rev]; null, and nothing is kept, where another window has changed them since.
     *
     * @throws IllegalArgumentException one has no id, name or words, or too much of any, or there are too many
     * @throws UncheckedIOException they couldn't be written, and those before are kept
     */
    @Synchronized
    fun put(rev: Long, mailboxes: List<SmartMailbox>): SmartMailboxList? {
        require(mailboxes.size <= MOST) { "No more than $MOST smart mailboxes." }
        val kept = mailboxes.map { it.copy(name = it.name.trim(), words = it.words.trim()) }
        for (m in kept) {
            require(m.id.length in 1..LONGEST_ID) { "A smart mailbox needs an id." }
            require(m.name.length in 1..LONGEST_NAME) { "A smart mailbox needs a name, of $LONGEST_NAME characters at most." }
            require(m.words.length in 1..LONGEST_WORDS) { "A smart mailbox needs words, of $LONGEST_WORDS characters at most." }
        }
        require(kept.distinctBy { it.id }.size == kept.size) { "Two smart mailboxes have one id." }
        val now = get()
        if (rev != now.rev) return null
        val next = SmartMailboxList(rev + 1, kept)
        if (file != null) onDisk { writeOwnerOnly(file, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(next)) }
        cached = next
        return next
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
