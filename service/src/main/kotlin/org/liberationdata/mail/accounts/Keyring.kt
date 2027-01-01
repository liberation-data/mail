package org.liberationdata.mail.accounts

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Whether the sign-ins can be read and written now; [json]: its name in the API. See [Keyring] for what leads where. */
enum class KeyringState(val json: String) {
    /** Where they are kept isn't known yet: only as the service starts. */
    OPENING("opening"),
    /** The keyring that has them doesn't answer: not up yet, or gone. */
    MISSING("missing"),
    LOCKED("locked"),
    OPEN("open"),
}

/** A sign-in was wanted while the keyring couldn't give it: no word on whether there is one. The message says what to do. */
class KeyringNotOpenException(val state: KeyringState) : IllegalStateException(
    when (state) {
        KeyringState.LOCKED -> "Your keyring is locked. Unlock it, then try again."
        KeyringState.MISSING -> "Your keyring isn't answering. Try again in a moment."
        else -> "Mail is still opening your keyring. Try again in a moment."
    },
)

/**
 * Where the sign-ins are kept ([Secrets]), opened while the service already answers, and whether that is locked: one state
 * for every account, and the one place a person is asked to unlock it.
 *
 *            | found unlocked | found locked     | no answer         | a sign-in wanted            | a person's press ([ask])
 *  OPENING   | OPEN           | LOCKED, and the  | as it is; MISSING | refused                     | waits for the start's own
 *            |                | start's one      | after [patience]  |                             | question
 *            |                | question is put  |                   |                             |
 *  MISSING   | OPEN           | LOCKED           | as it is          | refused, or given if it is  | as found; a sign-in is refused
 *            |                |                  |                   | back                        | while an account listed has
 *            |                |                  |                   |                             | its sign-in in a keyring, and
 *            |                |                  |                   |                             | kept in the file once none
 *            |                |                  |                   |                             | does ([settle])
 *  LOCKED    | OPEN           | as it is         | MISSING           | refused, or given if it was | one question, shared by all who
 *            |                |                  |                   | unlocked just now           | ask meanwhile; then as found
 *  OPEN      | (not looked at)| (not looked at)  | (not looked at)   | given; else LOCKED or       | as LOCKED, if it is locked after
 *            |                |                  |                   | MISSING, as it was refused  | all
 *
 * While it isn't OPEN it is looked at every [every], which asks nobody ([SecretService.state] says why it isn't waited
 * for). Locked again later, then, it stays OPEN until a sign-in is wanted: the work goes on with what it holds. Work that
 * was refused one waits in [await]; only presses ask. Each change is told to [changed]. A sign-in it didn't give though it
 * is OPEN (it was slow to answer, or was starting again) changes nothing here: who wanted it asks to be called [later].
 *
 * Nothing is read, written or deleted before the store is chosen ([choose]), and it is chosen once.
 */
