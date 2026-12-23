package org.liberationdata.mail.imap

import org.liberationdata.mail.accounts.KeyringNotOpenException
import jakarta.mail.Folder
import jakarta.mail.event.MessageChangedListener
import jakarta.mail.event.MessageCountEvent
import jakarta.mail.event.MessageCountListener
import org.eclipse.angus.mail.imap.IMAPFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Push for an IMAP account (milestone D): a connection of its own that only waits in IDLE (RFC 2177) on the Inbox,
 * opened read-only (EXAMINE), and wakes the account's sync ([wake]) when the server says something changed there: new
 * mail (EXISTS), mail gone (EXPUNGE) or flags changed (FETCH). The sync stays the one that reads and stores; IDLE only
 * says when. A burst of changes wakes it once ([debounceMillis]).
 *
 * Never on the account's shared [ImapConnection]: a connection in IDLE can do nothing else. A server that doesn't offer
 * IDLE gets nothing more: its mail comes with the sync's rounds, as before.
 *
 * IDLE is ended and begun again every [renewMillis] (servers may drop a connection idle for 30 minutes), which also
 * finds a connection that died silently: the DONE goes unanswered, and the read timeout ends it. A dropped
 * connection is made again after a wait that doubles from [firstRetryMillis] to [lastRetryMillis], and the sync woken
 * once it is back (mail may have come meanwhile). A password the server turns down, or none stored, stops it until the
 * account is signed in to again (which starts a new one); nothing is logged of the password or the server's words.
 */
