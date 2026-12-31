package org.liberationdata.mail.summaries

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.accounts.Preferences
import org.liberationdata.mail.models.AtPriority
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.ModelsException
import org.liberationdata.mail.models.ModelsStatus
import org.liberationdata.mail.models.ModelWork
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.models.Role
import org.liberationdata.mail.models.RoleModels
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.SummaryNode
import org.liberationdata.mail.store.ThreadNode
import org.liberationdata.mail.store.conversationOf
import org.liberationdata.mail.sync.ContentFetcher

/** A conversation's summary, as GET /api/threads/<id>/summary gives it: null with none to show, and whether one is being written now. [due]: one would be, if it were asked for, as one only being prepared is. [id] is what a `summaries` event names it by. */
data class SummaryView(val id: String, val summary: SummaryShown?, val writing: Boolean, val due: Boolean)

/** A summary to show: plain text, its [sentences] with the words each rests on (#736), the [model] that wrote it by name, when, from how many messages, and how many came since. */
data class SummaryShown(val text: String, val sentences: List<Sentence>, val model: String, val writtenAt: Long, val messages: Int, val newer: Int)

/**
 * Summaries of long conversations by a local model (#12). One is written when the reader asks for it ([ask]: a conversation
 * opened), or ahead of that ([prepare], by [SummariesAhead]), and only while Fornax4j runs with the model on this computer.
 * They are written one at a time ([ModelWork]), and only the conversation asked for last waits its turn, so going through the
 * mail makes no queue. One asked for goes at [Priority.INTERACTIVE] and before one prepared, which makes way after the call
 * under way and goes on, its parts done kept, once nothing else waits.
 *
 * A conversation is long with [MESSAGES] messages and [WORDS] words of their own ([OwnWords]); not one in Quiet, Spam or
 * the Trash, and drafts don't count. The summary is kept ([SummaryNode]). When it is asked for again and messages came
 * since, what was picked from the ones before stands for them if the whole is more than one call; else, and in any case, the whole is read again when a message it covers is gone, when an older one turned up,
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
    /** Who reads the mail of the accounts shown, whose addresses are those given (#783): none of their names by default. */
    private val readers: (shown: Set<String>, mine: Set<String>) -> Reader = { _, mine -> Reader(mine) },
) {
    /** What [prepare] did about a conversation. */
    enum class Prepared {
        /** It has the summary it should, or is to have none: nothing to do until it changes. */
        NOTHING,
        /** Its bodies aren't all here, or something else is being written. */
        LATER,
        /** Its summary is being written. */
        BEGUN,
    }

    /** A summary to write. */
    private class Want(val node: SummaryNode, val summariser: Summariser, val run: Int, val read: Int) {
        /** Prepared, not asked for (yet). */
        @Volatile var ahead = false
        /** Its last try found the server busy with something else. */
        var busy = false

        /** The same words, read the same way (the whole, or added to the notes), so that one stands for the other. */
        fun same(o: Want) = node.id == o.node.id && run == o.run && read == o.read && node.covers == o.node.covers && node.updates == o.node.updates
    }

    /** What is asked about: [messages] of [thread]'s conversation, oldest first, and the [id] their summary is kept by; [shown]: the accounts it is read in. */
    private class Asked(val thread: ThreadNode, val id: String, val messages: List<MessageNode>, val shown: Set<String>)

    private val lock = Any()
    /** The one asked for last and not begun, and the one being written, kept while the server is busy. */
    private var waiting: Want? = null
    private var current: Want? = null
    /** The one prepared: not begun, or making way for one asked for. */
    private var ahead: Want? = null
    private var queued = false
    /** The last one prepared found no server or model for it, or a busy one. */
    @Volatile var refused = false
        private set
    /** Raised as summaries are turned off, or are all to be written again: one being written then isn't kept. */
    @Volatile var run = 0
        private set
    /** What a model failed at, as a hash of the words it was from: not tried again by itself until they are others (a body can change, or come late, under the same messages). */
    private val settled = HashMap<String, Int>()

    /** The summary of [thread]'s conversation as it is now: of its messages in the accounts [shown], or in [only] that one, as its own mailbox shows them. [mine]: the reader's own addresses. */
    fun read(thread: ThreadNode, shown: Set<String>, mine: Set<String>, only: String? = null): SummaryView {
        val asked = asked(thread, shown, only)
        val due = synchronized(lock) { preparing(asked) } != null || want(asked, kept(asked), mine, again = false) != null
        return view(asked, due)
    }

    /** The same, having it written, or brought up to date, when it should be; [again]: from the whole conversation, whatever there is. [mine]: the reader's own addresses. */
    fun ask(thread: ThreadNode, shown: Set<String>, mine: Set<String>, only: String? = null, again: Boolean = false): SummaryView {
        val asked = asked(thread, shown, only)
        val want = want(asked, kept(asked), mine, again)
        // None to write may be as it is being prepared: that one goes on as asked for.
        if (want != null) put(want) else synchronized(lock) { preparing(asked)?.ahead = false }
        // Read again: it may have been made to stand for the messages that came since.
        return view(asked)
    }

    /** Whether one could be prepared now: summaries are on, the model is here, and nothing is being written or waits. */
    fun idle(): Boolean = preferences.get().wantsSummaries() && synchronized(lock) { listOfNotNull(waiting, current, ahead).isEmpty() } && ready()

    /** Has the summary of [thread]'s conversation written before anyone opens it, if one is due and nothing else is being written. */
    fun prepare(thread: ThreadNode, shown: Set<String>, mine: Set<String>): Prepared {
        val asked = asked(thread, shown, only = null)
        if (asked.messages.size < MESSAGES) return Prepared.NOTHING
        if (asked.messages.any { it.bodyFetched == null } || !idle()) return Prepared.LATER
        val want = want(asked, kept(asked), mine, again = false) ?: return if (idle()) Prepared.NOTHING else Prepared.LATER
        want.ahead = true
        val submit = synchronized(lock) {
            if (settled[PREPARING + want.node.id] == want.read) return Prepared.NOTHING
            if (want.run != run || listOfNotNull(waiting, current, ahead).isNotEmpty()) return Prepared.LATER
            ahead = want
            refused = false
            !queued.also { queued = true }
        }
        if (submit) submit()
        return Prepared.BEGUN
    }

    /**
     * As Mail starts, before any are removed ([MailStore.sweepSummaries]): a store with summaries is from when they were on
     * until someone turned them off (before #663), and stays so, as the setting then is kept as on. Nothing where it has been set.
     */
    fun keepOn() {
        if (preferences.get().summaries == null && store.hasSummaries()) preferences.update { it.copy(summaries = it.summaries ?: true) }
    }

    /** As Mail starts, after [keepOn]: those another model wrote, or this one when it was told something else, are gone, to be written again as any are (#739). How many. None where [keepOn] couldn't save that they are on: the next start goes by there being some. */
    fun dropOld(): Int = if (preferences.get().summaries == null) 0 else store.removeSummaries(writtenWith())

    /** The model that is to write them, and the version of what it is told ([SummaryNode.writtenWith]). */
    private fun writtenWith() = "${RoleModels.withOverrides(preferences.get().models)[Role.SUMMARY]} ${Summariser.VERSION}"

    /** Settings › On-device AI › Summarise long conversations. Off: those kept are gone, and so is one being written. */
    fun set(on: Boolean) {
        preferences.update { it.copy(summaries = on) }
        if (!on) forget()
    }

    /** Settings › On-device AI › Write summaries again: those kept are gone, to be written again as any are (#739). False, and nothing done, while none could be written. */
    fun again(): Boolean {
        if (!preferences.get().wantsSummaries() || !ready()) return false
        forget()
        return true
    }

    /** All of them gone, and so is one being written. */
    private fun forget() {
        val passed = synchronized(lock) {
            run++
            settled.clear()
            ahead = null
            waiting.also { waiting = null }
        }
        store.removeSummaries()
        passed?.let(::told)
    }

    private fun view(asked: Asked, due: Boolean = false): SummaryView {
        // Before the summary is read: one kept in between would be neither there nor being written.
        val writing = synchronized(lock) { listOfNotNull(waiting, current).any { !it.ahead && it.node.id == asked.id && it.run == run } }
        return SummaryView(asked.id, kept(asked)?.let { SummaryShown(it.node.text, sentences(it.node), RoleModels.nameOf(it.node.model, it.node.modelTitle) ?: it.node.model, it.node.writtenAt, it.node.covers.size, it.newer.size) }, writing, due && !writing)
    }

    /** The one being prepared now, if it is [asked]'s, from these very messages. Call with [lock]. */
    private fun preparing(asked: Asked): Want? =
        current?.takeIf { it.ahead && it.run == run && it.node.id == asked.id && it.node.covers == asked.messages.map(::keyOf) }

    /**
     * The messages of [thread]'s conversation a summary would be written from, in their own words ([OwnWords]), oldest
     * first: none where it wouldn't be (summaries off, Quiet, Spam, the Trash). For Mail's AI ([org.liberationdata.mail.ai.Ai]).
     */
    fun ownMessages(thread: ThreadNode, shown: Set<String>, mine: Set<String>, only: String? = null): List<OwnMessage> =
        asked(thread, shown, only).messages.takeIf { it.isNotEmpty() }?.let { texts(it, mine) }.orEmpty()

    /** The messages read are each there once, however many accounts and folders hold them. A summary of one account's part of a conversation is kept beside the whole's. */
    private fun asked(thread: ThreadNode, shown: Set<String>, only: String?): Asked {
        if (!preferences.get().wantsSummaries() || thread.quiet != null || thread.mailbox == "trash" || thread.mailbox == "spam") return Asked(thread, thread.conversationOf, emptyList(), shown)
        val all = store.threadsById(store.conversationThreads(thread.id)).filter { it.account in shown }
        val threads = if (only == null) all else all.filter { it.account == only }
        val messages = store.messagesOf(threads.map { it.id })
            .filter { m -> m.labelIds.orEmpty().none { it == Gmail.TRASH || it == Gmail.SPAM || it == Gmail.DRAFT } }
            .sortedWith(compareBy({ it.at ?: 0L }, { it.id }))
            // Of several copies, one whose body is here: opening the conversation has only the copy it shows fetched.
            .groupBy(::keyOf).values.map { copies -> copies.firstOrNull { it.bodyFetched == true } ?: copies.first() }
        return Asked(thread, if (threads.size == all.size) thread.conversationOf else "$only|${thread.conversationOf}", messages, shown)
    }

    /** A summary that can be shown, and the messages that came after it. */
    private class Kept(val node: SummaryNode, val newer: List<MessageNode>)

    private fun kept(asked: Asked): Kept? {
        if (asked.messages.isEmpty()) return null
        val node = store.summary(asked.id) ?: return null
        val covered = node.covers.toSet()
        val (old, newer) = asked.messages.partition { keyOf(it) in covered }
        return if (old.size == covered.size) Kept(node, newer) else null
    }

    private fun want(asked: Asked, kept: Kept?, mine: Set<String>, again: Boolean): Want? {
        val thread = asked.thread
        val messages = asked.messages
        if (messages.size < MESSAGES || !again && kept != null && kept.newer.isEmpty()) return null
        val covers = messages.map(::keyOf)
        val started = synchronized(lock) {
            // Being written from these very messages already; but one only being added to as it is prepared isn't the whole conversation read [again].
            if (listOfNotNull(waiting, current).any { it.node.id == asked.id && it.node.covers == covers && it.run == run && !(again && it.ahead && it.node.updates > 0) }) return null
            run
        }
        // Opening the conversation has its bodies fetched: not before they are here.
        if (messages.any { it.bodyFetched == null } || !ready()) return null
        val texts = texts(messages, mine)
        val read = texts.hashCode()
        if (!again && synchronized(lock) { settled[asked.id] == read }) return null
        val node = SummaryNode(
            id = asked.id, conversation = thread.conversationOf, account = thread.account, threadId = thread.id, accounts = messages.map { it.account }.distinct(),
            covers = covers, coversTo = messages.last().at ?: 0, text = "", model = "", writtenAt = 0, writtenWith = writtenWith(),
        )
        if (kept != null && !again && kept.node.updates < UPDATES && kept.newer.all { (it.at ?: 0) >= kept.node.coversTo }) {
            val newer = kept.newer.mapTo(HashSet(), ::keyOf)
            val added = texts.filter { it.key in newer && it.text.isNotEmpty() }
            if (added.isEmpty()) {
                // They say nothing (a file alone, say): the summary stands for them too.
                store.saveSummary(node.copy(text = kept.node.text, sentences = kept.node.sentences, notes = kept.node.notes, model = kept.node.model, modelTitle = kept.node.modelTitle, writtenAt = kept.node.writtenAt, updates = kept.node.updates)) { wanted(started) }
                return null
            }
            if (!Summariser.oneCall(texts)) return Want(node.copy(updates = kept.node.updates + 1), Summariser(kept.node.notes, texts, reader = readerIn(asked, mine)), started, read)
        }
        if (texts.sumOf { OwnWords.count(it.text) } < WORDS) return null
        return Want(node, Summariser(null, texts, reader = readerIn(asked, mine)), started, read)
    }

    private fun texts(messages: List<MessageNode>, mine: Set<String>): List<OwnMessage> {
        val bodies = store.bodies(messages.map { it.id })
        val held = messages.mapNotNullTo(HashSet()) { it.messageId }
        val own = OwnWords()
        return messages.map { m ->
            val body = bodies[m.id]
            // The kept text of a message with only HTML is its words with no paragraphs, so its HTML is read.
            val html = body?.htmlFile?.takeIf { body.plain != true || body.text.isNullOrBlank() }?.let { f -> runCatching { files?.html(f) }.getOrNull() }
            // Someone who calls themselves "you" goes by their address, as that name is the reader's.
            val name = m.fromName?.trim()?.takeIf { it.isNotEmpty() && !it.equals("you", ignoreCase = true) }
            val from = if (m.fromEmail?.lowercase() in mine) "you" else (name ?: m.fromEmail ?: "someone").take(80)
            OwnMessage(keyOf(m), from, m.at ?: 0, own.of(body?.text.takeIf { html == null } ?: "", html, answersHeld = m.inReplyTo != null && m.inReplyTo in held).take(ContentFetcher.MAX_TEXT), to(m, mine))
        }
    }

    /** The reader's names that [asked]'s messages mean no one else by ([Reader.namesIn]). */
    private fun readerIn(asked: Asked, mine: Set<String>): List<String> {
        val others = asked.messages.flatMap { m -> listOf(m.fromEmail to m.fromName) + people(m.toEmails, m.toNames) + people(m.ccEmails, m.ccNames) }
            .filter { (email, name) -> email?.lowercase() !in mine && !name.isNullOrBlank() }.map { it.second!! }
        return readers(asked.shown, mine).namesIn(others)
    }

    private fun ready(): Boolean = models.status().let { s ->
        s.state == ModelsStatus.RUNNING && s.roles.any { it.role == Role.SUMMARY.json && it.available == true }
    }

    private fun wanted(started: Int) = started == run && preferences.get().wantsSummaries()

    /** Nor signed out of since: a busy server can have it wait for long. */
    private fun wanted(want: Want) = wanted(want.run) && (want.node.accounts + want.node.account).distinct().all { store.account(it) != null }

    private fun put(want: Want) {
        val passed: Want?
        val submit: Boolean
        synchronized(lock) {
            if (want.run != run) return
            // Begun to be prepared since [want] was looked for: that one goes on as asked for.
            current?.takeIf { it.ahead && it.same(want) }?.let { it.ahead = false; return }
            passed = waiting
            // The very one that was being prepared, when it made way: it goes on from the parts it has.
            val begun = ahead?.takeIf { it.node.id == want.node.id }?.also { ahead = null }
            waiting = begun?.takeIf { it.same(want) }?.also { it.ahead = false } ?: want
            submit = !queued
            queued = true
        }
        if (submit) submit()
        if (passed != null && passed.node.id != want.node.id) told(passed)
    }

    private fun submit() {
        if (!work.submit("summary", Role.SUMMARY, dropped = { ended(gaveUp = true) }, job = { write() })) synchronized(lock) {
            queued = false
            ahead = null
            waiting.also { waiting = null }
        }?.let(::told)
    }

    /** On [ModelWork]'s thread. A busy server throws, and this runs again later: with the same one, its parts done kept, unless another was asked for since. */
    private fun write() {
        val want = synchronized(lock) {
            // Tried again, with another asked for since: that one goes first, and this one when it is next opened.
            if (current != null && waiting != null) null
            else current ?: waiting?.also { current = it; waiting = null } ?: ahead?.also { current = it; ahead = null }
        } ?: return ended()
        want.busy = false
        if (!wanted(want)) return ended()
        val begun = clock()
        try {
            val at = AtPriority(models) { if (want.ahead) Priority.BACKGROUND else Priority.INTERACTIVE }
            val done = want.summariser.write(at) { wanted(want) && !(want.ahead && synchronized(lock) { waiting != null }) } ?: return ended(madeWay = true)
            val node = want.node.copy(text = done.text, sentences = json.writeValueAsString(done.sentences), notes = done.notes, model = done.model.id, modelTitle = done.model.title, writtenAt = clock())
            if (store.saveSummary(node) { wanted(want.run) }) {
                synchronized(lock) { settled.remove(node.id) }
                log("Summarised a conversation: ${node.covers.size} messages, ${want.summariser.calls} calls, the last run ${(clock() - begun) / 1000} s")
            }
            ended()
        } catch (e: ModelsException.Busy) {
            want.busy = !e.timedOut
            if (want.ahead) {
                // Not tried again from here, as one asked for meanwhile would wait for that: it is prepared again later, unless it takes too long.
                refused = true
                if (e.timedOut) synchronized(lock) { settle(PREPARING + want.node.id, want.read) }
                return ended()
            }
            if (synchronized(lock) { waiting == null } && wanted(want)) throw e
            // The one asked for since is a job of its own, or it would be given up for the tries this one had.
            ended()
        } catch (e: ModelsException.NoServer) {
            // Nothing waits for a server to come: it is asked for again when the conversation is next opened.
            if (want.ahead) refused = true
            ended()
        } catch (e: ModelsException.NeedsUpdate) {
            if (want.ahead) refused = true
            ended()
        } catch (e: ModelsException.NotAvailable) {
            if (want.ahead) refused = true
            ended()
        }
    }

    /** The one being written is done with; [gaveUp]: it was tried enough, which counts against it unless the server was only busy; [madeWay]: it stopped partway for the one waiting, and is next after it. The one waiting is next. */
    private fun ended(gaveUp: Boolean = false, madeWay: Boolean = false) {
        val over: Want?
        val more: Boolean
        synchronized(lock) {
            over = current
            current = null
            if (gaveUp && over != null && !over.busy) settle((if (over.ahead) PREPARING else "") + over.node.id, over.read)
            else if (madeWay && over != null && waiting != null && over.node.id != waiting?.node?.id && wanted(over.run)) ahead = over
            more = waiting != null || ahead != null
            queued = more
        }
        if (more) submit()
        over?.let(::told)
    }

    /** Call with [lock]. */
    private fun settle(id: String, read: Int) {
        if (settled.size >= REMEMBERED) settled.clear()
        settled[id] = read
    }

    private fun told(want: Want) = store.changes.publish(Changes.Kind.SUMMARIES, setOf(want.node.id))

    companion object {
        /** A long conversation has this many messages, and this many words of their own: about two minutes' reading. */
        const val MESSAGES = 3
        const val WORDS = 400
        /** Times a summary is added to before the whole conversation is read again, so small mistakes don't add up. */
        const val UPDATES = 10
        private const val REMEMBERED = 500
        /** Before the id in [settled] of one that failed or took too long as it was prepared: it isn't prepared again, but that doesn't count against it when it is asked for. */
        private const val PREPARING = "preparing "

        private const val MOST_NAMED = 6

        /** A message's To and Cc as [OwnMessage.to] has them: the reader as "you", someone else by name, else by address; null with neither. */
        internal fun to(m: MessageNode, mine: Set<String>): String? {
            fun named(emails: List<String>?, names: List<String>?) = people(emails, names).map { (e, n) ->
                if (e.lowercase() in mine) "you" else n?.trim()?.takeIf { it.isNotEmpty() && !it.equals("you", ignoreCase = true) }?.take(80) ?: e
            }
            val to = shortened(named(m.toEmails, m.toNames))
            val cc = shortened(named(m.ccEmails, m.ccNames))
            if (to.isEmpty() && cc.isEmpty()) return null
            return (to + listOfNotNull(cc.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "cc: "))).joinToString(", ")
        }

        /** Each of [emails] with its name in [names], where it has one ([MailStore.givenNames]: none where they aren't one for each). */
        private fun people(emails: List<String>?, names: List<String>?): List<Pair<String, String?>> {
            val given = MailStore.givenNames(emails.orEmpty(), names.orEmpty(), emptyList(), emptyList())
            return emails.orEmpty().map { e -> e to given[e] }
        }

        /** At most [MOST_NAMED] of [names], "you" first among them, and how many more. */
        private fun shortened(names: List<String>): List<String> {
            if (names.size <= MOST_NAMED) return names
            val shown = (names.filter { it == "you" } + names.filter { it != "you" }).take(MOST_NAMED)
            return shown + "${names.size - shown.size} more"
        }

        private val json = jacksonObjectMapper()

        private fun sentences(s: SummaryNode): List<Sentence> = s.sentences?.let { runCatching { json.readValue<List<Sentence>>(it) }.getOrNull() }.orEmpty()

        /** What a message is covered as ([SummaryNode.covers]). */
        internal fun keyOf(m: MessageNode): String = m.messageId ?: m.id
    }
}