class Keyring(
    /** The store; null: the one that has the sign-ins doesn't answer yet. */
    private val choose: () -> Secrets?,
    private val every: Duration = Duration.ofSeconds(2),
    /** How long it may take to come up before it is said to be MISSING: at login it may start after Mail. */
    private val patience: Duration = Duration.ofSeconds(20),
) : Secrets {
    @Volatile private var chosen: Secrets? = null
    @Volatile var state = KeyringState.OPENING
        private set
    private val lock = ReentrantLock()
    private val moved = lock.newCondition()
    private val choosing = Any()
    private var looking = false
    private var asking = false
    /** What [later] is to do, and how often in a row it has been wanted again. */
    private var again: (() -> Unit)? = null
    private var tries = 0
    /** Whether anything waits for it to open ([openSoon]). */
    @Volatile private var watched: () -> Boolean = { true }
    /** The start is over: its question is put, or there is none to put. */
    private val started = CountDownLatch(1)
    /** The thread that looks ([startLooking]), and whether it is to stop ([close]). */
    private var looker: Thread? = null
    @Volatile private var closed = false

    /** Told of each new state, on the thread that found it. OPEN is told with no lock held but the caller's own ([ask]). */
    internal var changed: (KeyringState) -> Unit = {}

    /** Chosen for want of a keyring: a file. */
    internal val isFile get() = chosen is FileSecrets

    /** Whether [later] does anything. */
    internal val rereads get() = chosen?.asksToRead == false

    override val asksToRemove get() = chosen?.asksToRemove == true

    override fun state(): KeyringState = state

    /** Opens it on this thread, where that asks nobody and takes no time: the Keychain, Credential Manager, a file. */
    fun open() {
        if (chosen()) look()
        started.countDown()
    }

    /**
     * Opens it on a thread of its own, and asks for it to be unlocked, once, if it is locked and [wanted]. Once only. While
     * nothing is [watched] for (no account, nothing left to remove from it), it isn't looked at: a press or a sign-in looks.
     */
    fun openSoon(watched: (() -> Boolean)? = null, wanted: () -> Boolean) = lock.withLock {
        this.watched = watched ?: wanted
        startLooking {
            val since = System.nanoTime()
            // Closed ([close]): its interrupt may have ended a call to the keyring here, which says only that none answered.
            while (!closed && !runCatching { chosen() }.getOrDefault(false)) {
                if (System.nanoTime() - since >= patience.toNanos()) {
                    to(KeyringState.MISSING)
                    started.countDown()
                }
                pause()
            }
            if (!closed && look() == KeyringState.LOCKED && wanted()) question()
            started.countDown()
        }
    }

    private fun chosen(): Boolean = synchronized(choosing) {
        if (chosen == null) chosen = choose()
        chosen != null
    }

    /** The one thread that looks, from the first time there is need to. */
    private fun startLooking(first: () -> Unit = {}) {
        if (looking || closed) return
        looking = true
        // Whatever fails in one turn, the next comes: nothing else sees that it was unlocked.
        looker = Thread.ofPlatform().daemon().name("keyring").start {
            runCatching(first)
            started.countDown()
            try {
                while (!closed) {
                    lock.withLock { while (!closed && state == KeyringState.OPEN && again == null) moved.await() }
                    runCatching { if (state == KeyringState.OPEN) tryAgain() else { pause(); if (watched()) look() } }
                }
            } catch (_: InterruptedException) {
                // Closed.
            }
        }
    }

    /**
     * Stops the thread that looks, and waits for it to end: for tests, whose keyrings would otherwise go on looking beside
     * the next (#731). The service's one keyring looks until the service stops. Nothing is looked at after by that thread;
     * a question already put ("keyring question") isn't stopped, and ends as it would ([Secrets.unlock]). Once is enough:
     * called again it does nothing more; called before it ever looked, nothing will look.
     */
    internal fun close() {
        val thread = lock.withLock {
            closed = true
            moved.signalAll()
            looker
        }?.takeIf { it !== Thread.currentThread() } ?: return
        thread.interrupt()
        thread.join(5_000)
    }

    /**
     * [work] is done in a while, on the thread that looks, if it is OPEN still: a sign-in wasn't given though it is. Asked for
     * again by [work] itself, it comes later each time, up to [LONGEST] times [every], as an entry may be damaged for good.
     * Not OPEN by then, it is dropped: opening does it ([changed]). Never where reading may ask the person ([Secrets.asksToRead]).
     */
    fun later(work: () -> Unit) = lock.withLock {
        if (!rereads) return@withLock
        again = work
        startLooking()
        moved.signalAll()
    }

    private fun tryAgain() {
        val work = lock.withLock {
            var left = every.toNanos() * minOf(1L shl minOf(tries, 10), LONGEST)
            while (state == KeyringState.OPEN && left > 0) left = moved.awaitNanos(left)
            val work = again.takeIf { state == KeyringState.OPEN && !closed }
            again = null
            work
        }
        work?.invoke()
        lock.withLock { tries = if (work != null && again != null) tries + 1 else 0 }
    }

    /** Each look at one that isn't there has the bus try to start it: not as often. */
    private fun pause() = Thread.sleep(every.toMillis() * if (state == KeyringState.MISSING) 5 else 1)

    private fun look(): KeyringState = chosen?.let { to(runCatching(it::state).getOrDefault(KeyringState.MISSING)) } ?: state

    private fun to(next: KeyringState): KeyringState {
        lock.withLock {
            if (state == next) return next
            state = next
            moved.signalAll()
            if (next != KeyringState.OPEN) startLooking()
        }
        changed(next)
        return next
    }

    /** Puts the question to the person, unless it is there already or this is [close]d (as a look it didn't end found it locked). */
    private fun question(): Unit = lock.withLock {
        if (asking || closed) return@withLock
        asking = true
        Thread.ofPlatform().daemon().name("keyring question").start {
            try {
                runCatching { chosen?.unlock() }
                look()
            } finally {
                lock.withLock {
                    asking = false
                    moved.signalAll()
                }
            }
        }
    }

    /**
     * A person pressed something that needs it: they are asked to unlock it if it is locked, once, and waited for, [within] at
     * most: the window gives a request a minute. Never with a lock of [Accounts]' held: the accounts start as it opens. Gives the state then.
     */
    fun ask(within: Duration = Duration.ofSeconds(30)): KeyringState {
        val until = System.nanoTime() + within.toNanos()
        if (chosen == null || state == KeyringState.OPENING) started.await(within.toNanos(), TimeUnit.NANOSECONDS)
        if (look() != KeyringState.LOCKED) return state
        question()
        lock.withLock {
            while (asking && state != KeyringState.OPEN) {
                val left = until - System.nanoTime()
                if (left <= 0) break
                moved.awaitNanos(left)
            }
        }
        return state
    }

    /**
     * [ask], for a sign-in about to be kept: with no keyring come up by now, it is chosen again, so a file is taken once no
     * sign-in Mail lists is in a keyring (all signed out of); else the sign-in is refused, never kept in the file.
     */
    fun settle() {
        ask()
        if (chosen == null && chosen()) look()
    }

    /** Waits until it is open, or [stop] says so (looked at every quarter of a second): for work that was refused a sign-in. */
    fun await(stop: () -> Boolean) = lock.withLock {
        while (state != KeyringState.OPEN && !stop()) moved.await(250, TimeUnit.MILLISECONDS)
    }

    private fun store() = chosen ?: throw KeyringNotOpenException(state)

    override fun get(name: String): String? = try {
        store().get(name)
    } catch (e: KeyringNotOpenException) {
        if (chosen != null) to(e.state)
        throw e
    }

    /** [get], for what can do without: locked since it was opened, it stays OPEN. */
    override fun peek(name: String): String? = store().get(name)

    override fun put(name: String, value: String) = (chosen ?: throw SecretNotKeptException(KeyringNotOpenException(state))).put(name, value)
    override fun delete(name: String, ask: Boolean) = store().delete(name, ask)
    override fun check(value: String) {
        chosen?.check(value)
    }

    companion object {
        /** A minute, looked at every 2 s. */
        private const val LONGEST = 30L

        /** [secrets], chosen and opened. */
        fun of(secrets: Secrets): Keyring = secrets as? Keyring ?: Keyring({ secrets }).also { it.open() }
    }
}