class ImapIdle(
    /** The idle connection: its own, with the account's settings and password, and a read timeout of [READ_TIMEOUT_MILLIS]. */
    private val connection: ImapConnection,
    private val wake: () -> Unit,
    private val log: (String) -> Unit = {},
    private val renewMillis: Long = RENEW_MILLIS,
    private val debounceMillis: Long = 1_000,
    private val firstRetryMillis: Long = 1_000,
    private val lastRetryMillis: Long = 300_000,
    /** How long a connection must have lasted for the next drop to be retried from [firstRetryMillis] again. */
    private val steadyMillis: Long = 60_000,
    /** Whether the server offers IDLE: its CAPABILITY. A seam for tests (GreenMail always offers it). */
    private val offersIdle: (ImapConnection) -> Boolean = { it.offers("IDLE") },
    /** Waited in when the keyring doesn't give the password, until it does, or the stop check says so. */
    private val waitForKeyring: (stop: () -> Boolean) -> Unit = {},
) {
    private val name = connection.settings.username
    @Volatile private var stopped = false
    private val stopSignal = CountDownLatch(1)
    private val pending = AtomicBoolean(false)
    /** Wakes the sync after [debounceMillis] and ends IDLE to renew it; one daemon thread. */
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "idle timer $name").apply { isDaemon = true } }
    private var thread: Thread? = null

    /** Why it ended, when it has: no IDLE offered (no-idle), the password turned down (refused), none stored (no-password), or stopped. */
    @Volatile var ended: String? = null
        private set

    /** How many times IDLE has been begun: once per connection, and again at each renewal. */
    @Volatile var idles = 0
        private set

    /** Whether its thread is still at work (waiting in IDLE, connecting, or waiting to connect again). */
    val running: Boolean get() = thread?.isAlive == true

    fun start() {
        check(thread == null) { "started already" }
        thread = Thread(::loop, "idle $name").apply { isDaemon = true; start() }
    }

    /**
     * Stops waiting, without waiting itself: the connection is closed on a thread of its own (a dead one can take its
     * read timeout to close), and the idle thread ends once IDLE does. [join] waits for it.
     */
    fun stop() {
        stopped = true
        stopSignal.countDown()
        timer.shutdownNow()
        Thread({ runCatching(connection::close) }, "idle close $name").apply { isDaemon = true }.start()
    }

    /** Waits up to [millis] for its thread to end; whether it has. */
    fun join(millis: Long): Boolean {
        thread?.join(maxOf(1, millis))
        return !running
    }

    private fun changed() {
        if (stopped || !pending.compareAndSet(false, true)) return
        runCatching {
            timer.schedule({
                pending.set(false)
                if (!stopped) wake()
            }, debounceMillis, TimeUnit.MILLISECONDS)
        }.onFailure { pending.set(false) }
    }

    private val listener = object : MessageCountListener {
        override fun messagesAdded(e: MessageCountEvent) = changed()
        override fun messagesRemoved(e: MessageCountEvent) = changed()
    }
    private val flags = MessageChangedListener { changed() }

    private fun loop() {
        var retry = firstRetryMillis
        var connectedBefore = false
        try {
            while (!stopped) {
                val since = System.currentTimeMillis()
                try {
                    if (!idleOnce(reconnected = connectedBefore) { connectedBefore = true }) return
                } catch (e: ImapSignInException) {
                    if (e.noPassword) {
                        ended = "no-password"
                        if (!stopped) log("Stopped waiting for new mail for $name: Mail has no password stored for it. Sign in to it again ${connection.signInPlace}.")
                        return
                    }
                    if (e.refused) {
                        ended = "refused"
                        if (!stopped) log("Stopped waiting for new mail for $name: the server turned down the password. Sign in to it again ${connection.signInPlace}.")
                        return
                    }
                    if (!stopped) log("Couldn't wait for new mail for $name; trying again in ${retry / 1000.0} s")
                } catch (_: KeyringNotOpenException) {
                    waitForKeyring { stopped }
                    retry = firstRetryMillis
                } catch (e: Exception) {
                    // Only the kind: a server's words can quote what was sent.
                    if (!stopped) log("Waiting for new mail for $name stopped (${e.javaClass.simpleName}); trying again in ${retry / 1000.0} s")
                } finally {
                    runCatching(connection::close)
                }
                if (stopped) break
                if (connectedBefore && System.currentTimeMillis() - since >= steadyMillis) retry = firstRetryMillis
                stopSignal.await(retry, TimeUnit.MILLISECONDS)
                retry = minOf(retry * 2, lastRetryMillis)
            }
        } finally {
            if (ended == null) ended = "stopped"
        }
    }

    /**
     * One connection: the Inbox examined, then IDLE until the connection ends (an exception) or [stopped]. False when
     * the server doesn't offer IDLE, so nothing should be tried again.
     */
    private fun idleOnce(reconnected: Boolean, connected: () -> Unit): Boolean {
        connection.store()
        if (!offersIdle(connection)) {
            ended = "no-idle"
            log("${Presets.label(connection.settings)} doesn't offer IDLE: new mail for $name comes with the sync every few minutes")
            return false
        }
        val inbox = connection.store().getFolder("INBOX") as IMAPFolder
        inbox.addMessageCountListener(listener)
        inbox.addMessageChangedListener(flags)
        inbox.open(Folder.READ_ONLY)
        connected()
        // Back after a drop: whatever came meanwhile is synced now, not at the next round.
        if (reconnected) changed()
        // A server that ends each IDLE at once (or a renewal shorter than QUICK_MILLIS) isn't sent IDLE again at
        // round-trip speed: after a few quick ones in a row, it waits as a reconnect does, until one lasts.
        var quick = 0
        var wait = firstRetryMillis
        while (!stopped) {
            val began = System.currentTimeMillis()
            val renew: ScheduledFuture<*>? = runCatching {
                timer.schedule({ endIdle(inbox) }, renewMillis, TimeUnit.MILLISECONDS)
            }.getOrNull()
            try {
                if (stopped) break
                idles++
                inbox.idle(false)
            } finally {
                renew?.cancel(false)
            }
            if (!inbox.isOpen) throw jakarta.mail.FolderClosedException(inbox, "closed")
            if (System.currentTimeMillis() - began >= QUICK_MILLIS) {
                quick = 0
                wait = firstRetryMillis
            } else if (++quick >= QUICK_IN_A_ROW) {
                if (quick == QUICK_IN_A_ROW) log("The server keeps ending IDLE at once for $name; waiting between tries")
                stopSignal.await(wait, TimeUnit.MILLISECONDS)
                wait = minOf(wait * 2, lastRetryMillis)
            }
        }
        return true
    }

    /** Ends IDLE (DONE) with a NOOP, which also checks the connection: the idle thread then begins it again. */
    private fun endIdle(inbox: IMAPFolder) {
        runCatching { inbox.doCommand { p -> p.simpleCommand("NOOP", null); null } }
    }

    companion object {
        /**
         * RFC 2177: servers may end IDLE after 30 minutes, so clients renew it within 29. Mail does every 10, so a
         * connection that died silently (a NAT drop: no reset) is found within [RENEW_MILLIS] + [READ_TIMEOUT_MILLIS].
         */
        const val RENEW_MILLIS = 10 * 60_000L

        /**
         * The idle connection's read timeout. Angus ignores one while in IDLE and reads again, so it ends nothing on a
         * live connection; once the renewal has sent DONE, the next one ends a dead connection. Not longer than the
         * renewal: a read restarted by mail just before it would otherwise put that off by a whole timeout.
         */
        const val READ_TIMEOUT_MILLIS = 2 * 60_000

        /** An IDLE that ends sooner than this is a quick one; [QUICK_IN_A_ROW] of them in a row and it waits before the next. */
        const val QUICK_MILLIS = 1_000L
        const val QUICK_IN_A_ROW = 3
    }
}
