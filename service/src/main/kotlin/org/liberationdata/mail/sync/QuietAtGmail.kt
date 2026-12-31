package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.Did
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.ThreadChanger
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageFacts
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.QuietMove
import org.liberationdata.mail.store.QuietMoved
import org.liberationdata.mail.store.QuietRule
import org.liberationdata.mail.store.atGmail
import org.liberationdata.mail.store.quietOf
import java.util.concurrent.LinkedBlockingQueue

/**
 * Has a Gmail [account] file mail as the rules over Quiet do (#428): what one keeps in the Inbox goes to Primary there, as
 * Move to Inbox does ([changes]), and what none keeps any more goes back as it was ([moved]). It goes by the rules and the
 * store as they are each time, so a rule made, changed or removed while Gmail couldn't be reached is caught up with.
 *
 * On a thread of its own, one conversation at a time, only while the sync rests between two rounds, and behind whoever
 * waits on the screen: a rule may move thousands. A conversation is moved once for each message that would put it in Quiet:
 * one the person then moves back in Gmail stays there.
 */
class QuietAtGmail(
    private val store: MailStore,
    private val account: String,
    private val changes: ThreadChanger,
    private val moved: QuietMoved,
    /** Throws where they can't be read: by none, all that was moved would go back. */
    private val rules: () -> List<QuietRule> = { store.quietRules() },
    private val log: (String) -> Unit = {},
    clock: () -> Long = System::currentTimeMillis,
) {
    private val putOff = PutOff(clock)
    private val woken = LinkedBlockingQueue<Unit>(1)

    /** A round of the sync worked, or the rules changed: there may be something to do. */
    fun wake() {
        woken.offer(Unit)
    }

    /** Works until interrupted. [rest] comes back once the sync rests, and throws once the account's work is stopped. */
    fun run(rest: () -> Unit) {
        while (true) {
            woken.take()
            try {
                pass(rest)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: SyncStoppedException) {
                throw e
            } catch (e: Exception) {
                log("Filing in Gmail by the rules over Quiet failed (${e.javaClass.simpleName}); Mail tries again after the next sync")
            }
        }
    }

    /** All there is to do now, but for what is put off. */
    internal fun pass(rest: () -> Unit) {
        rest()
        // A sync has worked since: one that failed before failed by itself, and waits, though nothing else was asked for here.
        putOff.answered()
        putOff.begin()
        // Back first: a conversation one rule let go of may be another's to move. The last moved first, as one moved twice
        // was then as the first move, or the person since, had left it.
        val moves = moved.all().filter { it.account == account }.asReversed()
        for (batch in moves.chunked(BATCH)) {
            val by = store.messages(batch.map { it.by }).associateBy { it.id }
            for (move in batch) {
                val m = by[move.by]
                if (rules().mayKeep(m)) {
                    // Moved, as the store has heard since, though the answer was lost: moved back by the person, it stays there.
                    if (!move.done && m?.fetched == true && quietOf(m.labelIds.orEmpty().toSet()) == null) moved.done(account, move.thread, move.by)
                    continue
                }
                // By the rules once it is its turn: one taken away may be back.
                if (!tried("back ${move.thread}", rest) { back(move.by) }) return
            }
        }
        for (batch in store.keptIn(account).keys.chunked(BATCH)) {
            // Those with nothing to do, however many (a rule's from before they changed Gmail), are no tries that worked.
            val by = store.filedBy(batch)
            for (thread in batch) if (by[thread]?.let { toMove(it) } == true && !tried(thread, rest) { move(thread) }) return
        }
    }

    private fun toMove(by: MessageFacts): Boolean =
        quietOf(by.labelIds) != null && rules().atGmail(by.fromEmail, by.subject) != null && !moved.isDone(by.id)

    private fun move(thread: String) {
        val by = store.filedBy(listOf(thread))[thread] ?: return
        // As it is now: read, moved or its rule removed since it was listed.
        if (!toMove(by)) return
        changes.apply(thread, ThreadChange(quiet = "none"), null) { moved.note(account, thread, by.id, it) }
        moved.done(account, thread, by.id)
    }

    /**
     * Only what is still as the move left it: a message filed elsewhere since, here or in Gmail, stays there
     * ([ThreadChanger.undo] looks at each in Gmail). Not by what the store says, which may not have heard of the move yet.
     * Nor one of a conversation a rule keeps for another message: it would only be moved again for that, so it is noted for it.
     */
    private fun back(by: String) {
        // As they are now, and the rules read once: since they were listed, a rule may be back, or another message's note handed to this one.
        val move = moved.of(by) ?: return
        val rules = rules()
        val about = store.messages(listOf(by)).firstOrNull()
        if (rules.mayKeep(about)) return
        val threads = store.messages(move.did.keys).associate { it.id to it.threadId }
        val keepers = keepers(store, moved, rules, threads.values)
        val back = ArrayList<Did>()
        for (d in move.did.values) {
            val keeper = keepers[threads[d.message]]
            if (keeper == null) back += d else moved.note(account, threads.getValue(d.message), keeper.id, d)
        }
        if (back.isNotEmpty()) moved.undoing(move)
        if (back.any { it.message in threads }) changes.undo(back, null)
        // Gmail moved only what it had before Mail did: noted until the sync has heard of it.
        else if (back.isNotEmpty() && about != null) return
        moved.gone(move)
    }

    /** [work] on [what], unless it is put off; false when nothing more is to be tried for now. */
    private fun tried(what: String, rest: () -> Unit, work: () -> Unit): Boolean {
        if (putOff.waits(what)) return true
        rest()
        try {
            work()
            putOff.worked(what)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: ChangeFailedException) {
            // This one alone, it may be: the rest are tried.
            putOff.failed(what)
            return !putOff.down
        }
        return true
    }

    private companion object {
        const val BATCH = 500
    }
}

