package org.liberationdata.mail.summaries

import org.liberationdata.mail.accounts.Preferences
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.ModelsException
import org.liberationdata.mail.models.ModelsStatus
import org.liberationdata.mail.models.ModelWork
import org.liberationdata.mail.models.Role
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.SummaryNode
import org.liberationdata.mail.store.ThreadNode
import org.liberationdata.mail.store.conversationOf

/** A conversation's summary, as GET /api/threads/<id>/summary gives it: null with none to show, and whether one is being written now. */
data class SummaryView(val conversation: String, val summary: SummaryShown?, val writing: Boolean)

/** A summary to show: plain text, the [model] that wrote it by name, when, from how many messages, and how many came since. */
data class SummaryShown(val text: String, val model: String, val writtenAt: Long, val messages: Int, val newer: Int)

/**
 * Summaries of long conversations by a local model (#12). One is written when the reader asks for it ([ask]: a conversation
 * opened), never by itself and never as Mail starts, and only while Fornax4j runs with the model on this computer. It is
 * background work ([ModelWork]), and only the conversation asked for last waits its turn, so going through the mail makes no queue.
 *
 * A conversation is long with [MESSAGES] messages and [WORDS] words of their own ([OwnWords]); not one in Quiet, Spam or
 * the Trash, and drafts don't count. The summary is kept ([SummaryNode]), and messages that came since are added to its
 * notes when it is asked for again. The whole is read again when a message it covers is gone, when an older one turned up,
 * after [UPDATES] times, and when the person asks.
 */
