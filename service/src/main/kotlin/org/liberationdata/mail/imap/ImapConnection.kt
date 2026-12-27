package org.liberationdata.mail.imap

import jakarta.mail.AuthenticationFailedException
import jakarta.mail.Folder
import jakarta.mail.FolderClosedException
import jakarta.mail.MessagingException
import jakarta.mail.Session
import jakarta.mail.StoreClosedException
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.imap.IMAPStore
import org.eclipse.angus.mail.util.MailConnectException
import org.liberationdata.mail.store.FolderRole
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Properties
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLException

/** A sign-in the server turned down, or couldn't be reached for: the message says what to do, and never holds the password. */
class ImapSignInException(
    message: String,
    val refused: Boolean,
    /** No password is stored for the account (nothing was sent to the server); [refused] too, so nothing retries it. */
    val noPassword: Boolean = false,
    /** The server answered, but put the sign-in off for now (too many connections, say): not [refused]. */
    val putOff: Boolean = false,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * One account's IMAP server: a connection made on first use and made again when the server drops it. The sync and
 * bodies open folders READ_ONLY (EXAMINE) and fetch with PEEK, so reading never marks mail read on the server; only a
 * change the person makes ([ImapChanges]) opens one read-write ([writable]).
 *
 * The sync opens one folder at a time ([folder], closed after). Bodies and files ([withFolder]) keep a few folders
 * open between fetches, one command at a time on each, so opening a thread doesn't wait for a new connection.
 *
 * What can take minutes, reading a long file ([withFolder]) or sending one up ([upload]), is never on the sync's [store]:
 * Angus closes every folder of a store whose connection has dropped as soon as anything is asked of it, and each close
 * waits for what is going on in that folder, so new mail would wait too (#385, #386). Each has a store of its own, which is no more
 * connections: a folder has one to itself either way.
 */
class ImapConnection(
    val settings: ImapSettings,
    /** Gives the password when a connection is made (and to the outbox, as it sends); kept nowhere else here but in [held]. */
    internal val password: () -> String?,
    private val connectTimeoutMillis: Int = 20_000,
    /**
     * How long an answer is waited for; and how long one write may take (#146), or a line that dies as a message goes up would
     * hold its thread until the system gives up, some 15 minutes. A message is many writes, so a slow line isn't cut off.
     */
    private val readTimeoutMillis: Int = 60_000,
    /**
     * How long a sign-in the server put off isn't asked for again: a batch of bodies would each sign in, one after
     * another, to a server that has just said it has too many connections.
     */
    private val putOffMillis: Long = 10_000,
    /**
     * How long a password turned down for a folder kept open or an upload isn't tried there again. Not for good, as for the
     * account's own connection: that one still works, so nobody is asked to sign in again, and some servers turn down
     * one connection too many in the words of a wrong password: longer, and no mail could be opened meanwhile.
     */
    private val refusedMillis: Long = 300_000,
    /** How long this computer has slept, in milliseconds, from some moment on ([SLEPT]). */
    private val slept: () -> Long = SLEPT,
    /** Where the account is signed in to again, in words. */
    internal val signInPlace: String = "in Settings › Accounts",
    private val log: (String) -> Unit = ::println,
) : AutoCloseable {
    private var store: IMAPStore? = null
    /**
     * Counts what makes the connections made before it not to be trusted (#399): the computer slept, or the server dropped the
     * account's own. Lost without a word, one is only found dead by asking it something and waiting out [readTimeoutMillis].
     */
    private var epoch = 0
    /** [slept] when that was last looked at. */
    private var sleptThen = slept()
    /**
     * The stores folders are open on ([onStore]), and how many; and those of them dropped meanwhile, closed once these are done:
     * closed before, a change would be cut between its COPY and its \Deleted. Both under [inUse]'s own lock, never held for long.
     */
    private val inUse = java.util.IdentityHashMap<IMAPStore, Int>()
    private val leaving = ArrayList<IMAPStore>()
    /**
     * The password [store] was signed in to with, for as long as it is kept: folders kept open sign in with it too, so mail can
     * still be opened once the keyring is locked again. Kept when the computer has slept, for the connection made after: many
     * keyrings lock as it sleeps, and no mail would come in until they are unlocked.
     */
    private var held: String? = null
    private val signIn = SignIn()
    /** Apart from [signIn], as each remembers what the server said to it: turned down here, the account's own connection may still work. */
    private val readers = SignIn(refusedMillis)
    private val uploads = SignIn(refusedMillis)
    /** Whether it is closed for good ([end]): its account signed out of, or signed in to again. */
    @Volatile var ended = false
        private set

    /** The server turned down the password Mail has: nothing more comes in until the account is signed in to again. */
    val refused: Boolean get() = signIn.refusedPassword != null
    /** Folders kept open for bodies and files, each the one folder of its own store, least recently used first. */
    private val open = LinkedHashMap<String, IMAPFolder>(4, 0.75f, true)
    /** The [epoch] each of [open] was opened in. */
    private val openedIn = java.util.WeakHashMap<IMAPFolder, Int>()
    private val uses = java.util.IdentityHashMap<IMAPFolder, Int>()
    /** Whose turn it is in each folder kept open ([withFolder]): under its own lock, never held for long. */
    private val turns = java.util.WeakHashMap<IMAPFolder, FolderTurns>()

    private val protocol = if (settings.imapSecurity == Security.SSL) "imaps" else "imap"

    private fun session(): Session {
        val p = Properties()
        val k = "mail.$protocol"
        p["mail.store.protocol"] = protocol
        p["$k.host"] = settings.imapHost
        p["$k.port"] = settings.imapPort.toString()
        p["$k.connectiontimeout"] = connectTimeoutMillis.toString()
        p["$k.timeout"] = readTimeoutMillis.toString()
        p["$k.writetimeout"] = readTimeoutMillis.toString()
        p["$k.executor.writetimeout"] = WRITE_LIMIT
        // A message bigger than this is written to the server as it is read (an APPEND with files), not held whole first.
        p["$k.appendbuffersize"] = (64 * 1024).toString()
        // Reading never sets \Seen: bodies are fetched with BODY.PEEK.
        p["$k.peek"] = "true"
        if (settings.imapSecurity == Security.SSL) p["$k.ssl.checkserveridentity"] = "true"
        if (settings.imapSecurity == Security.STARTTLS) {
            p["$k.starttls.enable"] = "true"
            p["$k.starttls.required"] = "true"
            p["$k.ssl.checkserveridentity"] = "true"
        }
        return Session.getInstance(p)
    }

    /** Makes stores, connected, and remembers what the server said to that: a password turned down for [refusedFor] milliseconds, or for good. */
    private inner class SignIn(private val refusedFor: Long? = null) {
        /** A hash of the password the server last turned down, if it did. */
        @Volatile var refusedPassword: Int? = null
            private set
        /** When that was (System.nanoTime). */
        private var refusedAt = 0L
        /** The server's last putting off of a sign-in, and when (System.nanoTime). */
        private var putOff: Pair<ImapSignInException, Long>? = null

        @Synchronized
        fun connect(password: () -> String? = this@ImapConnection.password): IMAPStore {
            if (ended) throw ImapSignInException("Mail has signed out of ${settings.username}, or signed in to it again.", refused = false)
            val s = session().getStore(protocol) as IMAPStore
            val pw = password() ?: throw ImapSignInException("Mail has no password for ${settings.username}. Sign in to it again $signInPlace.", refused = true, noPassword = true)
            // A password the server turned down isn't tried again every round (servers lock accounts that keep failing):
            // only a new one, from signing in again.
            val tried = pw.hashCode()
            // One the account's own connection was turned down with isn't tried for the others either.
            val again = refusedFor != null && System.nanoTime() - refusedAt >= refusedFor * 1_000_000
            if (tried == signIn.refusedPassword || (tried == refusedPassword && !again)) throw ImapSignInException(REFUSED_AGAIN.format(Presets.label(settings), signInPlace), refused = true)
            putOff?.let { (why, at) -> if (System.nanoTime() - at < putOffMillis * 1_000_000) throw why }
            try {
                s.connect(settings.imapHost, settings.imapPort, settings.username, pw)
            } catch (e: MessagingException) {
                val why = explain(e, settings)
                if (why.refused) {
                    refusedPassword = tried
                    refusedAt = System.nanoTime()
                } else if (why.putOff) putOff = why to System.nanoTime()
                throw why
            }
            return s
        }
    }

    /** The store, connected: made now if there is none or the server dropped it. Nothing long is ever done in a folder of it. */
    @Synchronized
    fun store(): IMAPStore {
        lookForSleep()
        store?.let {
            if (!ended && it.isConnected) return it
            // Those of the folders kept open are most likely gone with it.
            epoch++
            closeStore()
        }
        // Held still with no store: from before a sleep.
        var asked = held
        return try {
            signIn.connect { asked ?: password().also { asked = it } }.also {
                store = it
                held = asked
            }
        } catch (e: ImapSignInException) {
            if (e.refused) held = null
            throw e
        }
    }

    /** The computer slept since this was last asked: no connection from before is asked whether it still works, or waited for. */
    @Synchronized
    private fun lookForSleep() {
        val now = slept()
        if (now - sleptThen >= SLEPT_MILLIS) {
            epoch++
            store?.let { old -> if (!synchronized(inUse) { old in inUse && leaving.add(old) }) aside { old.close() } }
            store = null
        }
        sleptThen = now
    }

    /** [block] on [store], which isn't closed for a sleep noticed meanwhile until [block] is done with it. */
    private fun <T> onStore(block: (IMAPStore) -> T): T {
        val on = synchronized(this) { store().also { synchronized(inUse) { inUse.merge(it, 1, Int::plus) } } }
        try {
            return block(on)
        } finally {
            val last = synchronized(inUse) { inUse.computeIfPresent(on) { _, n -> (n - 1).takeIf { it > 0 } } == null && leaving.remove(on) }
            if (last) aside { on.close() }
        }
    }

    /** [block], closing what may be dead or in use still, on a thread of its own: it can take [readTimeoutMillis], or as long as what is read there. */
    private fun aside(block: () -> Unit) {
        Thread.ofPlatform().daemon().name("imap close").start { runCatching(block) }
    }

    /**
     * Held by a change ([ImapChanges]) while it writes to the server and the store, and by the sync while it compares a
     * folder with what is stored: so the sync never sees a message moved on the server but not yet in the store (it
     * would drop it, and the thread would vanish until the next round brought it back under a new id).
     */
    val changing = ReentrantLock()
    /** Counts the changes made: a sync round that sees it move reads what is stored again. */
    val changesMade = AtomicLong()

    /** [name] opened read-only for [block], then closed. */
    fun <T> folder(name: String, block: (IMAPFolder) -> T): T = onStore { opened(name, Folder.READ_ONLY, block, it) }

    /**
     * [name] opened read-write (SELECT) for [block], then closed without expunging: only changes ([ImapChanges]) open
     * a folder this way.
     */
    fun <T> writable(name: String, block: (IMAPFolder) -> T): T = onStore { opened(name, Folder.READ_WRITE, block, it) }

    /**
     * [name] opened ([mode]) for [block], an APPEND that can take minutes (one with files), on a connection signed in to for
     * it alone and then closed: whatever becomes of the others, nothing of the account waits for it. Not cut off by [end].
     */
    fun <T> upload(name: String, mode: Int = Folder.READ_ONLY, block: (IMAPFolder) -> T): T {
        val own = uploads.connect()
        return try {
            opened(name, mode, block, own)
        } finally {
            runCatching { own.close() }
        }
    }

    private fun <T> opened(name: String, mode: Int, block: (IMAPFolder) -> T, on: IMAPStore): T {
        val f = on.getFolder(name) as IMAPFolder
        f.open(mode)
        try {
            return block(f)
        } finally {
            // close(false): Angus leaves with UNSELECT (or EXAMINE, then CLOSE), so nothing marked \Deleted is expunged.
            runCatching { if (f.isOpen) f.close(false) }
        }
    }

    /** Whether the server offers [extension] (MOVE, UIDPLUS…), as its CAPABILITY says. */
    fun offers(extension: String): Boolean = store().hasCapability(extension)

    /**
     * [block] on [name] kept open between calls (one at a time on it, [FolderTurns]); a folder dropped by the server is opened
     * again and [block] tried once more. So is one another thread closed ([shut]) before [block] had its turn on it, or
     * while it gave way ([giveWay]). [messages]: how many [block] reads, for [used].
     *
     * [urgent]: whether someone waits for it, asked as it waits, since they may come to: such a read goes before the
     * background's in that folder (#672). [what] and [role]: what it is and where, by kind, for the log of one that waited
     * long ([SLOW_TURN_MILLIS]); never the folder's own name, which may be the person's.
     *
     * Nothing of the store is taken in [block], nor while a turn is waited for ([org.liberationdata.mail.store.MailStore.alone]: an IMAP connection's lock
     * is taken before the store's, never inside).
     */
    fun <T> withFolder(
        name: String,
        messages: Int = 1,
        what: String = "read",
        role: FolderRole? = null,
        urgent: () -> Boolean = NOT_URGENT,
        block: (IMAPFolder) -> T,
    ): T {
        var tries = 0
        for (attempt in 0..3) {
            val f = openFolder(name, urgent)
            try {
                return turnsOf(f).run(what, urgent, waited = { millis, behind -> if (millis >= SLOW_TURN_MILLIS) slowTurn(what, role, millis, behind) }) {
                    // Looked at only here: isOpen waits for what is being read in the folder, which nothing may do under
                    // this connection's lock ([shut]).
                    if (!f.isOpen) throw FolderClosedException(f, "closed before its turn")
                    tries++
                    block(f)
                }.also { used(name, f, messages, urgent) }
            } catch (e: MessagingException) {
                if (attempt == 3 || tries == 2 || !(e is FolderClosedException || e is StoreClosedException || !f.isOpen)) throw e
                synchronized(this) {
                    uses.remove(f)
                    if (open[name] === f) open.remove(name)
                }
                shut(f, urgent)
            }
        }
        error("unreachable")
    }

    /**
     * Inside [withFolder]'s block on [f], between the parts of a long read (a large file): a read that isn't urgent lets an
     * urgent one waiting for [f] go first, then goes on. [f] closed meanwhile, a [FolderClosedException]: [withFolder]
     * tries the read again in [f] opened afresh.
     */
    fun giveWay(f: IMAPFolder) {
        if (turnsOf(f).giveWay() && !f.isOpen) throw FolderClosedException(f, "closed while it gave way")
    }

    private fun turnsOf(f: IMAPFolder): FolderTurns = synchronized(turns) { turns.getOrPut(f) { FolderTurns() } }

    /** An urgent read waited long for its turn: what, where by role, how long and behind what, by kind; no address, no folder's name. */
    private fun slowTurn(what: String, role: FolderRole?, millis: Long, behind: Map<String, Int>) {
        val place = role?.let { ROLE_WORDS[it] } ?: "a folder"
        val before = behind.entries.joinToString(", ") { (kind, n) -> "$kind ×$n" }.ifEmpty { "nothing" }
        log("IMAP: an urgent $what waited $millis ms for its turn in $place, behind $before")
    }

    /**
     * Counts the [messages] read in a kept folder, and closes it after [REOPEN_AFTER]: an open folder keeps every message read in
     * it, so one opened again now and then holds no more than that. Closed urgent as [urgent] says, as in [shut].
     */
    private fun used(name: String, f: IMAPFolder, messages: Int, urgent: () -> Boolean) {
        synchronized(this) {
            // Kept no longer: who took it out closes it.
            if (open[name] !== f) return
            val n = (uses[f] ?: 0) + messages
            if (n < REOPEN_AFTER) {
                uses[f] = n
                return
            }
            uses.remove(f)
            open.remove(name)
        }
        shut(f, urgent)
    }

    /**
     * Closes a folder kept open no longer, and its store, once what is being read in it is, or gives way ([giveWay]). In its
     * turn, urgent as [urgent] says: a read someone waits for that closes one to open it afresh, or to make way for another,
     * doesn't wait for all of a large file the background reads there (which is read again in the folder opened afresh).
     * Never under this connection's lock, which a sync round takes: new mail would wait for a long file (#376).
     */
    private fun shut(f: IMAPFolder, urgent: () -> Boolean = NOT_URGENT) {
        // Interrupted as it waits its turn (its thread told to stop), it still closes the store, and its thread is told again.
        runCatching { turnsOf(f).run("close", urgent) { f.close(false) } }.onFailure { if (it is InterruptedException) Thread.currentThread().interrupt() }
        runCatching { f.store.close() }
    }

    /** [name], if kept open, closed: the next [withFolder] opens it afresh, with what the server holds now. [urgent]: as [withFolder]'s. */
    fun reopen(name: String, urgent: () -> Boolean = NOT_URGENT) {
        synchronized(this) { open.remove(name)?.also { uses.remove(it) } }?.let { shut(it, urgent) }
    }

    private fun openFolder(name: String, urgent: () -> Boolean): IMAPFolder {
        val old = ArrayList<IMAPFolder>()
        return openFolder(name, old).also { old.forEach { shut(it, urgent) } }
    }

    /** [name], opened unless it is kept (the server may have dropped it since), and in [old] those it takes the place of, to be closed. */
    @Synchronized
    private fun openFolder(name: String, old: MutableList<IMAPFolder>): IMAPFolder {
        lookForSleep()
        // Dropped, not closed: they aren't asked, and what is still read there finds out by itself. All of them, not [name]
        // alone: one making way for it below would be closed, and waited for.
        for ((stale, f) in open.filterValues { openedIn[it] != epoch }) {
            open.remove(stale)
            uses.remove(f)
            aside {
                f.forceClose()
                f.store.close()
            }
        }
        open[name]?.let { return it }
        val own = readers.connect { held ?: password() }
        val f = try {
            (own.getFolder(name) as IMAPFolder).apply { open(Folder.READ_ONLY) }
        } catch (e: Exception) {
            runCatching { own.close() }
            throw e
        }
        open[name] = f
        openedIn[f] = epoch
        // At most two kept open: servers limit connections, and the sync needs one of its own.
        while (open.size > 2) {
            val (oldest, folder) = open.entries.first()
            open.remove(oldest)
            uses.remove(folder)
            old += folder
        }
        return f
    }

    @Synchronized
    private fun closeStore() {
        runCatching { store?.close() }
        store = null
        held = null
    }

    /** Closes it; the next use connects again. Waits for what is being read or written on it ([upload] aside), however long that takes. */
    override fun close() {
        val kept = synchronized(this) {
            closeStore()
            uses.clear()
            open.values.toList().also { open.clear() }
        }
        synchronized(inUse) { leaving.toList() }.forEach { runCatching { it.close() } }
        kept.forEach(::shut)
    }

    /** [close], for good: what still runs on it ends, and can't connect again with the password of a later sign-in. */
    fun end() {
        ended = true
        close()
    }

    companion object {
        const val REOPEN_AFTER = 500
        /** An urgent read that waits this long for its turn in a folder is logged ([withFolder]). */
        const val SLOW_TURN_MILLIS = 1_000L
        val NOT_URGENT: () -> Boolean = { false }
        /** A folder in the log by its role only. */
        private val ROLE_WORDS = mapOf(
            FolderRole.INBOX to "Inbox", FolderRole.SENT to "Sent", FolderRole.DRAFTS to "Drafts",
            FolderRole.ARCHIVE to "Archive", FolderRole.TRASH to "Trash", FolderRole.JUNK to "Junk",
        )
        /** Closes a connection whose write takes too long. One for all: Angus would otherwise keep a thread for each connection. */
        private val WRITE_LIMIT = ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("imap write limit").factory())
            .apply { removeOnCancelPolicy = true }
        /** Asleep for less, the connections most likely still work. */
        const val SLEPT_MILLIS = 10_000L
        /**
         * The clock on the wall goes on while the computer sleeps, and [System.nanoTime] doesn't (Linux, macOS). On Windows both
         * go on, so a sleep isn't noticed there. The clock set forward looks the same as a sleep, and costs a sign-in for each connection.
         */
        private val SLEPT = { System.currentTimeMillis() - System.nanoTime() / 1_000_000 }
        /** RFC 5530's codes for it, and what servers with no code say of too many connections (Gmail's IMAP: `[ALERT] Too many simultaneous connections`; Zoho Mail: `…exceed the maximum number of simultaneous IMAP connections allowed`). */
        private val PUT_OFF = Regex("""^\s*\[(UNAVAILABLE|LIMIT)\b|(too many|maximum number of) (\w+ ){0,2}connections""", RegexOption.IGNORE_CASE)
        const val REFUSED_AGAIN = "%s turned down Mail's password for this account. Sign in to it again %s with a new app password."

        /**
         * Logs in with the first of [candidates] that works, and logs out: the settings that worked. A refusal of
         * every one says what to do (an app password, the address, IMAP access); never with the password, nor the
         * server's own words, which can quote what was sent.
         */
        fun check(candidates: List<ImapSettings>, password: String, timeoutMillis: Int = 20_000): ImapSettings {
            var last: ImapSignInException? = null
            for (s in candidates) {
                val c = ImapConnection(s, { password }, timeoutMillis, timeoutMillis)
                try {
                    c.store()
                    return s
                } catch (e: ImapSignInException) {
                    // A refusal may be the other username or server; a server that can't be reached is said at once,
                    // unless another candidate (Zoho's other server) is left to try.
                    if (last == null || e.refused) last = e
                } finally {
                    c.close()
                }
            }
            throw last ?: ImapSignInException("Mail couldn't sign in.", refused = false)
        }

        /**
         * A login's failure in words for the person, by its kind only. [host] and [port]: the server tried, the IMAP
         * one unless the outbox's SMTP one is named.
         */
        fun explain(e: Exception, s: ImapSettings, host: String = s.imapHost, port: Int = s.imapPort): ImapSignInException {
            val causes = generateSequence<Throwable>(e) { it.cause }.take(6).toList()
            val who = Presets.label(s)
            return when {
                // The server couldn't check it for now, or has too many connections: neither says anything of the password.
                e is AuthenticationFailedException && PUT_OFF.containsMatchIn(e.message.orEmpty()) ->
                    ImapSignInException("$who couldn't check Mail's sign-in just now. Try again in a moment.", refused = false, putOff = true)
                e is AuthenticationFailedException -> ImapSignInException(
                    when (s.service) {
                        Presets.ICLOUD -> "iCloud Mail turned down the address and password. Use an app-specific password made at account.apple.com (Sign-In and Security › App-Specific Passwords), not your Apple Account password, and check the address."
                        Presets.ZOHO -> "Zoho Mail turned down the address and password. Check that IMAP access is on in Zoho Mail's settings (Mail Accounts › IMAP), and with two-factor authentication use an app password from accounts.${Presets.zoho(s.region)} (Security › App Passwords). Check the address and data centre too."
                        else -> "$who turned down the username and password. Check them; if the account uses two-factor authentication, make an app password for Mail."
                    },
                    refused = true,
                )
                causes.any { it is UnknownHostException } -> ImapSignInException("Mail couldn't find the server $host. Check its name and your internet connection.", refused = false)
                causes.any { it is SSLException } -> ImapSignInException("Mail couldn't make a secure connection to $host. Check the server's name and port, and how it is secured.", refused = false)
                causes.any { it is SocketTimeoutException } -> ImapSignInException("$host didn't answer in time. Check your internet connection and try again.", refused = false)
                e is MailConnectException || causes.any { it is ConnectException } ->
                    ImapSignInException("Mail couldn't connect to $host on port $port. Check the server's name and port, and your internet connection.", refused = false)
                else -> ImapSignInException("$who didn't let Mail sign in. Check the settings and try again.", refused = false, cause = e)
            }
        }
    }
}