/** Whether one of these rules has a conversation moved for [by] stay so in Gmail. Listed, its headers not here yet (a new store): who it is from isn't known, so any may. */
private fun List<QuietRule>.mayKeep(by: MessageNode?): Boolean = by != null && if (by.fetched == true) atGmail(by.fromEmail, by.subject) != null else any { it.gmail }

/**
 * Of [threads], those one of [rules] keeps in Primary by the message that says where the conversation is shown, whatever
 * else in it was moved for: moved itself, or in Quiet and still to be. Each with that message.
 */
private fun keepers(store: MailStore, moved: QuietMoved, rules: List<QuietRule>, threads: Collection<String>): Map<String, MessageFacts> =
    store.filedBy(threads.distinct()).filterValues { m -> rules.atGmail(m.fromEmail, m.subject) != null && if (quietOf(m.labelIds) != null) !moved.isDone(m.id) else moved.has(m.id) }

/** What the rules over Quiet do in Gmail, counted as it is now, never kept: conversations as the lists show them, where a provider's threads may be joined in one. */
class QuietCounts(private val store: MailStore, private val moved: QuietMoved?) {
    /** [keeps]: how many conversations a rule keeps in the Inbox; [waiting]: how many Gmail is still to be told of by it, which one of Mail's alone may keep too. */
    data class Of(val keeps: Int = 0, val waiting: Int = 0)

    /** [byRule]; [back]: how many conversations are still to be put back in Gmail. */
    data class All(val byRule: Map<String, Of>, val back: Int)

    /** What a change of the rules would do in Gmail: move [moves] conversations to Primary, of which [kept] are in the Inbox here already by a rule, and put [back] some moved before. */
    data class Change(val moves: Int, val back: Int, val kept: Int = 0)

