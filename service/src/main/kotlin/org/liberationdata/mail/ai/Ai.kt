package org.liberationdata.mail.ai

import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.summaries.OwnMessage
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Mail's AI over the mail (#714): Embabel's agent platform and Dice, in the service, loaded on a low-priority thread of
 * its own once Mail answers and the window's first pages are out ([start]'s `after`: FirstPages.await). Loaded at once,
 * it delayed the first page by about 0.35 s (#412). Nothing in Mail waits for it: [state] says how it is, [reason] why it
 * can't be used, and [loaded] completes when it can.
 *
 * Its uses yet are [propositions], for #713: never over a whole mailbox, only the conversation asked for; and a
 * conversation's passages in rag-graph, found by their words ([keepPassages], [searchPassages], #413), opened with it.
 * Models are only Mail's own ([Models], through [MailChatModel]).
 */
class Ai(
    private val models: Models,
    /** A conversation's messages as Mail would summarise them ([org.liberationdata.mail.summaries.Summaries.ownMessages]): null for none such. */
    private val messagesOf: (threadId: String) -> List<OwnMessage>? = { null },
    private val log: (String) -> Unit = {},
    private val load: (Models) -> AiPlatform = AiPlatform::load,
    /** Opens the passages' graph ([Passages]), once the platform is loaded: null for none (they can't be kept then). */
    private val openPassages: () -> Passages? = { null },
    /**
     * The accounts Mail has ([org.liberationdata.mail.accounts.Accounts.kept]): as the passages are opened, those of any other (signed out of meanwhile) are forgotten first.
     * No default: one left out would read as no accounts, and every passage would go at each open.
     */
    private val accounts: () -> Collection<String>,
    /** How long [close] waits for a write of the passages in progress before it leaves their closing to that write. */
    private val closeWait: Duration = Duration.ofSeconds(1),
) : AutoCloseable {
    /** How it is: not started, loading, ready, or failed (with why, in plain words). */
    sealed class State(val name: String) {
        data object NotStarted : State("not-started")
        data object Loading : State("loading")
        class Ready(val platform: AiPlatform, val passages: Passages? = null) : State("ready")
        class Failed(val reason: String) : State("failed")
    }

    /** Asked before it is ready, or once it failed: [message] says which, in plain words. */
    class NotReady(message: String) : IllegalStateException(message)

    @Volatile var state: State = State.NotStarted
        private set

    /** Completes once it is ready; fails, with [NotReady], if it can't be loaded. Never waited for by Mail's own start. */
    val loaded = CompletableFuture<Unit>()

    @Volatile private var closed = false
    /**
     * Held to write passages, as they are made ready, and to close: an account signed out of is forgotten by them, or by
     * [forgetAccount], and nothing is closed under a write. Taken under Accounts' lock (a sign-out's [forgetAccount]), and
     * under it only the account list's and the store's are: never Accounts' own.
     */
    private val writing = ReentrantLock()
    /** Whether the platform and passages have been closed: under [writing]. */
    private var shut = false
    private var thread: Thread? = null

    val ready: Boolean get() = state is State.Ready

    /** Why it can't be used now, in plain words; null once it is ready. */
    val reason: String? get() = when (val s = state) {
        State.NotStarted -> "Mail’s AI starts once the mail is on screen."
        State.Loading -> "Mail’s AI is still starting."
        is State.Ready -> null
        is State.Failed -> s.reason
    }

    /**
     * Loads it on a thread of its own, at the lowest priority, after [after] returns (the window's first pages out). Returns
     * at once. Once only.
     */
    @Synchronized
    fun start(after: () -> Unit): Ai {
        check(thread == null) { "started already" }
        thread = Thread.ofPlatform().daemon().name("ai").priority(Thread.MIN_PRIORITY).start {
            val outcome = runCatching {
                after()
                if (closed) return@start
                state = State.Loading
                val started = System.nanoTime()
                val platform = load(models)
                if (closed) return@start platform.close()
                val passages = try {
                    openPassages()
                } catch (e: Throwable) {
                    closeBoth(platform, null)
                    throw e
                }
                // Before anything else is written or read: a sign-out before this reads the accounts after its own is gone, and one after waits.
                writing.withLock {
                    try {
                        if (!closed) passages?.keepAccounts(accounts())
                    } catch (e: Throwable) {
                        closeBoth(platform, passages)
                        throw e
                    }
                    if (closed) return@start closeBoth(platform, passages)
                    state = State.Ready(platform, passages)
                }
                log("Mail’s AI is ready (${(System.nanoTime() - started) / 1_000_000} ms to load)")
            }
            outcome.onSuccess { if (state is State.Ready) loaded.complete(Unit) }
            outcome.onFailure { e ->
                if (closed) return@onFailure
                // Once, in plain words: the class of what stopped it, never a message that could hold mail.
                val reason = "Mail’s AI couldn’t start (${e.javaClass.simpleName}). Mail works as before without it."
                state = State.Failed(reason)
                log(reason)
                loaded.completeExceptionally(NotReady(reason))
            }
        }
        return this
    }

    /**
     * What conversation [threadId]'s messages say ([Propositions]), but for those whose keys are in [done] (asked about
     * before: only the rest are read), at [priority] (BACKGROUND to prepare ahead, INTERACTIVE when it is opened). Blocks
     * its thread; interrupting it cancels the model's work. Throws [NotReady] until it is ready, at once, never waiting.
     */
    fun propositions(threadId: String, done: Set<String> = emptySet(), priority: Priority = Priority.BACKGROUND): Found {
        // Refused before the store is read.
        platform()
        return propositions(messagesOf(threadId).orEmpty(), done, priority)
    }

    /** The same, of [messages] given (oldest first, their own words: [OwnMessage]). */
    fun propositions(messages: List<OwnMessage>, done: Set<String> = emptySet(), priority: Priority = Priority.BACKGROUND): Found {
        return Propositions(platform()).of(messages, done, priority)
    }

    /**
     * Keeps conversation [threadId]'s messages as its passages ([Passages.keep]), in place of what was kept of it; forgets
     * them when it isn't one Mail would show ([messagesOf] null). One write, no model yet. Throws [NotReady] until ready.
     * Not called yet but by tests. An account's go as it is signed out of ([forgetAccount]).
     */
    fun keepPassages(threadId: String) = writing.withLock {
        try {
            val passages = passages()
            messagesOf(threadId)?.let { passages.keep(threadId, it) } ?: passages.forget(threadId)
        } finally {
            if (closed) shut()
        }
    }

    /**
     * Forgets [account]'s passages, as it is signed out of, once it is off Mail's list ([accounts]): at once when they are
     * open, else as they are ([start]). How many messages'.
     */
    fun forgetAccount(account: String): Int = writing.withLock {
        try {
            if (closed) 0 else (state as? State.Ready)?.passages?.forgetAccount(account) ?: 0
        } finally {
            if (closed) shut()
        }
    }

    /**
     * Erases from the disk what the passages forgot before ([Passages.erase]), when they are open: else that is done as
     * they are opened, once owed ([Passages.owe]).
     */
    fun erasePassages() = writing.withLock {
        try {
            if (!closed) (state as? State.Ready)?.passages?.erase()
        } finally {
            if (closed) shut()
        }
    }

    /** The passages kept that hold [words], the best [most] first ([Passages.search]). Throws [NotReady] until ready. */
    fun searchPassages(words: String, most: Int = 10): List<Passage> = passages().search(words, most)

    private fun platform(): AiPlatform = (state as? State.Ready)?.platform ?: throw NotReady(reason ?: "Mail’s AI isn’t ready.")

    private fun passages(): Passages {
        if (closed) throw NotReady("Mail is closing.")
        val ready = state as? State.Ready ?: throw NotReady(reason ?: "Mail’s AI isn’t ready.")
        return ready.passages ?: throw NotReady("Mail’s AI keeps no passages here.")
    }

    /**
     * Closes the platform and the passages, never under a write of them. Mail's quitting has a few seconds (its shutdown
     * hook), so a write in progress (a long [keepPassages], a sign-out's [forgetAccount]) is waited for at most [closeWait]:
     * then that write closes them as it ends ([shut]), and the process may end first, which leaves SQLite's file as its last
     * whole transaction. A bounded wait rather than an interrupt: Drivine's SQLite write isn't cancelled by one, only left
     * in an unknown state.
     */
    override fun close() {
        closed = true
        if (!writing.tryLock(closeWait.toMillis(), TimeUnit.MILLISECONDS)) return
        try {
            shut()
        } finally {
            writing.unlock()
        }
    }

    /** Closes the platform and the passages once, under [writing]. */
    private fun shut() {
        if (shut) return
        shut = true
        (state as? State.Ready)?.let { closeBoth(it.platform, it.passages) }
    }

    /** Closes [passages], then [platform], each whatever the other's closing threw: what stopped the start, if anything, is what is said. */
    private fun closeBoth(platform: AiPlatform, passages: Passages?) {
        passages?.let { runCatching { it.close() } }
        runCatching { platform.close() }
    }
}