class Summaries(
    private val store: MailStore,
    private val files: ContentFiles?,
    private val models: Models,
    private val work: ModelWork,
    private val preferences: Preferences,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** A summary to write. */
    private class Want(val node: SummaryNode, val summariser: Summariser, val run: Int)

    private val lock = Any()
    /** The one asked for last and not begun, and the one being written, kept while the server is busy. */
    private var waiting: Want? = null
    private var current: Want? = null
    private var queued = false
    /** Raised as summaries are turned off: one being written then isn't kept. */
    @Volatile private var run = 0
    /** What a model failed at, by conversation, as the messages it had: not tried again by itself until there are others. */
    private val failed = HashMap<String, List<String>>()

    /** The summary of [thread]'s conversation, of its messages in the accounts [shown], as it is now. */
    fun read(thread: ThreadNode, shown: Set<String>): SummaryView = view(thread.conversationOf, kept(thread, messages(thread, shown)))

    /** The same, having it written, or brought up to date, when it should be; [again]: from the whole conversation, whatever there is. [mine]: the reader's own addresses. */
    fun ask(thread: ThreadNode, shown: Set<String>, mine: Set<String>, again: Boolean = false): SummaryView {
        val conversation = thread.conversationOf
        val messages = messages(thread, shown)
        val kept = kept(thread, messages)
        want(thread, messages, kept, mine, again)?.let(::put)
        return view(conversation, kept)
    }

    /** Settings › Reading › Summarise long conversations. Off: those kept are gone, and so is one being written. */
    fun set(on: Boolean) {
        preferences.update { it.copy(summaries = on) }
        if (on) return
        synchronized(lock) {
            run++
            waiting = null
            failed.clear()
        }
        store.removeSummaries()
    }

    private fun view(conversation: String, kept: Kept?) = SummaryView(
        conversation,
        kept?.let { SummaryShown(it.node.text, it.node.modelTitle ?: it.node.model, it.node.writtenAt, it.node.covers.size, it.newer.size) },
        writing = synchronized(lock) { listOfNotNull(waiting, current).any { it.node.id == conversation && it.run == run } },
    )

    /** The messages read of [thread]'s conversation, oldest first, each once however many accounts and folders hold it. */
    private fun messages(thread: ThreadNode, shown: Set<String>): List<MessageNode> {
        if (!preferences.get().wantsSummaries() || thread.quiet != null || thread.mailbox == "trash" || thread.mailbox == "spam") return emptyList()
        val threads = store.threadsById(store.conversationThreads(thread.id)).filter { it.account in shown }
        return store.messagesOf(threads.map { it.id })
            .filter { m -> m.labelIds.orEmpty().none { it == Gmail.TRASH || it == Gmail.SPAM || it == Gmail.DRAFT } }
            .sortedWith(compareBy({ it.at ?: 0L }, { it.id }))
            .distinctBy(::keyOf)
    }

    /** A summary that can be shown, and the messages that came after it. */
    private class Kept(val node: SummaryNode, val newer: List<MessageNode>)

    private fun kept(thread: ThreadNode, messages: List<MessageNode>): Kept? {
        if (messages.isEmpty()) return null
        val node = store.summary(thread.conversationOf) ?: return null
        val covered = node.covers.toSet()
        val (old, newer) = messages.partition { keyOf(it) in covered }
        return if (old.size == covered.size) Kept(node, newer) else null
    }

    private fun want(thread: ThreadNode, messages: List<MessageNode>, kept: Kept?, mine: Set<String>, again: Boolean): Want? {
        if (messages.size < MESSAGES || !again && kept != null && kept.newer.isEmpty()) return null
        val covers = messages.map(::keyOf)
        val started = synchronized(lock) {
            if (!again && failed[thread.conversationOf] == covers) return null
            // Being written from these very messages already.
            if (listOfNotNull(waiting, current).any { it.node.id == thread.conversationOf && it.node.covers == covers && it.run == run }) return null
            run
        }
        // Opening the conversation has its bodies fetched: not before they are here.
        if (messages.any { it.bodyFetched == null } || !ready()) return null
        val texts = texts(messages, mine)
        val node = SummaryNode(
            id = thread.conversationOf, account = thread.account, threadId = thread.id, accounts = messages.map { it.account }.distinct(),
            covers = covers, coversTo = messages.last().at ?: 0, text = "", notes = "", model = "", writtenAt = 0,
        )
        if (kept != null && !again && kept.node.updates < UPDATES && kept.newer.all { (it.at ?: 0) >= kept.node.coversTo }) {
            val newer = kept.newer.mapTo(HashSet(), ::keyOf)
            val added = texts.filter { it.key in newer && it.text.isNotEmpty() }
            if (added.isEmpty()) {
                // They say nothing (a file alone, say): the summary stands for them too.
                store.saveSummary(node.copy(text = kept.node.text, notes = kept.node.notes, model = kept.node.model, modelTitle = kept.node.modelTitle, writtenAt = kept.node.writtenAt, updates = kept.node.updates)) { wanted(started) }
                return null
            }
            return Want(node.copy(updates = kept.node.updates + 1), Summariser(kept.node.notes, added), started)
        }
        if (texts.sumOf { OwnWords.count(it.text) } < WORDS) return null
        return Want(node, Summariser(null, texts.filter { it.text.isNotEmpty() }), started)
    }

    private fun texts(messages: List<MessageNode>, mine: Set<String>): List<OwnMessage> {
        val bodies = store.bodies(messages.map { it.id })
        val held = messages.mapNotNullTo(HashSet()) { it.messageId }
        val own = OwnWords()
        return messages.map { m ->
            val body = bodies[m.id]
            // The kept text of a message with only HTML is its words with no paragraphs, so its HTML is read.
            val html = body?.htmlFile?.takeIf { body.plain != true || body.text.isNullOrBlank() }?.let { f -> runCatching { files?.html(f) }.getOrNull() }
            val from = if (m.fromEmail?.lowercase() in mine) "you" else (m.fromName?.ifBlank { null } ?: m.fromEmail ?: "someone").take(80)
            OwnMessage(keyOf(m), from, m.at ?: 0, own.of(body?.text.takeIf { html == null } ?: "", html, answersHeld = m.inReplyTo != null && m.inReplyTo in held))
        }
    }

    private fun ready(): Boolean = models.status().let { s ->
        s.state == ModelsStatus.RUNNING && s.roles.any { it.role == Role.SUMMARY.json && it.available == true }
    }

    private fun wanted(started: Int) = started == run && preferences.get().wantsSummaries()

    private fun put(want: Want) {
        val passed: Want?
        val submit: Boolean
        synchronized(lock) {
            if (want.run != run) return
            passed = waiting
            waiting = want
            submit = !queued
            queued = true
        }
        if (submit) submit()
        if (passed != null && passed.node.id != want.node.id) told(passed)
    }

    private fun submit() {
        if (!work.submit("summary", Role.SUMMARY, dropped = { ended(gaveUp = true) }, job = ::write)) synchronized(lock) {
            queued = false
            waiting = null
        }
    }

    /** On [ModelWork]'s thread. A busy server throws, and this runs again later: with the same one, its parts done kept, unless another was asked for since. */
    private fun write(models: Models) {
        val want = synchronized(lock) { current ?: waiting?.also { current = it; waiting = null } } ?: return ended()
        val begun = clock()
        try {
            val done = want.summariser.write(models) { wanted(want.run) } ?: return ended()
            val node = want.node.copy(text = done.text, notes = done.notes, model = done.model.id, modelTitle = done.model.title, writtenAt = clock())
            if (store.saveSummary(node) { wanted(want.run) }) {
                log("Summarised a conversation: ${node.covers.size} messages, ${want.summariser.calls} calls, the last run ${(clock() - begun) / 1000} s")
            }
            ended()
        } catch (e: ModelsException.Busy) {
            val passed = synchronized(lock) { if (waiting != null || !wanted(want.run)) current.also { current = null } else null }
            passed?.let(::told)
            throw e
        } catch (e: ModelsException.NoServer) {
            // Nothing waits for a server to come: it is asked for again when the conversation is next opened.
            ended()
        } catch (e: ModelsException.NeedsUpdate) {
            ended()
        } catch (e: ModelsException.NotAvailable) {
            ended()
        }
    }

    /** The one being written is done with; [gaveUp]: the model couldn't. The one waiting is next. */
    private fun ended(gaveUp: Boolean = false) {
        val over: Want?
        val more: Boolean
        synchronized(lock) {
            over = current
            current = null
            if (gaveUp && over != null) {
                if (failed.size >= REMEMBERED) failed.clear()
                failed[over.node.id] = over.node.covers
            } else over?.let { failed.remove(it.node.id) }
            more = waiting != null
            queued = more
        }
        if (more) submit()
        over?.let(::told)
    }

    private fun told(want: Want) = store.changes.publish(Changes.Kind.SUMMARIES, setOf(want.node.id))

    companion object {
        /** A long conversation has this many messages, and this many words of their own: about two minutes' reading. */
        const val MESSAGES = 3
        const val WORDS = 400
        /** Times a summary is added to before the whole conversation is read again, so small mistakes don't add up. */
        const val UPDATES = 10
        private const val REMEMBERED = 500

        /** What a message is covered as ([SummaryNode.covers]). */
        internal fun keyOf(m: MessageNode): String = m.messageId ?: m.id
    }
}