    /** Of the mail of [accounts], by [rules], those the store has sorted by. */
    fun now(accounts: Collection<String>, rules: List<QuietRule>): All {
        val moves = movesOf(accounts)
        val done = moves.filter { it.done }.mapTo(HashSet<String?>()) { it.by }
        val by = messages(moves.map { it.by })
        // Where what it was moved for is now: it may have been split off here since.
        fun threadOf(m: QuietMove) = by[m.by]?.threadId ?: m.thread
        val gmail = rules.filter { it.gmail }.mapTo(HashSet()) { it.id }
        // The threads of each rule, by its id.
        val keeps = HashMap<String, MutableSet<String>>()
        val waiting = HashMap<String, MutableSet<String>>()
        val kept = accounts.flatMap { store.keptIn(it).entries }
        // One moved before may have had a message since that would put it in Quiet: it is moved again for that.
        val before = moves.filter { it.done }.mapTo(HashSet(), ::threadOf)
        // And what a rule of Mail's alone keeps, another may move.
        val filedBy = store.filedBy(kept.filter { (thread, rule) -> thread in before || (rule !in gmail && gmail.isNotEmpty()) }.map { it.key })
        for ((thread, rule) in kept) {
            keeps.getOrPut(rule) { HashSet() } += thread
            val filed = filedBy[thread]
            val mover = if (rule in gmail) rule else filed?.let { rules.atGmail(it.fromEmail, it.subject)?.id }
            if (mover != null && filed?.id !in done) waiting.getOrPut(mover) { HashSet() } += thread
        }
        // Those Gmail has in Primary since: no category says that a rule keeps them, but what was noted does.
        val inInbox = store.inInbox(moves.map(::threadOf).distinct())
        val counted = kept.mapTo(HashSet()) { it.key }
        val letGo = ArrayList<QuietMove>()
        for (m in moves) {
            val about = by[m.by]
            if (!rules.mayKeep(about)) letGo += m
            else if (threadOf(m) in inInbox && counted.add(threadOf(m))) rules.firstOrNull { it.keeps(about?.fromEmail, about?.subject) }?.let { keeps.getOrPut(it.id) { HashSet() } += threadOf(m) }
        }
        val back = goingBack(letGo, rules)
        val conversations = store.conversationsOf(keeps.values.flatten() + back)
        fun count(threads: Collection<String>?) = threads.orEmpty().mapTo(HashSet()) { conversations.getValue(it) }.size
        return All((keeps.keys + waiting.keys).associateWith { Of(count(keeps[it]), count(waiting[it])) }, count(back))
    }

    /** What [next] in place of [rules] would do to the mail of [accounts]. */
    fun change(accounts: Collection<String>, rules: List<QuietRule>, next: List<QuietRule>): Change {
        val moves = movesOf(accounts)
        val done = moves.filter { it.done }.mapTo(HashSet()) { it.by }
        val gmail = store.accounts().filter { it.provider == "gmail" && it.id in accounts }
        val inQuiet = HashSet<String>()
        val out = gmail.flatMap { a ->
            store.filedBy(store.sortedByQuiet(a.id)).filter { (_, m) ->
                quietOf(m.labelIds) != null && next.atGmail(m.fromEmail, m.subject) != null && rules.atGmail(m.fromEmail, m.subject) == null && m.id !in done
            }.onEach { (thread, m) -> if (rules.none { it.keeps(m.fromEmail, m.subject) }) inQuiet += thread }.keys
        }
        val by = messages(moves.map { it.by })
        val letGo = moves.filter { m -> rules.mayKeep(by[m.by]) && !next.mayKeep(by[m.by]) }
        val moving = store.conversationsOf(out)
        val conversations = moving.values.toSet().size
        return Change(conversations, store.conversationsOf(goingBack(letGo, next)).values.toSet().size, conversations - inQuiet.mapTo(HashSet()) { moving.getValue(it) }.size)
    }

    /** The threads of [letGo] that go back by [rules]: not one the person has filed elsewhere since, which stays there, nor one kept for another message; as they are now, where one was split here since. */
    private fun goingBack(letGo: List<QuietMove>, rules: List<QuietRule>): Set<String> {
        val now = messages(letGo.flatMap { it.did.keys })
        val threads = letGo.flatMap { it.did.values }.mapNotNullTo(HashSet()) { d -> now[d.message]?.takeIf { d.stillPrimary(it.labelIds.orEmpty().toSet()) }?.threadId }
        return if (moved == null) threads else threads - keepers(store, moved, rules, threads).keys
    }

    private fun movesOf(accounts: Collection<String>): List<QuietMove> = moved?.all().orEmpty().filter { it.account in accounts }
    private fun messages(ids: List<String>) = ids.distinct().chunked(500).flatMap { store.messages(it) }.associateBy { it.id }
}
