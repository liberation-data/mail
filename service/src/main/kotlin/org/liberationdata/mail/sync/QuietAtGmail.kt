package org.liberationdata.mail.sync

import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.ThreadChanger
import org.liberationdata.mail.store.MailStore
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
        putOff.begin()
        // Back first: a conversation one rule let go of may be another's to move.
        val moves = moved.all().filter { it.account == account }
        for (batch in moves.chunked(BATCH)) {
            val by = store.messages(batch.map { it.by }).associateBy { it.id }
            for (move in batch) {
                val m = by[move.by]
                if (m != null && store.quietRules().atGmail(m.fromEmail, m.subject) != null) continue
                if (!tried("back ${move.thread}", rest) { back(move) }) return
            }
        }
        for (thread in store.keptIn(account).keys) {
            if (!tried(thread, rest) { move(thread) }) return
        }
    }

    private fun move(thread: String) {
        val by = store.filedBy(listOf(thread))[thread] ?: return
        // As it is now: read, moved or its rule removed since it was listed.
        if (quietOf(by.labelIds) == null || store.quietRules().atGmail(by.fromEmail, by.subject) == null) return
        if (moved.isDone(thread, by.id)) return
        changes.apply(thread, ThreadChange(quiet = "none"), null) { moved.note(account, thread, by.id, it) }
        moved.done(account, thread, by.id)
    }

    /** Only what is still as the move left it: a message filed elsewhere since, here or in Gmail, stays there. */
    private fun back(move: QuietMove) {
        val now = store.messages(move.did.keys).associate { it.id to it.labelIds.orEmpty().toSet() }
        val still = move.did.values.filter { d -> now[d.message]?.let { quietOf(it) == null && it.containsAll(d.added) } == true }
        if (still.isNotEmpty()) changes.undo(still, null)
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

/** What the rules over Quiet do in Gmail, counted as it is now, never kept ([rule]: by its id). */
class QuietCounts(private val store: MailStore, private val moved: QuietMoved?) {
    /** [keeps]: how many conversations a rule keeps in the Inbox; [waiting]: how many of them Gmail is still to be told of. */
    data class Of(val keeps: Int = 0, val waiting: Int = 0)

    /** [byRule]; [back]: how many conversations are still to be put back in Gmail. */
    data class All(val byRule: Map<String, Of>, val back: Int)

    /** What a change of the rules would do: move [moves] conversations out of Quiet in Gmail, and put [back] some moved before. */
    data class Change(val moves: Int, val back: Int)

    /** Of the mail of [accounts], by [rules], those the store has sorted by. */
    fun now(accounts: Collection<String>, rules: List<QuietRule>): All {
        val moves = movesOf(accounts)
        val done = moves.filter { it.done }.mapTo(HashSet()) { it.thread }
        val gmail = rules.filter { it.gmail }.mapTo(HashSet()) { it.id }
        val keeps = HashMap<String, Int>()
        val waiting = HashMap<String, Int>()
        val kept = accounts.flatMap { store.keptIn(it).entries }
        for ((thread, rule) in kept) {
            keeps.merge(rule, 1, Int::plus)
            if (rule in gmail && thread !in done) waiting.merge(rule, 1, Int::plus)
        }
        // Those Gmail has in Primary since: no category says that a rule keeps them, but what was noted does.
        val by = messages(moves.map { it.by })
        val inInbox = store.inInbox(moves.map { it.thread }.distinct())
        val counted = kept.mapTo(HashSet()) { it.key }
        val back = HashSet<String>()
        for (m in moves) {
            val about = by[m.by]
            if (rules.atGmail(about?.fromEmail, about?.subject) == null) back += m.thread
            else if (m.thread in inInbox && counted.add(m.thread)) rules.firstOrNull { it.keeps(about?.fromEmail, about?.subject) }?.let { keeps.merge(it.id, 1, Int::plus) }
        }
        return All((keeps.keys + waiting.keys).associateWith { Of(keeps[it] ?: 0, waiting[it] ?: 0) }, back.size)
    }

    /** What [next] in place of [rules] would do to the mail of [accounts]. */
    fun change(accounts: Collection<String>, rules: List<QuietRule>, next: List<QuietRule>): Change {
        val moves = movesOf(accounts)
        val done = moves.filter { it.done }.mapTo(HashSet()) { it.thread to it.by }
        val gmail = store.accounts().filter { it.provider == "gmail" && it.id in accounts }
        val out = gmail.sumOf { a ->
            store.filedBy(store.sortedByQuiet(a.id)).count { (thread, m) ->
                quietOf(m.labelIds) != null && next.atGmail(m.fromEmail, m.subject) != null && rules.atGmail(m.fromEmail, m.subject) == null && (thread to m.id) !in done
            }
        }
        val by = messages(moves.map { it.by })
        val back = moves.filter { m -> by[m.by]?.let { rules.atGmail(it.fromEmail, it.subject) != null && next.atGmail(it.fromEmail, it.subject) == null } == true }
        return Change(out, back.distinctBy { it.thread }.size)
    }

    private fun movesOf(accounts: Collection<String>): List<QuietMove> = moved?.all().orEmpty().filter { it.account in accounts }
    private fun messages(ids: List<String>) = ids.distinct().chunked(500).flatMap { store.messages(it) }.associateBy { it.id }
}
