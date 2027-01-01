package org.liberationdata.mail.accounts

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.github.javakeyring.PasswordAccessException
import org.liberationdata.mail.api.FirstPages
import org.liberationdata.mail.contacts.AddressBooks
import org.liberationdata.mail.contacts.CardDavPlace
import org.liberationdata.mail.contacts.ComputerContacts
import org.liberationdata.mail.contacts.GoogleContacts
import org.liberationdata.mail.contacts.PeopleHttp
import org.liberationdata.mail.gmail.FileTokenStore
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.drafts.CopyState
import org.liberationdata.mail.drafts.DraftUploader
import org.liberationdata.mail.gmail.GmailDrafts
import org.liberationdata.mail.gmail.GmailOutbox
import org.liberationdata.mail.gmail.OwnReplies
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Look
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.graph.GraphClient
import org.liberationdata.mail.graph.GraphContent
import org.liberationdata.mail.graph.GraphNames
import org.liberationdata.mail.graph.GraphSync
import org.liberationdata.mail.graph.GraphChanges
import org.liberationdata.mail.graph.GraphDrafts
import org.liberationdata.mail.graph.GraphOutbox
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.OtherAddresses
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.ThreadChanger
import org.liberationdata.mail.gmail.ThreadChanges
import org.liberationdata.mail.gmail.TokenStore
import org.liberationdata.mail.imap.ImapAddressesAgain
import org.liberationdata.mail.imap.ImapChanges
import org.liberationdata.mail.imap.ImapDrafts
import org.liberationdata.mail.imap.ImapConnection
import org.liberationdata.mail.imap.ImapContent
import org.liberationdata.mail.imap.ImapIdle
import org.liberationdata.mail.imap.ImapNames
import org.liberationdata.mail.imap.ImapOutbox
import org.liberationdata.mail.imap.ImapRequest
import org.liberationdata.mail.imap.ImapSettings
import org.liberationdata.mail.imap.ImapSettingsException
import org.liberationdata.mail.imap.ImapSignInException
import org.liberationdata.mail.imap.ImapSync
import org.liberationdata.mail.imap.Presets
import org.liberationdata.mail.pictures.CrlFetcher
import org.liberationdata.mail.pictures.Crls
import org.liberationdata.mail.pictures.MarkCertificates
import org.liberationdata.mail.pictures.MarkFetcher
import org.liberationdata.mail.pictures.PictureSource
import org.liberationdata.mail.pictures.SenderPictures
import org.liberationdata.mail.pictures.TxtResolver
import org.liberationdata.mail.pictures.WebPictures
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.FileSweep
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.QuietMoved
import org.liberationdata.mail.store.QuietRule
import org.liberationdata.mail.store.QuietRuleList
import org.liberationdata.mail.store.OutgoingFiles
import org.liberationdata.mail.store.SendNode
import org.liberationdata.mail.store.OwnerOnly
import org.liberationdata.mail.sync.ContentFetcher
import org.liberationdata.mail.sync.ForgetContent
import org.liberationdata.mail.sync.GmailContent
import org.liberationdata.mail.sync.GmailNames
import org.liberationdata.mail.sync.Looks
import org.liberationdata.mail.sync.MailSync
import org.liberationdata.mail.sync.NamesAgain
import org.liberationdata.mail.sync.NewMail
import org.liberationdata.mail.sync.QuietAtGmail
import org.liberationdata.mail.sync.HeadersAgain
import org.liberationdata.mail.sync.SendersAgain
import org.liberationdata.mail.sync.SyncEngine
import org.liberationdata.mail.sync.SyncProblem
import org.liberationdata.mail.sync.SyncStoppedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.withLock

/**
 * An account as Mail keeps it, apart from its mail: its address, the name it sends as when it has one of its own (else
 * the one name in [PreferenceValues.name]), and whose it is: Gmail's API, an IMAP server with its settings, or
 * Microsoft Graph. A list written before IMAP has no provider: those are Gmail's.
 */
data class AccountEntry(
    val email: String,
    val name: String? = null,
    /** gmail, imap or microsoft. */
    val provider: String = "gmail",
    /** An IMAP account's servers and username; null for Gmail's and Microsoft's, and for an IMAP one whose servers were lost with the list ([serversLost]). */
    val imap: ImapSettings? = null,
    /** Its other addresses, the person's own too (#275), lower case: as its provider last gave them ([Accounts.learnAliases]), or an IMAP account's as the person set them ([Accounts.setAliases]). */
    val aliases: List<String> = emptyList(),
    /** Someone else's addresses it may send as (Gmail's send-as addresses not treated as aliases), lower case: offered in From, never the person's own. */
    val sendsAs: List<String> = emptyList(),
    /** GNOME's own id for an IMAP account added from its Online Accounts (#308): its password is asked of GNOME at each sign-in, and never kept here. Written only when set, as a Mail from before can't read a list that has it. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val gnome: String? = null,
    /** What the app calls it ([named]), where another account had its address as it was added ([with]); null: its address. Written only when set, as [gnome] is. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val handle: String? = null,
)

/** The account's id in the store: `gmail:<address>`, `imap:<address>` or `microsoft:<address>`. */
val AccountEntry.id: String get() = Ids.account(email, provider)

/**
 * What the app and the service call the account between them, in a draft, the Outbox, a route and the sidebar (#840): its
 * address, unless another account of that address has that; then `<address>/<provider>`, which no address is, as a domain
 * has no slash. It stays the same for as long as the account is listed, whatever others come and go, and never says another's.
 */
val AccountEntry.named: String get() = handle ?: email

/** The list with [entry] added, under a name no other on it has ([named]); as it is when it has that account already. */
internal fun List<AccountEntry>.with(entry: AccountEntry): List<AccountEntry> =
    if (any { it.id == entry.id }) this
    else this + entry.copy(handle = if (any { it.named == entry.email }) "${entry.email}/${entry.provider}" else null)

/**
 * An IMAP account listed again from the store, which doesn't have its servers ([Accounts.migrate]): there is nothing to
 * connect to, so it is signed out whatever the keyring has, until it is signed in to again.
 */
internal val AccountEntry.serversLost: Boolean get() = provider == "imap" && imap == null

/**
 * The keyring entry holding the account's sign-in: a Gmail account's under its address (as always), an IMAP account's
 * password under `imap:<address>`, a Microsoft account's refresh token under `microsoft:<address>`, so none is ever
 * read as another.
 */
val AccountEntry.secretName: String get() = if (provider == "gmail") email else "$provider:$email"

/**
 * The accounts Mail is signed in to, in order, with their names: `accounts.json` beside the store, owner-only. The
 * keyring holds each one's sign-in but can't list them, so this is the list. Names live here, not on the store's
 * account, which the sync rewrites as it runs.
 */
class AccountList(private val file: Path) {
    private val json = jacksonObjectMapper()

    /** The list until there is one written: what [Accounts.migrate] found, while it waits for the keyring. */
    @Volatile internal var expected: List<AccountEntry> = emptyList()

    /** The accounts' ids as last read or saved, for a log line, which may wait on nothing ([org.liberationdata.mail.LogNames]). */
    @Volatile var known: List<String> = emptyList()
        private set

    /** What the app calls each ([AccountEntry.named]), by its id, as last read or saved: asked for with every thread sent to it. */
    @Volatile var handles: Map<String, String> = emptyMap()
        private set

    private fun noted(entries: List<AccountEntry>) {
        known = entries.map { it.id }
        handles = entries.associate { it.id to it.named }
    }

    @Synchronized
    fun all(): List<AccountEntry> = (if (Files.isRegularFile(file)) json.readValue<List<AccountEntry>>(file.toFile()) else expected).also(::noted)

    fun exists() = Files.isRegularFile(file)

    @Synchronized
    fun save(entries: List<AccountEntry>) {
        writeOwnerOnly(file, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(entries))
        noted(entries)
    }

    @Synchronized
    fun update(change: (List<AccountEntry>) -> List<AccountEntry>) = save(change(all()))
}

/** Whether the accounts' sign-ins aren't in [file]: they are in a keyring, then ([openSecrets]). */
fun AccountList.elsewhere(file: Secrets): Boolean = exists() && all().filter { it.gnome == null }.let { them -> them.isNotEmpty() && them.none { file.get(it.secretName) != null } }

/** A name as it is kept: on one line (no header can be slipped in after it), at most 200 characters; blank is none. */
internal fun oneLineName(name: String?): String? = name?.replace(Regex("\\s+"), " ")?.trim()?.take(200)?.ifEmpty { null }

/** Writes [bytes] to [file] whole or not at all (a temporary file beside it, moved over it), readable only by the user. */
internal fun writeOwnerOnly(file: Path, bytes: ByteArray) = OwnerOnly.write(file, bytes)

/**
 * One signed-in account at work: its sync, content fetch, outbox and changes, the sync and fetch each on a thread of
 * its own (and older mail's names, [NamesAgain], until they are read). Gmail's are [SyncEngine], [GmailContent], [GmailOutbox] and [ThreadChanges]; an IMAP account's are
 * [ImapSync], [ImapContent], [ImapOutbox] (SMTP, and the copy in Sent) and [ImapChanges]; a Microsoft account's
 * [GraphSync], [GraphContent], [GraphOutbox] (sendMail, filed in Sent Items by Graph) and [GraphChanges].
 */
class AccountRun(
    val id: String,
    val email: String,
    val engine: MailSync,
    val content: ContentFetcher,
    val outbox: Outbox,
    val changes: ThreadChanger,
    private val syncNow: LinkedBlockingQueue<Unit>,
    private val everyMillis: Long,
    private val log: (String) -> Unit,
    /** Waited for as it stops, [millis] at most: an IMAP account's copies on their way to Sent made, those of messages still being sent too when it is [signedOut] of ([ImapOutbox.finish]). */
    private val finish: (millis: Long, signedOut: Boolean) -> Unit = { _, _ -> },
    /** Before signing out: an IMAP account's copies in Sent left unmade are made, [millis] at most ([ImapOutbox.fileBefore]). */
    internal val fileCopies: (millis: Long) -> Unit = {},
    /** Run then: its connection closed, for good. */
    private val onStop: () -> Unit = {},
    /** Whether the provider turned its sign-in down: an IMAP server refusing the password Mail has. */
    val refused: () -> Boolean = { false },
    /** Whether the provider turned its sign-in down for sending only: an SMTP server refusing the password Mail has. */
    val sendRefused: () -> Boolean = { false },
    /** An IMAP account's push: IDLE on the Inbox, waking the sync at once ([ImapIdle]); null for Gmail. */
    internal val idle: ImapIdle? = null,
    /**
     * Run on the sync's thread after each round that worked. Gmail's: senders' pictures looked up
     * ([SenderPictures.refresh]), after its aliases, as a Microsoft account's ([Accounts.learnAliases]); an IMAP account's mail never has a DMARC domain to look one up for
     * ([org.liberationdata.mail.store.MessageNode.dmarcDomain]). An IMAP account's: copies in Sent left unmade ([ImapOutbox.fileWaiting]).
     */
    internal val afterSync: ((stop: () -> Boolean) -> Unit)? = null,
    /** Run on it too after each look for new mail in a first sync, which may go on for long: its aliases learned ([Accounts.learnAliases]). */
    private val afterLook: ((stop: () -> Boolean) -> Unit)? = null,
    /**
     * Waited on by its sync and content fetch before their first round: at start, until the window's first pages are
     * out ([FirstPages.await]), so they don't compete with them. Returns at once when the stop check says so.
     */
    private val startAfter: (stop: () -> Boolean) -> Unit = {},
    /** Keeps its drafts' copies in the account's own Drafts (#43); started with the sync. */
    val drafts: DraftUploader? = null,
    /** Told of each round that worked: what is received from then on is new mail ([NewMail]). */
    private val newMail: NewMail? = null,
    /** Told after a round when [state] is no longer what it was after the one before. */
    private val stateChanged: () -> Unit = {},
    /** A Gmail account's access to Google, for its contacts; null for an IMAP account. */
    internal val google: OAuthToken? = null,
    /** Waited in when the keyring doesn't give its sign-in, until it does, or the stop check says so ([Keyring.await]). */
    private val waitForKeyring: (stop: () -> Boolean) -> Unit = {},
    /** Older mail's To and Cc read again for the names in them, on a thread of its own while the sync rests. */
    private val names: NamesAgain? = null,
    /** A Gmail account's older mail, its sender checked again, or an IMAP one's, its addresses read again, on threads of its own: while the sync rests, and as it is opened. */
    private val senders: HeadersAgain<*>? = null,
    /** A Gmail account's: its mail filed there by the rules over Quiet (#428), on a thread of its own while the sync rests. */
    internal val quiet: QuietAtGmail? = null,
) {
    @Volatile var stopped = false
        private set
    private val threads = mutableListOf<Thread>()

    /** Sync rounds begun and ended, a first sync's looks for new mail counted too: how [checked] knows the round asked for. Only the sync's thread writes them. */
    @Volatile private var begun = 0
    @Volatile private var ended = 0
    /** Whether the sync waits for its next round, the last having worked, with nobody asking for one yet: what [names] and [senders] go by. */
    @Volatile private var resting = false
    /** Why the last round failed; null when it worked, and while one runs. */
    @Volatile private var problem: SyncProblem? = null
    /** The [state] of a sign-in the last round to say found ended: refused (Gmail's too), or signed-out with no password kept. Kept while the next one runs. */
    @Volatile private var signInEnded: String? = null

    /** Whether its provider takes the sign-in Mail has, as the API says it ([AccountView]): signed-in, signed-out, refused or send-refused. */
    val state: String get() = when {
        refused() -> "refused"
        signInEnded != null -> signInEnded!!
        sendRefused() -> "send-refused"
        else -> "signed-in"
    }

    /** [state] as last told ([tellState]). Only the sync's thread uses it. */
    private var told = state

    private fun tellState() {
        val now = state
        if (now == told) return
        told = now
        stateChanged()
    }

    /** When the last round, or look, began: by the clock, and by [System.nanoTime]. */
    private var startedAt = 0L
    @Volatile private var startedNanos = 0L

    private fun roundBegins() {
        startedAt = System.currentTimeMillis()
        startedNanos = System.nanoTime()
        begun++
    }

    private fun roundWorked() {
        newMail?.roundDone(startedAt)
        content.serverAnswered()
        signInEnded = null
        tellState()
        drafts?.signInWorks()
        ended = begun
    }

    /** A first sync looks for new mail as often as rounds come, and at once when asked: each look is a round. */
    private val looks = object : Looks {
        override fun due() = syncNow.isNotEmpty() || System.nanoTime() - startedNanos >= TimeUnit.MILLISECONDS.toNanos(everyMillis)

        override fun began() {
            // Cleared first: who asks from here on either waits for this look, which hasn't asked Gmail yet, or has another.
            syncNow.clear()
            roundBegins()
        }

        override fun worked() {
            roundWorked()
            afterLook?.invoke { stopped || syncNow.isNotEmpty() }
        }
    }

    /** Starts its sync and content fetch; with [sync] false, neither (the API alone: its outbox still sends). */
    fun start(sync: Boolean) {
        if (!sync) return
        threads += worker("sync") {
            startAfter { stopped }
            while (!stopped) {
                problem = null
                roundBegins()
                try {
                    engine.run(looks)
                    roundWorked()
                    // Left for after the next round when one is asked for meanwhile: new mail goes first.
                    afterSync?.invoke { stopped || syncNow.isNotEmpty() }
                } catch (_: SyncStoppedException) {
                    break
                } catch (e: Exception) {
                    // Whatever stopping it made of what it was at.
                    if (stopped) break
                    problem = SyncProblem.of(e)
                    if (problem == SyncProblem.SIGN_IN) signInEnded = if ((e as? ImapSignInException)?.noPassword == true) "signed-out" else "refused"
                    tellState()
                    log("Sync failed for $email: ${e.javaClass.simpleName}: ${e.message}${e.cause?.let { " (${it.javaClass.simpleName})" }.orEmpty()}")
                }
                ended = begun
                // Turned away (a rate limit, its sign-in): what was asked for meanwhile waits for the usual round too.
                if (problem?.waits == true) syncNow.clear()
                // That may have taken [stop]'s wake with it.
                if (stopped) break
                if (problem == SyncProblem.LOCKED) {
                    waitForKeyring { stopped }
                    // What the content fetch couldn't have either is tried now.
                    content.retryNow()
                    continue
                }
                // Asked for while the round ran, however often: one more round, as it may have passed the Inbox already.
                resting = problem == null
                syncNow.poll(everyMillis, TimeUnit.MILLISECONDS)
                resting = false
                syncNow.clear()
            }
        }
        threads += worker("content") {
            startAfter { stopped }
            content.run({ if (stopped) null else id }, stop = { stopped })
        }
        val rest = {
            while (!resting && !stopped) Thread.sleep(REST_LOOK)
            if (stopped) throw SyncStoppedException()
        }
        names?.let { threads += worker("names") { it.run({ stopped }, rest) } }
        quiet?.let { threads += worker("quiet rules") { it.run(rest) } }
        senders?.let {
            threads += worker("senders") { it.run({ stopped }, rest) }
            threads += worker("senders opened") { it.whenOpened { stopped } }
        }
        threads.forEach(Thread::start)
        idle?.start()
        drafts?.start(askRound = { syncSoon() }, awaitRound = ::awaitRound)
    }

    private fun worker(name: String, work: () -> Unit) = Thread({
        try {
            work()
        } catch (e: InterruptedException) {
            // [stop], and nothing else, interrupts it.
            if (!stopped) throw e
        } catch (e: SyncStoppedException) {
            if (!stopped) throw e
        }
    }, "$name $email").apply { isDaemon = true }

    /** Syncs now, not at the next round: after a send, so it shows in its thread. */
    fun syncSoon() = syncNow.offer(Unit)

    /**
     * Get new mail: a round at once, or one more after the one running (a look at once, if that is a first sync), and no more wait for a server that couldn't be
     * reached. Not when the provider turned the last round away ([SyncProblem.waits]). Gives the round to ask [checked]
     * about; null when it doesn't sync (`--no-sync`).
     */
    fun checkNow(keyringOpen: Boolean = true): Int? {
        if (threads.isEmpty()) return null
        // It waited for the keyring, which is open now: its round comes by itself.
        if (problem == SyncProblem.LOCKED && keyringOpen) problem = null
        val round = begun + 1
        if (problem?.waits != true) {
            engine.retryNow()
            syncSoon()
            content.retryNow()
        }
        return round
    }

    /** A round now, waited for, [millis] at most. None while the keyring is locked or the provider turned the last one away: no round comes, and [checkNow] is told when a keyring is open. */
    internal fun awaitRound(millis: Long) {
        if (problem?.waits == true) return
        val round = checkNow() ?: return
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        while (!checked(round) && System.nanoTime() < until) Thread.sleep(50)
    }

    /** Whether the [round] that [checkNow] gave is over, or won't come to anything: its server still doesn't answer. */
    fun checked(round: Int): Boolean =
        stopped || ended >= round || problem?.waits == true || engine.silentSince.let { it != null && System.currentTimeMillis() - it >= SILENT_MILLIS }

    /** What kept [round] from bringing mail, as far as is known now; null: nothing, or it was stopped (signed out of). */
    fun problemOf(round: Int): SyncProblem? = when {
        stopped -> null
        problem != null || ended >= round -> problem
        engine.silentSince != null -> SyncProblem.UNREACHABLE
        // Waited for, and still at its first question: a dead connection, or a rate limit waited out.
        engine.progress.running && engine.progress.phase in ASKING -> SyncProblem.FAILED
        else -> null
    }

    /**
     * Ends its sync and fetch at once. Once this has returned neither writes anything more, to the store, the search index or
     * the disk, whether its thread has ended or not: each write looks at [stopped] under the store's lock
     * ([MailStore.alone]), and [ContentFetcher.close] takes that lock once after it is set, so one being made then is
     * waited for. Their threads are interrupted: one asking Gmail ends there, one reading from an IMAP server when that
     * answers or the connection closes, what it brings dropped; they are waited for [ENDING] at most, only to be gone.
     * Returns whether they are.
     *
     * An IMAP account's copies on their way to Sent are made first, if they can be within [wait]; when it is [signedOut] of,
     * those of messages still being sent too (#574). Signed in to again, a round of the new work makes them.
     */
    fun stop(wait: Long = 30_000, signedOut: Boolean = false): Boolean {
        stopped = true
        content.close()
        threads.forEach(Thread::interrupt)
        syncNow.offer(Unit)
        content.wake()
        // Nothing more goes to the account's Drafts (signing out, a new sign-in).
        drafts?.close()
        idle?.stop()
        fun waitFor(what: String, millis: Long, block: () -> Unit) =
            Thread({ runCatching(block) }, "$what $email").apply { isDaemon = true; start() }.join(maxOf(1, millis))
        waitFor("finishing", wait) { finish(wait, signedOut) }
        // On a thread of its own: a dead connection can keep it from closing for minutes.
        waitFor("closing", ENDING) { onStop() }
        val end = System.currentTimeMillis() + ENDING
        for (t in threads) t.join(maxOf(1, end - System.currentTimeMillis()))
        // Not counted in what this returns: its thread is a daemon's, so it never keeps Mail running.
        idle?.join(maxOf(1, end - System.currentTimeMillis()))
        return threads.none(Thread::isAlive)
    }

    private companion object {
        /** How long a server asked again doesn't answer before Get new mail says so: past one dropped connection. */
        const val SILENT_MILLIS = 3_000L

        /** How long [stop] waits for the connection to close, and then for the threads to end: nothing depends on either. */
        const val ENDING = 2_000L

        /** How often [names] and [senders] look whether the sync rests, in milliseconds. */
        const val REST_LOOK = 250L

        /** A running round's phases before its server has answered: Gmail's ([SyncEngine]), an IMAP server's ([ImapSync]). */
        val ASKING = setOf("idle", "folders")
    }
}

/**
 * The latest sign-in, for the app to follow: waiting for the browser, signed in (as [email]), failed ([error]), or
 * cancelled. [contacts]: the id of the account whose contacts it asks to read; null: a sign-in for mail.
 */
data class SignInState(val state: String, val email: String? = null, val error: String? = null, val contacts: String? = null)

/**
 * An account as the API shows it. `state`: signed-in (also while the keyring doesn't say: [Accounts.keyringState]); signed-out (its sign-in is gone from the keyring); refused
 * (its IMAP server turned down the password Mail has, or Google its sign-in: signing in again resumes it); or send-refused
 * (its SMTP server turned it down: new mail still comes in, and it stays in From, but nothing is sent until it is
 * signed in to again).
 * `provider`: gmail, imap or microsoft; `service`, for IMAP: zoho, icloud or other; `region`, for Zoho: its data centre;
 * `server`, for another server: its names, ports, security and username, so signing in again needn't ask for them;
 * `contacts`: its address books, null where Mail reads none; `aliases`: its other addresses ([AccountEntry.aliases]);
 * `sendsAs`: someone else's it may send as ([AccountEntry.sendsAs]).
 */
data class AccountView(
    val id: String,
    val email: String,
    val name: String?,
    val state: String,
    val provider: String = "gmail",
    val service: String? = null,
    val region: String? = null,
    val server: ImapSettings? = null,
    val contacts: ContactsView? = null,
    val aliases: List<String> = emptyList(),
    val sendsAs: List<String> = emptyList(),
    /** Added from GNOME's Online Accounts: signed-out then means removed, or its mail switched off, in GNOME's Settings. */
    val gnome: Boolean = false,
    /** When a sign-in to it last completed: as the service started, when that was before; null while it is signed out, or while its sign-in from before can't be read, as it may be (#844). */
    val signedInAt: RunTime? = null,
    /** What a draft, a message to send and a thread call it ([AccountEntry.named]). */
    val handle: String = email,
)

/**
 * An account in GNOME's Online Accounts, for adding to Mail (#308). `kind`: imap, added as it is; google, added through
 * Mail's own sign-in, the one way Mail reads Gmail. `inMail`: Mail has it already.
 */
data class GnomeAccountView(val id: String, val email: String, val kind: String, val service: String, val inMail: Boolean)

/** GET /api/contacts/computer: whether this computer has contacts Mail can read, whether it does, and whether it has failed to for a while. */
data class ComputerContactsView(val available: Boolean, val on: Boolean = false, val failing: Boolean = false)

/**
 * An account's address books, where Mail can read them (Zoho's, iCloud's, Google's): `on`, whether their people are
 * suggested (Settings); `problem`: refused (the provider turned Mail down: signing in again is asked for; Google's
 * permission taken back, which turns them off), unavailable (Google doesn't offer them to this copy of Mail) or
 * failing (it goes on trying); null: none. `ask`: turning them on asks Google for its permission first ([Accounts.askContacts]).
 */
data class ContactsView(val on: Boolean, val problem: String? = null, val ask: Boolean = false)

/**
 * The accounts Mail is signed in to, and each one's work ([AccountRun]). Signing in adds one (keyring, list, store,
 * then its sync); signing out stops its work first, then removes its sign-in and everything of it on this computer.
 */
class Accounts(
    private val store: MailStore,
    /** Where the sign-ins are kept: a [Keyring], or any that is open already. */
    secrets: Secrets,
    private val list: AccountList,
    private val files: ContentFiles,
    private val index: SearchIndex?,
    private val gmailFor: (TokenStore) -> GmailClient,
    private val signIn: GoogleSignIn?,
    private val concurrency: Int = 4,
    private val everyMillis: Long = 120_000,
    private val sync: Boolean = true,
    /** How often an IMAP account's IDLE is renewed ([ImapIdle.RENEW_MILLIS]); tests make it short. */
    private val idleRenewMillis: Long = ImapIdle.RENEW_MILLIS,
    private val log: (String) -> Unit = ::println,
    /** How the sends went, kept in the store, through a restart and signing in to an account again: what may have gone is never sent again unasked. */
    private val outcomes: OnceOutbox.Outcomes = OnceOutbox.Outcomes(store),
    /** The files to send (#137), whichever account they go from. */
    val outgoing: OutgoingFiles = OutgoingFiles(store, files.root),
    /** Each account's outbox: Gmail's, sending each message once under the name set in Mail. Tests give their own. */
    private val outboxFor: (gmail: GmailClient, sent: () -> Unit, nameFor: (String) -> String?) -> Outbox = { gmail, sent, nameFor ->
        val g = GmailOutbox(gmail, store, sent = sent, nameFor = nameFor, outcomes = outcomes, filesOf = outgoing::forSending)
        OnceOutbox(g, g::findSent, outcomes = outcomes)
    },
    /** The user's settings that the service acts on. */
    val preferences: Preferences = Preferences(null),
    /** What the rules over Quiet moved in Gmail, to put back. */
    val quietMoved: QuietMoved = QuietMoved(null),
    /** The rules over Quiet, for what is changed in Gmail: throws where the disk doesn't give them, as none would have all of it put back. Its rev is 0 where none were ever made. */
    private val quietRules: () -> QuietRuleList = { QuietRuleList(1, store.quietRules()) },
    /**
     * Withdraws Mail's access at Google on signing out, given the saved token ([GoogleRevoke]); true when done. Null:
     * none (tests, which never reach Google). Main gives the real one.
     */
    private val revoke: ((String) -> Boolean)? = null,
    /**
     * Where senders' pictures are looked up: the system's DNS, HTTPS for mark certificates and http:// for their CAs'
     * CRLs ([SystemTxtResolver], [HttpsMarkFetcher], [HttpCrlFetcher]), which Main gives. Null: none looked up (tests,
     * which never reach the network, give their own or none).
     */
    private val pictureDns: TxtResolver? = null,
    private val pictureMarks: MarkFetcher? = null,
    private val pictureCrls: CrlFetcher? = null,
    /** Who on the web is asked for the pictures of senders without a logo, the first to have one shown; none in tests that don't give one. */
    val pictureSources: List<PictureSource> = emptyList(),
    /** What each account's sync and content fetch wait for before their first round: the window's first pages. */
    private val firstPages: FirstPages = FirstPages.opened(),
    /** The people in the accounts' address books, for Compose's suggestions; null: none read. */
    val addressBooks: AddressBooks? = null,
    /** Where Google's are read; tests give their own server. */
    private val peopleHttp: PeopleHttp = PeopleHttp(),
    /** Signing in to Microsoft accounts; null without Mail's Microsoft client ([findMicrosoftClient]): none can be added. */
    private val microsoft: MicrosoftSignIn? = null,
    /** A Microsoft account's Graph, its refresh token in [TokenStore]. Tests give one reaching their own Graph. */
    private val graphFor: (TokenStore) -> GraphClient = { GraphClient(OAuthToken(it, keepAccess = false), log = log) },
    /**
     * How long an IMAP or Microsoft account's send may take ([ImapOutbox], [GraphOutbox]), and how soon after it is asked
     * it must start ([OnceOutbox]): together inside the 60 s the app waits. Tests that aren't about them make them long,
     * so a loaded machine isn't taken for a server too slow to take it.
     */
    private val sendWithin: Duration = Duration.ofSeconds(45),
    private val startWithin: Duration = Duration.ofSeconds(10),
    /** The accounts in GNOME's Settings; null: none looked for (another desktop's computer, tests). */
    private val gnome: OnlineAccounts? = null,
    /** The longest [draftsNotCopied] gives copying drafts, as the person waits to be asked; tests make it short. */
    private val copyDraftsWithin: Duration = Duration.ofSeconds(10),
    /** The people in this computer's own address books, for Compose's suggestions; null: none on this system, or in tests. */
    val computerContacts: ComputerContacts? = null,
    /**
     * Told an account's id once it is off the list as it is signed out of, to forget what else is kept of it: Mail's AI's
     * passages ([org.liberationdata.mail.ai.Ai.forgetAccount]), which aren't in the store. One that throws is logged.
     */
    private val signedOut: (String) -> Unit = {},
    /**
     * Told to erase from the disk what the AI's passages forgot before, as Mail 0.1.8 and earlier forgot them without that
     * ([eraseLeft]): now if they are open, else as they are opened. One that throws is logged.
     */
    private val erasePassages: () -> Unit = {},
) {
    private val runs = ConcurrentHashMap<String, AccountRun>()

    /** By account, messages opened whose sender or addresses are to be read again: kept from before its work starts until that has read them. */
    private val sendersOpened = ConcurrentHashMap<String, BlockingQueue<String>>()
    private fun sendersOpened(id: String): BlockingQueue<String> = sendersOpened.computeIfAbsent(id) { LinkedBlockingQueue() }

    /** [messages] of [id]'s are shown, their sender or addresses to be read again ([HeadersAgain.whenOpened]): soon, or once its work has started. */
    fun openedToRead(id: String, messages: Collection<String>) {
        if (sync && messages.isNotEmpty()) sendersOpened(id) += messages
    }
    private val json = jacksonObjectMapper()

    /** Senders' pictures (BIMI logos), looked up after each sync round while Settings › Privacy allows: see [SenderPictures]. */
    val pictures: SenderPictures? = if (pictureDns != null && pictureMarks != null && pictureCrls != null) {
        SenderPictures(
            store, files, enabled = { preferences.get().pictureLookups }, dns = pictureDns, marks = pictureMarks,
            certificates = MarkCertificates(crls = Crls(pictureCrls)), log = log,
        )
    } else null

    /** Senders' pictures from the web, a source each, after [pictures] in a round. */
    private val webPictures: List<WebPictures> = pictureSources.fold(emptyList()) { before, source ->
        before + WebPictures(store, files, source, enabled = { preferences.get().asksPictureServices() }, own = ::ownAddresses, after = before.lastOrNull(), log = log)
    }

    /** Turns picture lookups on or off; off forgets every picture kept. */
    fun setPictureLookups(on: Boolean): PreferenceValues {
        val next = preferences.update { it.copy(pictureLookups = on) }
        if (!on) {
            forgetPictures { pictures?.forgetAll() ?: files.deleteEach(store.removePictures()) }
            for (web in webPictures) forgetPictures(web::forgetAll)
        } else {
            for (run in runs.values) run.syncSoon()
        }
        return next
    }

    /** Pictures turned off go. They are off whether or not that works: what is left, no longer shown, goes after the next sync round. */
    private fun forgetPictures(work: () -> Unit) {
        try {
            work()
        } catch (e: Exception) {
            log("Sender pictures turned off couldn't be removed (${e.javaClass.simpleName}): tried again after the next sync")
        }
    }

    /** Whether sources of pictures on the web are asked; off forgets every picture they gave. */
    fun setPictureServices(on: Boolean): PreferenceValues {
        var before: Boolean? = null
        val next = preferences.update {
            before = it.pictureServices
            it.copy(pictureServices = on)
        }
        // On again meanwhile, from another window: what came since stays.
        if (!on) for (web in webPictures) forgetPictures { if (preferences.get().pictureServices == false) web.forgetAll() } else if (before != true) for (run in runs.values) run.syncSoon()
        return next
    }

    /**
     * The account's pictures looked up after a sync round, on the sync's own thread. Whatever a lookup throws (an Error
     * from a library included) is logged and the sync carries on; only the JVM's own failing (out of memory) goes on up.
     */
    private fun picturesAfterSync(id: String): (() -> Boolean) -> Unit {
        webPictures.forEach { it.startsOver(id) }
        return { stop ->
            afterSync("Sender pictures", id) {
                pictures?.refresh(id, stop)
                // Not before the person's other addresses are known: those aren't asked about.
                val known = ownAddressesKnown()
                for (web in webPictures) if (known) web.refresh(id, stop) else web.tidy()
            }
        }
    }

    private fun afterSync(what: String, id: String, work: () -> Unit) {
        try {
            work()
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            log("$what failed for $id: ${e.javaClass.simpleName}")
        }
    }

    /**
     * [id]'s other addresses learned after a sync round, or a first sync's look for new mail (#275), from [read], its
     * provider: at the first since the service started, then every hour. Kept with the account, so they are known before the next start's first round, and with no
     * network; a read that fails leaves them as they were, and is made again after an hour. The window is told of a change.
     */
    private fun learnAliases(id: String, read: () -> OtherAddresses): (() -> Boolean) -> Unit {
        var asked: Long? = null
        return learn@{ stop ->
            if (stop() || asked?.let { System.nanoTime() - it < ALIASES_EVERY_NANOS } == true) return@learn
            asked = System.nanoTime()
            afterSync("The account's other addresses", id) {
                val found = read()
                var changed = false
                list.update { now ->
                    now.map { e -> if (e.id != id) e else e.withAliases(found.own.sorted()).copy(sendsAs = found.sendsAs.sorted()).also { changed = it != e } }
                }
                // Not once it is signed out of: another sign-in to it reads them anew.
                if (id !in preferences.get().aliasesRead) {
                    val noted = preferences.update { if (stop()) it else it.copy(aliasesRead = it.aliasesRead + id) }
                    // Not noted, as a sync was asked for meanwhile: read again after the next round, not in an hour, as pictures wait for it.
                    if (id !in noted.aliasesRead) asked = null
                }
                if (changed) tellAccount(id)()
            }
        }
    }

    /** Whether the other addresses of every account signed in to have been read once, or are the person's to give. */
    private fun ownAddressesKnown(): Boolean {
        val read = preferences.get().aliasesRead
        return list.all().none { runs.containsKey(it.id) && it.provider != "imap" && it.aliases.isEmpty() && it.id !in read }
    }

    /** [this] with [found] as its other addresses: lower case, each once, its own left out. */
    private fun AccountEntry.withAliases(found: List<String>): AccountEntry =
        copy(aliases = found.map { it.trim().lowercase() }.filter { it != email.trim().lowercase() }.distinct())

    /**
     * Sets IMAP account [id]'s other addresses as the person gives them (#275), its server having no way to say, in their
     * order; null when there's no such account, or its provider says them itself. The window is told of a change.
     */
    fun setAliases(id: String, aliases: List<String>): AccountView? {
        var found = false
        var changed = false
        list.update { now ->
            now.map { e -> if (e.id != id || e.provider != "imap") e else e.withAliases(aliases).also { found = true; changed = it != e } }
        }
        if (changed) tellAccount(id)()
        return if (found) all().firstOrNull { it.id == id } else null
    }

    /** [id]'s other addresses, the person's own too (#275). */
    fun aliasesOf(id: String): List<String> = list.all().firstOrNull { it.id == id }?.aliases.orEmpty()

    /**
     * The addresses besides its own that account [id] can send from (#275). None for a Microsoft account: Exchange puts
     * the main address in place of an alias unless its organisation allows them (#317).
     */
    fun sendsFrom(id: String): Set<String> =
        list.all().firstOrNull { it.id == id && it.provider != "microsoft" }?.let { (it.aliases + it.sendsAs).toSet() }.orEmpty()

    /**
     * The addresses whose access at Google a sign-out is withdrawing. Google's revoke ends the whole grant, so a
     * sign-in to one of them waits for it to finish (up to 30 s, [add]); otherwise the revoke could end the new sign-in too.
     */
    private val withdrawing = ConcurrentHashMap<String, CountDownLatch>()

    /** The accounts [forgetAccount] is taking away, until they are off the list or that has failed: not in [all] once their sign-in has gone, nor asked by [checkNow]. */
    private val leaving: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val keyring = Keyring.of(secrets)

    /** Every account's sign-in, and the one owner of its changes (see [SignIns]). */
    internal val signIns = SignIns(keyring, log)

    /** The keyring's state, as the window is to know it: OPEN once what waited for that has been started ([opened]). */
    @Volatile var keyringState = keyring.state
        private set
    private val telling = Any()

    /** What [migrate] left until the keyring is open. */
    private var moving: (() -> Unit)? = null

    /** Accounts of the store to be listed again once the keyring is open ([listAgain]). */
    private var unlisted = false

    /**
     * The accounts [startAll] couldn't start though the keyring is open: tried again ([Keyring.later]), and said once each.
     * The keyring may only have been slow, or starting again, and nothing else would start them: it is open already (#391).
     */
    private val unstarted = HashSet<String>()

    /** The accounts with a newer sign-in kept than their work has, as it couldn't be read back ([startKept]): started again though at work. */
    private val outdated = HashSet<String>()

    private val clock = RunClock()
    /** When a sign-in to each account last completed in this run ([AccountView.signedInAt]), until it is signed out of. */
    private val signedInAt = ConcurrentHashMap<String, RunTime>()

    /** Before the accounts are listed ([all]): a sign-in to one not among them is later than this. */
    fun now(): RunTime = clock.now()

    /** What the syncs and the drafts' uploaders delete goes as [forget] has an account's go. */
    private val forgetMessages = ForgetContent(store, files, index)

    init {
        // The window's mail names its sender's photo: told whose are new, as the address books are read (#828).
        for (books in listOfNotNull(addressBooks, computerContacts)) books.photosChanged { store.changes.publish(Changes.Kind.PHOTOS, it) }
        store.aliases = { list.all().flatMapTo(HashSet()) { it.aliases } }
        keyring.changed = { now ->
            if (now == KeyringState.OPEN) opened()
            synchronized(telling) { keyringState = keyring.state }
            store.changes.publish(Changes.Kind.ACCOUNTS, ids().toSet())
        }
    }

    /** What [Keyring.later] does for the [unstarted]. The window is told if any starts, or what signing out left has gone. */
    @Synchronized
    private fun startUnstarted() {
        val before = runs.toMap() to leftSignIns()
        opened()
        if (runs.toMap() to leftSignIns() != before) store.changes.publish(Changes.Kind.ACCOUNTS, ids().toSet())
    }

    /** The keyring can be read now, at the start or after it was locked: what waited for it. An account at work goes on by itself ([Keyring.await]). */
    @Synchronized
    private fun opened() {
        step("Moving the sign-in from before into the keyring") { moving?.invoke() }
        step("Removing what signing out left in the keyring") { removeLeft() }
        step("Listing the accounts that were only in the store", ::listAgain)
        step("Starting the accounts") { startAll(idle = true) }
    }

    /** Each by itself: a file that can't be read or written keeps no account from starting. */
    private fun step(what: String, work: () -> Unit) = try {
        work()
    } catch (e: Exception) {
        log("$what stopped (${e.javaClass.simpleName})")
    }

    /** Asks for the keyring to be unlocked, for a press of Unlock: what comes of it is told by itself. */
    fun unlock() {
        Thread.ofPlatform().daemon().name("unlock").start { keyring.ask() }
    }

    /** Whether [account]'s mail can't be sent just now for want of the keyring. Asks nobody. */
    fun waitsForKeyring(account: String): Boolean {
        val run = runs[account] ?: return keyringState != KeyringState.OPEN
        // Gmail's has its sign-in in memory; an IMAP account's password is read for each send.
        if (run.google != null) return false
        val entry = list.all().firstOrNull { it.id == account } ?: return false
        // GNOME's isn't in Mail's keyring, and is asked for as it is sent.
        if (entry.gnome != null) return false
        return runCatching { signIns.get(entry.secretName) }.exceptionOrNull() is KeyringNotOpenException
    }

    /** The latest sign-in's progress; null before any. */
    @Volatile var signInState: SignInState? = null
        private set
    @Volatile private var latest: Any? = null

    /** Whether Mail can sign in from the app: it needs its OAuth client. */
    val canSignIn get() = signIn != null

    /** Whether Microsoft accounts can be added: Mail needs its Microsoft client for that ([findMicrosoftClient]). */
    val canSignInMicrosoft get() = microsoft != null

    /**
     * Before any account exists in the list, or once it was lost: the accounts the store has, each as the kind it is there (#837), and a `token.json` from before the app could
     * sign in moved into the keyring (the file is left where it is), once that is open. Runs once.
     */
    @Synchronized
    fun migrate(tokenFile: Path) {
        if (list.exists()) {
            putRight()
            return findUnlisted()
        }
        val stored = stored()
        val old = FileTokenStore(tokenFile).takeIf { Files.isRegularFile(tokenFile) }?.read()
        val oldEmail = old?.path("account")?.asText("")?.ifEmpty { null } ?: stored.singleOrNull()?.takeIf { it.provider == "gmail" }?.email
        // The store's first: a token's address it has as another kind stays that.
        list.expected = stored + listOfNotNull(oldEmail?.lowercase()?.takeIf { e -> stored.none { it.email == e } }?.let { AccountEntry(it) })
        if (old == null || oldEmail == null || !old.hasNonNull("refresh_token")) return list.save(list.all())
        moving = move@{
            try {
                // Signed out of while it waited: not put back.
                if (list.all().any { it.secretName == oldEmail.lowercase() } && signIns.putIfAbsent(oldEmail.lowercase(), old)) log("Moved the sign-in for $oldEmail from $tokenFile into the keyring")
            } catch (_: KeyringNotOpenException) {
                return@move
            } catch (_: PasswordAccessException) {
                // Not said whether it has one already: moved once it is.
                keyring.later(::startUnstarted)
                return@move
            } catch (e: Exception) {
                // Listed all the same: it shows as signed out, to sign in to again.
                log("The sign-in for $oldEmail in $tokenFile couldn't be moved into the keyring (${e.javaClass.simpleName}). Sign in to it again.")
            }
            // Written once it is moved: stopped before that, it is moved at the next start.
            list.save(list.all())
            moving = null
        }
        if (keyring.state == KeyringState.OPEN) moving?.invoke()
    }

    /** The store's accounts as the list has them: of those at one address, the Gmail one first, which then has the address as its name. */
    private fun stored(): List<AccountEntry> =
        store.accounts().map { AccountEntry(it.email.lowercase(), provider = Ids.providerOf(it.id)) }
            .sortedBy { it.provider != "gmail" }.fold(emptyList()) { all, e -> all.with(e) }

    /**
     * A list [migrate] made again before #837 has every account as a Gmail one: one the store has only as another kind
     * becomes that. Any other is left as it is, and none goes. One that can't be read is left to whoever reads it next.
     */
    private fun putRight() {
        try {
            val stored = stored()
            val now = list.all()
            val right = now.map { e ->
                // Not one the list has as the kind it is too, at the same address.
                val kind = if (e.provider != "gmail" || stored.any { it.id == e.id }) null else stored.firstOrNull { s -> s.email == e.email && now.none { it.id == s.id } }?.provider
                if (kind == null) e else e.copy(provider = kind, handle = e.handle?.let { "${e.email}/$kind" })
            }
            if (right != now) list.save(right)
        } catch (e: Exception) {
            log("The list of accounts couldn't be checked against the mail here (${e.javaClass.simpleName})")
        }
    }

    /** The store's accounts not on the list. */
    private fun unlistedOf(listed: List<AccountEntry>): List<AccountEntry> = listed.mapTo(HashSet()) { it.id }.let { there -> stored().filter { it.id !in there } }

    /**
     * An account in the store and not on the list has mail that nothing shows, nor removes: one signed out of while a list
     * made wrongly had it as a Gmail account (#837) is left so. It is listed again ([listAgain]), never erased,
     * also where another has its address (#840). Only looked for here: a Keychain may
     * ask the person about its sign-in, and the service doesn't answer yet, which the app waits for a minute at most.
     */
    private fun findUnlisted() {
        try {
            val listed = list.all()
            val again = unlistedOf(listed)
            unlisted = again.isNotEmpty()
        } catch (e: Exception) {
            log("The accounts here couldn't be checked against the list (${e.javaClass.simpleName})")
        }
    }

    /**
     * Lists the [unlisted], signed out, to be signed in to or out of. What sign-in the keyring still has for one goes first:
     * it was signed out of, and would start by itself. Until that has gone it isn't listed, and it is tried again.
     *
     * With the sign-ins in a file, a keyring that isn't here now may have it: one is listed only if the file had its sign-in,
     * and has another account's. With none in it, the next start would take them to be in a keyring ([elsewhere]), and refuse every sign-in.
     *
     * Where removing may ask the person, one that failed is noted as signing out does, and waits for [removeLeftNow]: not asked at every start (#843).
     */
    private fun listAgain() {
        if (!unlisted) return
        val listed = list.all()
        fun kept(e: AccountEntry) = signIns.peek(e.secretName) != null
        val (waiting, others) = (if (keyring.asksToRemove) leftInKeyring() else emptySet()).let { noted -> unlistedOf(listed).partition { it.secretName in noted } }
        val again = others.filter { !keyring.isFile || (kept(it) && listed.any(::kept)) }
        // Looked for after, as a Keychain or KWallet that refuses says the same as one without it ([Entries.delete]).
        val (gone, kept) = again.partition { e -> runCatching { signIns.delete(e.secretName, ask = false); !kept(e) }.getOrDefault(false) }
        if (gone.isNotEmpty()) {
            list.update { now -> gone.fold(now) { all, e -> all.with(e.copy(handle = null)) } }
            log("Listed ${gone.size} account(s) again, signed out: their mail is here")
            store.changes.publish(Changes.Kind.ACCOUNTS, gone.mapTo(HashSet()) { it.id })
        }
        if (keyring.asksToRemove && kept.isNotEmpty()) saveLeft(leftInKeyring() + kept.map { it.secretName })
        unlisted = (kept + waiting).isNotEmpty()
        if (unlisted && keyring.state == KeyringState.OPEN) keyring.later(::startUnstarted)
    }

    /**
     * Starts the work of every account signed in, or, while the keyring isn't open, has it opened, which starts them
     * ([opened]). Never at the same time as [add] or [remove]. One that can't start (its keyring entry damaged, or not given
     * in time) doesn't stop the rest, and is tried again ([unstarted]); only the error's kind is logged, as its message may quote the entry.
     * [idle]: only those with no work started, or work with the sign-in before ([outdated]).
     */
    @Synchronized
    fun startAll(idle: Boolean = false) {
        // No account's, so it waits for no keyring.
        readComputerContacts()
        // Watched for while an account is listed or to be ([listAgain]), or a sign-in signed out of is still to be removed from it ([removeLeft]).
        if (keyring.state == KeyringState.OPENING) return keyring.openSoon(watched = { list.all().isNotEmpty() || unlisted || leftInKeyring().isNotEmpty() }) { list.all().isNotEmpty() }
        // Open since before this, as off Linux, nothing tells of its opening ([opened]).
        if (!idle) {
            step("Removing what signing out left in the keyring") { removeLeft() }
            step("Listing the accounts that were only in the store", ::listAgain)
        }
        val before = unstarted.toSet()
        unstarted.clear()
        for (e in list.all()) if (!idle || !runs.containsKey(e.id) || e.id in outdated) try {
            // GNOME's is started whatever it says now: each round asks it again, so one switched off there goes on once it is on.
            if (e.gnome != null || (!e.serversLost && signIns.get(e.secretName) != null)) start(e)
        } catch (_: KeyringNotOpenException) {
            return
        } catch (x: Exception) {
            unstarted += e.id
            if (e.id !in before) log("Couldn't start ${e.email}: its sign-in can't be read (${x.javaClass.simpleName}). ${if (keyring.rereads) "Mail tries again; if it stays so, sign" else "Sign"} in to it again.")
        }
        if (unstarted.isNotEmpty()) keyring.later(::startUnstarted)
    }

    /**
     * [entry]'s work, in place of any it has: what may fail comes first, its sign-in read before all, so one the keyring
     * doesn't give now leaves the work before going on. [signedIn]: a Gmail account's client, when it has been read already ([startAllowed]).
     */
    private fun start(entry: AccountEntry, signedIn: GmailClient? = null) {
        val id = entry.id
        // One stopped already has nothing to go on with: not kept, whatever the keyring gives.
        runs[id]?.takeIf { it.stopped }?.let { runs.remove(id, it) }
        if (entry.provider == "imap") return startImap(entry)
        if (entry.provider == "microsoft") return startMicrosoft(entry)
        val email = entry.email
        val gmail = signedIn ?: gmailFor(signIns.holder(email))
        val syncNow = LinkedBlockingQueue<Unit>()
        var run: AccountRun? = null
        val own = OwnReplies(store, gmail, own = ::ownAddresses, enabled = { preferences.get().ownRepliesRead }, log = log)
        val newMail = NewMail(store.changes, { store.quietRules() }, ::ownAddresses)
        val engine = SyncEngine(gmail, store, concurrency = concurrency, log = log, stop = { run?.stopped == true }, arrived = { a, messages -> newMail.arrived(messages); run?.content?.newMail(); own.arrived(a, messages) }, forget = forgetMessages, number = { list.all().indexOfFirst { it.id == id } + 1 })
        val content = ContentFetcher(gmail, store, files, index, concurrency = concurrency, log = log, download = { preferences.get().download() })
        val outbox = outboxFor(gmail, { syncNow.offer(Unit) }, { nameOf(it, id) })
        val aliases = learnAliases(id, gmail::otherAddresses)
        val pictures = picturesAfterSync(id)
        val drafts = DraftUploader(id, store, GmailDrafts(gmail), nameFor = { nameOf(it, id) }, forget = forgetMessages, log = log, filesOf = outgoing::forSending)
        val quiet = QuietAtGmail(store, id, ThreadChanges(store, gmail, waited = false), quietMoved, ::rulesForGmail, log)
        run = AccountRun(id, email, engine, content, outbox, ThreadChanges(store, gmail), syncNow, everyMillis, log, quiet = quiet, afterSync = { stop -> quiet.wake(); aliases(stop); pictures(stop) }, afterLook = aliases, startAfter = { firstPages.await(it) }, newMail = newMail, drafts = drafts, stateChanged = tellAccount(id), google = gmail.token, waitForKeyring = keyring::await, names = NamesAgain(store, id, GmailNames(gmail), log), senders = SendersAgain(store, id, gmail::senderHeaders, sendersOpened(id), log))
        replaceWork(entry, run)
    }

    /** [run] in place of the work [entry] has. The one place that stops work to start other: nothing that can fail comes between. */
    private fun replaceWork(entry: AccountEntry, run: AccountRun) {
        try {
            runs.remove(entry.id)?.stop()
        } finally {
            runs[entry.id] = run
            outdated -= entry.id
            run.start(sync)
        }
        startContacts(entry)
        readComputerContacts()
    }

    /** Tells the window (`GET /api/events`) that [id]'s [AccountRun.state], contacts or aliases changed. */
    private fun tellAccount(id: String): () -> Unit = { store.changes.publish(Changes.Kind.ACCOUNTS, setOf(id)) }

    /** Every address of Mail's accounts, their aliases among them, signed in or out (still the user's own), lowercased. */
    private fun ownAddresses(): Set<String> = list.all().flatMap { listOf(it.email.trim().lowercase()) + it.aliases }.toSet()

    /** What [entry] signs in with, from where it is kept, [smtp] for sending; null: it isn't there. GNOME not giving one is said in words, as a server not reached: it is asked again. */
    private fun signInOf(entry: AccountEntry, smtp: Boolean = false): String? {
        val id = entry.gnome ?: return signIns.get(entry.secretName)
        return try {
            gnome.let { it ?: throw IllegalStateException("No GNOME here") }.password(id, smtp)
        } catch (e: Exception) {
            throw ImapSignInException("GNOME didn't give Mail the password for ${entry.email}. If your keyring is locked, unlock it, then try again.", refused = false, cause = e)
        }
    }

    /** Where [id] is signed in to again, in words: GNOME has the password of one added from there. */
    fun signInPlace(id: String): String = list.all().firstOrNull { it.id == id }?.let(::placeOf) ?: IN_MAIL

    private fun placeOf(entry: AccountEntry) = if (entry.gnome == null) IN_MAIL else IN_GNOME

    /**
     * [entry]'s password for reading its mail, as each connection asks for it. GNOME doesn't say when an account is signed in
     * to again, or switched on again, there: that is seen here, by another password than the one before (none, say), and
     * [run]'s work starts again with it, as after signing in again in Mail. Else what was turned down would stay so, and
     * IDLE, which ended then, wouldn't come back.
     */
    private fun passwordOf(entry: AccountEntry, run: () -> AccountRun?): () -> String? {
        if (entry.gnome == null) return { signInOf(entry) }
        // Only a hash of it is kept, as [ImapConnection] does.
        val before = AtomicReference<Int?>()
        return {
            signInOf(entry).also { now ->
                val was = before.getAndSet(now.hashCode())
                // On a thread of its own: this one is the work's, with its connection's lock.
                if (now != null && was != null && was != now.hashCode()) Thread.ofPlatform().daemon().name("gnome sign-in").start { startAgain(entry.id, run()) }
            }
        }
    }

    /** Whether [entry] is GNOME's, and GNOME says it was removed or its mail switched off there. Not while it doesn't answer. */
    private fun offInGnome(entry: AccountEntry): Boolean = entry.gnome != null && peek(entry).let { it.isSuccess && it.getOrNull() == null }

    /**
     * An account's connections closed, as one switched off in GNOME would go on getting mail over them: each asks for the
     * password as it connects again, and there is none, so the round and [idle] end as with no password kept.
     */
    private fun hangUp(connection: ImapConnection, idle: ImapConnection) {
        // On a thread of its own, as [ImapIdle.stop] does: a dead one can take minutes to close.
        Thread.ofPlatform().daemon().name("idle close").start { runCatching(idle::close) }
        // Not halfway through a change.
        connection.changing.withLock(connection::close)
    }

    /** [id]'s work started again in place of [old], unless that has been replaced or signed out of meanwhile. */
    @Synchronized
    private fun startAgain(id: String, old: AccountRun?) {
        if (old == null || runs[id] !== old) return
        runCatching { list.all().firstOrNull { it.id == id }?.let(::start) }.onFailure { log("Couldn't start $id again (${it.javaClass.simpleName})") }
    }

    /** An IMAP account's run: its connection (the password read from the keyring as it connects), sync and bodies. */
    private fun startImap(entry: AccountEntry) {
        val settings = entry.imap ?: throw IllegalStateException("No servers are kept for ${entry.email}")
        val id = entry.id
        // Messages once taken for gone are looked for again (ImapContent asks the server for news now); any really gone
        // is marked again, and the sync drops it.
        store.retryBodyless(id).takeIf { it > 0 }?.let { log("$it message bodies to fetch again") }
        val syncNow = LinkedBlockingQueue<Unit>()
        var run: AccountRun? = null
        val password = passwordOf(entry) { run }
        val connection = ImapConnection(settings, password, signInPlace = placeOf(entry), log = log)
        // Push: a second connection of its own, waiting in IDLE on the Inbox, that wakes the sync when mail comes.
        val idleConnection = ImapConnection(settings, password, readTimeoutMillis = ImapIdle.READ_TIMEOUT_MILLIS, signInPlace = placeOf(entry))
        // GNOME may have another password by now than the one its contacts were turned down with: tried once more.
        if (entry.gnome != null) addressBooks?.signedIn(id)
        val newMail = NewMail(store.changes, { store.quietRules() }, ::ownAddresses)
        val engine = ImapSync(connection, store, entry.email, log = log, stop = { run?.stopped == true }, forget = forgetMessages, arrived = newMail::arrived, first = { if (offInGnome(entry)) hangUp(connection, idleConnection) })
        // Two at a time: an IMAP server allows few connections, and each folder's fetches go one at a time anyway.
        val content = ContentFetcher(ImapContent(connection, store, id), store, files, index, concurrency = 2, log = log, download = { preferences.get().download() })
        val service = Presets.label(settings)
        // Sent over SMTP, its copy kept in Sent; each message once, as Gmail's (a lost answer looked for in Sent).
        val imapOutbox = ImapOutbox(connection, store, id, nameFor = { nameOf(it, id) }, log = log, syncSoon = { syncNow.offer(Unit) }, within = sendWithin, outcomes = outcomes, filesOf = outgoing::forSending, password = { signInOf(entry, smtp = true) })
        val outbox = OnceOutbox(imapOutbox, { a, r, _ -> Look(imapOutbox.findSent(a, r.sendId.orEmpty())) }, startWithin = startWithin, service = service, outcomes = outcomes)
        val idle = ImapIdle(idleConnection, wake = { syncNow.offer(Unit) }, log = log, renewMillis = idleRenewMillis, waitForKeyring = keyring::await)
        // Its drafts' copies in its Drafts folder (#43), over the same connection, but for one with files as it goes up (#157).
        val drafts = DraftUploader(id, store, ImapDrafts(connection, store, id, log), nameFor = { nameOf(it, id) }, forget = forgetMessages, log = log, filesOf = outgoing::forSending)
        run = AccountRun(id, entry.email, engine, content, outbox, ImapChanges(connection, store, id, log, syncSoon = { syncNow.offer(Unit) }), syncNow, everyMillis, log, finish = imapOutbox::finish, fileCopies = imapOutbox::fileBefore, onStop = connection::end, refused = { connection.refused }, sendRefused = { imapOutbox.refused }, idle = idle, afterSync = imapOutbox::fileWaiting, startAfter = { firstPages.await(it) }, newMail = newMail, drafts = drafts, stateChanged = tellAccount(id), waitForKeyring = keyring::await, names = NamesAgain(store, id, ImapNames(connection, store, id), log), senders = ImapAddressesAgain(store, id, ImapNames(connection, store, id), sendersOpened(id), log, searched = content::searchedBy, index = index))
        replaceWork(entry, run)
    }

    /**
     * A Microsoft account's run: Graph, its refresh token in the keyring, for the sync, the bodies, sending (each message
     * once, as Gmail's: a lost answer looked for in Sent Items), changes and its drafts' copies in its Drafts, all sharing
     * one [GraphClient]'s pace.
     */
    private fun startMicrosoft(entry: AccountEntry) {
        val id = entry.id
        val graph = graphFor(signIns.holder(entry.secretName))
        val syncNow = LinkedBlockingQueue<Unit>()
        var run: AccountRun? = null
        val newMail = NewMail(store.changes, { store.quietRules() }, ::ownAddresses)
        val engine = GraphSync(graph, store, entry.email, log = log, stop = { run?.stopped == true }, forget = forgetMessages, arrived = { newMail.arrived(it); run?.content?.newMail() })
        // Two at a time beside the sync's one: Outlook takes four requests at once for a mailbox.
        val content = ContentFetcher(GraphContent(graph) { id -> store.attachmentsOf(listOf(id))[id].orEmpty() }, store, files, index, concurrency = 2, log = log, download = { preferences.get().download() })
        val graphOutbox = GraphOutbox(graph, store, id, nameFor = { nameOf(it, id) }, log = log, syncSoon = { syncNow.offer(Unit) }, within = sendWithin, outcomes = outcomes, filesOf = outgoing::forSending)
        val outbox = OnceOutbox(graphOutbox, graphOutbox::findSent, startWithin = startWithin, service = MICROSOFT, outcomes = outcomes)
        val aliases = learnAliases(id) { OtherAddresses(graph.aliases()) }
        val changes = GraphChanges(graph, store, id, log, syncSoon = { syncNow.offer(Unit) })
        val drafts = DraftUploader(id, store, GraphDrafts(graph, store, id), nameFor = { nameOf(it, id) }, forget = forgetMessages, log = log, filesOf = outgoing::forSending)
        run = AccountRun(id, entry.email, engine, content, outbox, changes, syncNow, everyMillis, log, afterSync = aliases, afterLook = aliases, startAfter = { firstPages.await(it) }, newMail = newMail, drafts = drafts, stateChanged = tellAccount(id), waitForKeyring = keyring::await, names = NamesAgain(store, id, GraphNames(graph), log))
        replaceWork(entry, run)
    }

    /** [entry]'s people read if they are wanted. Not wanted: nor are any left from before (switched off as Mail was stopped; signed in to at another server now). */
    private fun startContacts(entry: AccountEntry) = if (wantsContacts(entry)) readContacts(entry) else dropPeople(entry.id)

    /** The switch, as last set: on unless turned off; Google's off unless turned on, as they take a permission of their own. */
    private fun wantsContacts(entry: AccountEntry): Boolean = when {
        entry.provider == "gmail" -> entry.id in preferences.get().contactsOn
        else -> CardDavPlace.of(entry.imap) != null && entry.id !in preferences.get().contactsOff
    }

    /** [entry]'s people read from its address books, with the sign-in its mail has. Never while its mail's was turned down. */
    private fun readContacts(entry: AccountEntry) {
        val id = entry.id
        if (entry.provider != "gmail") {
            if (sync) addressBooks?.start(id, entry.email, entry.imap, password = { signInOf(entry) }, wait = { runs[id]?.refused?.invoke() == true }, changed = tellAccount(id), waitForKeyring = keyring::await)
            return
        }
        val google = runs[id]?.google ?: return
        // Signed in to again since, for its mail alone: that never asks for contacts.
        if (GoogleContacts.SCOPE !in google.scopes) addressBooks?.notAllowed(id)
        else if (sync) addressBooks?.start(id, GoogleContacts(google, peopleHttp), wait = { runs[id]?.state == "refused" }, changed = tellAccount(id))
    }

    /** [signIn]: what the keyring has for [entry]; null also while it doesn't say. */
    private fun contactsOf(entry: AccountEntry, signIn: String?): ContactsView? {
        if (addressBooks == null) return null
        val wanted = wantsContacts(entry)
        val problem = if (wanted) addressBooks.problem(entry.id) else null
        if (entry.provider != "gmail") return if (CardDavPlace.of(entry.imap) == null) null else ContactsView(wanted, problem)
        // The permission taken back, they are off, and it says why until they are turned on or off again.
        val ask = problem == "refused" || !mayReadContacts(signIn)
        return if (ask && !canSignIn) null else ContactsView(wanted && problem != "refused", problem, ask)
    }

    /** Whether [signIn], a Google account's, came with its contacts' permission. */
    private fun mayReadContacts(signIn: String?): Boolean = runCatching {
        signIn?.let { json.readTree(it) }?.path("scopes")?.any { it.asText() == GoogleContacts.SCOPE }
    }.getOrNull() == true

    /** Whether people from [id]'s address books are suggested; off removes those read from this computer. Null: no such account, or it has none Mail reads. A Google account's whose permission Mail lacks stay off: [askContacts]. */
    @Synchronized
    fun setContacts(id: String, on: Boolean): AccountView? {
        val entry = list.all().firstOrNull { it.id == id } ?: return null
        val now = contactsOf(entry, peek(entry).getOrNull()) ?: return null
        // As it was found here: the keyring may give the sign-in when asked again, and nothing was turned on.
        if (on && now.ask) return all().firstOrNull { it.id == id }?.copy(contacts = now)
        if (on && runs[id]?.google?.let { GoogleContacts.SCOPE !in it.scopes } == true) {
            // Google's yes was kept, but its work couldn't start with it then ([allowContacts]): now it does.
            startAllowed(entry)
        } else {
            wantContacts(entry, on)
            if (!on) addressBooks?.forget(id)
            else if (!now.on && runs.containsKey(id)) readContacts(entry)
        }
        return all().firstOrNull { it.id == id }
    }

    /**
     * [entry]'s contacts on, and its work started again with the sign-in that lets Mail read them, which the keyring has.
     * The one owner of that order: the sign-in read, the choice written down, and only then the work before stopped
     * ([start]). Not read: nothing has changed. The choice not written: they stay off, and the mail goes on with the new sign-in.
     */
    private fun startAllowed(entry: AccountEntry) {
        val gmail = gmailFor(signIns.holder(entry.secretName))
        try {
            wantContacts(entry, true)
            addressBooks?.signedIn(entry.id)
        } finally {
            start(entry, gmail)
        }
    }

    private fun wantContacts(entry: AccountEntry, on: Boolean) {
        val id = entry.id
        preferences.update {
            if (entry.provider == "gmail") it.copy(contactsOn = if (on) it.contactsOn + id else it.contactsOn - id)
            else it.copy(contactsOff = if (on) it.contactsOff - id else it.contactsOff + id)
        }
    }

    /** Whether this computer has contacts to suggest people from, and does; asks the desktop, so it may take a moment. */
    fun computerContactsView(): ComputerContactsView {
        val contacts = computerContacts?.takeIf { it.available() } ?: return ComputerContactsView(available = false)
        val on = preferences.get().wantsComputerContacts()
        return ComputerContactsView(true, on, on && contacts.failing)
    }

    /** Suggests people from this computer's contacts, or no longer: off forgets those read. */
    @Synchronized
    fun setComputerContacts(on: Boolean) {
        preferences.update { it.copy(computerContacts = on) }
        readComputerContacts()
    }

    /** They are read while wanted and there is an account to write from; else none are kept. Asked again at each change to either. */
    private fun readComputerContacts() {
        if (sync && preferences.get().wantsComputerContacts() && list.all().isNotEmpty()) computerContacts?.start() else computerContacts?.stop()
    }

    /** [entry]'s sign-in, for showing: fails while the keyring doesn't say, with nothing more made of that. */
    private fun peek(entry: AccountEntry, inGnome: Lazy<Result<Set<String>>?> = inGnome()): Result<String?> = runCatching {
        if (entry.serversLost) return@runCatching null
        // GNOME is asked whether it is there, not for its password.
        if (entry.gnome == null) signIns.peek(entry.secretName) else entry.gnome.takeIf { inGnome.value?.getOrThrow()?.contains(it) != false }
    }

    /** The ids of GNOME's accounts, asked for once, when first wanted; null where there is no GNOME, failed while it doesn't answer. */
    private fun inGnome(): Lazy<Result<Set<String>>?> = lazy { gnome?.let { runCatching { it.ask().mapTo(HashSet()) { a -> a.id } } } }

    /**
     * Every account in the list, but one being signed out of ([leaving]): its sign-in goes from the keyring a moment before
     * it leaves the list, and in between it would be said to be signed out, which means it needs signing in again (#252).
     */
    fun all(): List<AccountView> = listed().accounts

    /** [all], and the ids of those left out as they are being signed out of: that may still fail, and they are listed again then (#844). */
    data class Listed(val accounts: List<AccountView>, val leaving: Set<String> = emptySet())

    fun listed(): Listed {
        val inGnome = inGnome()
        val views = list.all().map {
            // One the keyring doesn't give now (it is locked, or not open yet) isn't gone, and takes neither the others nor the list with it.
            val asked = peek(it, inGnome)
            val signIn = asked.getOrNull()
            val state = if (asked.isSuccess && signIn == null) "signed-out" else runs[it.id]?.state ?: "signed-in"
            AccountView(it.id, it.email, it.name, state, it.provider, it.imap?.service, it.imap?.region, it.imap?.takeIf { s -> s.service == Presets.OTHER }, contactsOf(it, signIn), it.aliases, it.sendsAs, gnome = it.gnome != null, handle = it.named, signedInAt = if (state == "signed-out") null else signedInAt[it.id] ?: clock.start.takeIf { signIn != null })
        }
        if (views.none { it.state == "signed-out" }) return Listed(views)
        // Looked at after the keyring, in this order: one not leaving now either was never signed out of, or its sign-out
        // has ended, and the list read again says how (gone; or still there after a sign-out that failed, signed out).
        val away = views.filter { it.state == "signed-out" && it.id in leaving }.mapTo(HashSet()) { it.id }
        val listed = list.all().mapTo(HashSet()) { it.id }
        return Listed(views.filter { it.state != "signed-out" || (it.id !in away && it.id in listed) }, away)
    }

    /** The ids of the accounts whose mail is shown: every account in the list. */
    fun ids(): List<String> = list.all().map { it.id }

    /**
     * The ids of the accounts what is kept apart from the store is kept for: those signed in to, or whose mail is here. The
     * list alone may have been lost ([migrate] makes it again as Mail next starts); signing out takes an account from the
     * store first, then from the list, so one in either wasn't fully signed out of. Throws when the list can't be read.
     */
    fun kept(): Set<String> = store.accounts().mapTo(HashSet()) { it.id } + ids()

    /**
     * The id of the account called [name] ([AccountEntry.named]), or whose id it is. Null when Mail has none: also where another
     * is at that address, as what names one that is gone must not be sent from, nor kept in, the other (#840).
     */
    fun idOf(name: String): String? {
        val of = name.trim().lowercase()
        val all = list.all()
        return (all.firstOrNull { it.named == of } ?: all.firstOrNull { it.id == of })?.id
    }

    /** What the app calls the account [id] ([handles]); one just signed out of, its address, unless another is called that. */
    fun handleOf(id: String): String {
        val now = handles()
        val address = Ids.emailOf(id)
        return now[id] ?: if (address in now.values) "$address/${Ids.providerOf(id)}" else address
    }

    /** What the app calls each account listed ([AccountEntry.named]), by its id. */
    fun handles(): Map<String, String> = list.handles.ifEmpty { list.all().associate { it.id to it.named } }

    fun run(id: String): AccountRun? = runs[id]

    /** Whose servers [id]'s mail is on, in words: Gmail, Zoho Mail, iCloud Mail, or an IMAP server's name. */
    fun serviceOf(id: String): String = list.all().firstOrNull { it.id == id }?.let { e -> e.imap?.let(Presets::label) ?: if (e.provider == "microsoft") MICROSOFT else if (e.serversLost) "the mail server" else null } ?: "Gmail"

    /** An IMAP account's server, for [org.liberationdata.mail.invites.ProviderCalendar]; null for any other. */
    fun imapHostOf(id: String): String? = list.all().firstOrNull { it.id == id }?.imap?.imapHost

    fun runs(): Collection<AccountRun> = runs.values

    /** A draft was kept, discarded or sent (#43): each account's uploader reads the store again. */
    fun draftsChanged() = runs.values.forEach { it.drafts?.wake() }

    /** What the rules over Quiet moved is kept for [kept] accounts alone. After signing out of one, at each start, as that may have been cut short, and before the first rule is made, as those before may have been lost since ([rulesLost]). */
    fun forgetQuietMoves() = quietMoved.keepOnly(if (rulesLost()) emptySet() else kept())

    /**
     * Whether the file of the rules was lost or damaged: something was moved by one, and none was ever made. Nobody removed
     * them, so Gmail stays as it is: what was noted is forgotten, or the next rule made would have it all put back.
     */
    private fun rulesLost(): Boolean = quietMoved.all().isNotEmpty() && runCatching { quietRules().rev == 0L }.getOrDefault(false)

    /** @throws IllegalStateException they were lost, and what they moved isn't forgotten yet ([forgetQuietMoves]) */
    private fun rulesForGmail(): List<QuietRule> = quietRules().also { check(it.rev > 0 || !rulesLost()) { "The rules over Quiet were lost" } }.rules

    /** The rules over Quiet changed: each Gmail account is changed as they say now. */
    fun quietRulesChanged() = runs.values.forEach { it.quiet?.wake() }

    /**
     * The Bcc of [message], a draft made elsewhere, read from its server now ([DraftUploader.bccOf], #254): null when it
     * is gone from there. Throws an IOException when its account isn't connected, or its server can't be asked.
     */
    fun draftBcc(message: org.liberationdata.mail.store.MessageNode): List<org.liberationdata.mail.gmail.Address>? =
        (runs[message.account]?.drafts ?: throw java.io.IOException("not connected")).bccOf(message)

    /**
     * Whether the draft made elsewhere that draft [id] was opened from, in [account], is still as Compose read it
     * ([DraftUploader.asOpened], #347). Throws an IOException when its account isn't connected, or its server can't be asked.
     */
    fun draftAsOpened(account: String, id: String, opened: String?, messageId: String?): DraftUploader.Opened =
        (runs[account]?.drafts ?: throw java.io.IOException("not connected")).asOpened(id, opened, messageId)

    /**
     * Before draft [id] of [account] is sent: whether another device may have sent it ([DraftUploader.sentElsewhere], #179), from [account] or
     * one it went from before its From was changed here (#434); null too when they aren't connected. All asked at once, the first to say so
     * is the answer: one that is slow to answer keeps none waiting, one that fails says nothing, and together they take no longer than one, which the page waits for.
     */
    fun draftSentElsewhere(account: String, id: String): DraftUploader.SentElsewhere? {
        // Its copies first: one found gone and let go of in between is noted by then.
        val copied = runs.keys.filter { store.draftCopy(id, it) != null }
        val before = store.draft(id)?.goneAccounts().orEmpty()
        val asked = runs.filter { (a, _) -> a == account || a in copied || a in before }.values.mapNotNull { it.drafts }
        val answers = ExecutorCompletionService<DraftUploader.SentElsewhere?> { Thread(it, "draft sent elsewhere").apply { isDaemon = true; start() } }
        for (d in asked) answers.submit {
            try {
                d.sentElsewhere(id)
            } catch (e: Exception) {
                log("Drafts: an account of draft $id couldn't be asked whether it was sent (${e.javaClass.simpleName})")
                null
            }
        }
        return asked.indices.firstNotNullOfOrNull { answers.take().get() }
    }

    /** Before the discarded draft [id] of [account] is kept again (Undo): whether another device sent it ([DraftUploader.lookForSent]). */
    fun lookForSentDraft(account: String, id: String) = runs[account]?.drafts?.lookForSent(id)

    /** Quitting: every account's drafts not yet in its Drafts go now, [millis] at most for all of them together. */
    fun flushDrafts(millis: Long) {
        val until = System.currentTimeMillis() + millis
        val flushing = runs.values.mapNotNull { it.drafts }.map { d -> Thread.ofPlatform().daemon().start { d.flush(millis) } }
        flushing.forEach { it.join(maxOf(1, until - System.currentTimeMillis())) }
    }

    /**
     * Get new mail: every signed-in account's sync at once, waited for up to [within] (a first sync looks for what is
     * new meanwhile; an IMAP account's takes longer, and goes on). With the keyring locked, the person is asked to unlock it
     * first, once for all of them. Gives the accounts not checked, by what the app calls each ([AccountEntry.named]), and why; empty when all is well.
     */
    fun checkNow(within: Duration = Duration.ofSeconds(45)): Map<String, SyncProblem> {
        // Not one being signed out of: it has no work to start, which would wait for all of that, a minute or more (#678).
        val entries = list.all().filter { it.id !in leaving }
        val until = System.nanoTime() + within.toNanos()
        // Left locked, an account at work that has its sign-in still is checked all the same.
        val open = keyring.state == KeyringState.OPEN || (entries.isNotEmpty() && keyring.ask() == KeyringState.OPEN)
        // One whose sign-in couldn't be read before and can be now: nothing else would start it. Left to the next time while
        // an account is signed out of, as that would be waited for too.
        if (leaving.isEmpty() && entries.any { !runs.containsKey(it.id) }) startAll(idle = true)
        val asked = entries.mapNotNull { e -> runs[e.id]?.let { run -> run.checkNow(open)?.let { e.id to (run to it) } } }.toMap()
        while (asked.values.any { (run, round) -> !run.checked(round) } && System.nanoTime() < until) Thread.sleep(50)
        return entries.mapNotNull { e ->
            val problem = asked[e.id].let { run ->
                if (run != null) run.first.problemOf(run.second)
                else peek(e).let { if (it.exceptionOrNull() is KeyringNotOpenException) SyncProblem.LOCKED else SyncProblem.SIGN_IN.takeIf { _ -> it.getOrNull() == null } }
            }
            problem?.let { e.named to it }
        }.toMap()
    }

    /**
     * The name [email]'s mail goes out under: the account's own (an alias's is its account's), else the one name for every
     * account, else null (the outbox then uses the provider's name for the user, or the address alone). None for someone
     * else's address an account may send as (#275): the person's name isn't its. [sender]: the account that sends it, whose
     * name comes first, as two accounts may have the same address.
     */
    fun nameOf(email: String, sender: String? = null): String? {
        val address = email.trim().lowercase()
        val all = list.all()
        val its = all.firstOrNull { it.id == sender && (it.email == address || address in it.aliases) } ?: all.firstOrNull { it.email == address } ?: all.firstOrNull { address in it.aliases }
        if (its == null && all.any { address in it.sendsAs }) return null
        return its?.name ?: preferences.get().name
    }

    /** Sets the one name every account sends as, unless it has its own; blank for none. Gives the settings as they now are. */
    fun setName(name: String?): PreferenceValues = preferences.update { it.copy(name = oneLineName(name)) }

    /**
     * Once, at start, from before there was one name for every account: when no one name is set and every account
     * that has a name has the same one, that name becomes the one name and the accounts' own are cleared, so each
     * account sends as before. Names that differ stay as each account's own. Later starts change nothing, so an
     * override set since is never taken for the one name.
     */
    @Synchronized
    fun adoptOneName() {
        val prefs = preferences.get()
        if (prefs.oneNameAdopted) return
        val names = list.all().mapNotNull { it.name }.distinct()
        val moved = prefs.name == null && names.size == 1
        // The one name is kept first: stopped between the two writes, the accounts still have their own, the same name.
        preferences.update { it.copy(name = if (moved) names.single() else it.name, oneNameAdopted = true) }
        if (moved) {
            list.update { now -> now.map { it.copy(name = null) } }
            log("Every account had the same name: it is now the one name for all of them")
        }
    }

    /** Starts a sign-in, to [email]'s account if given; gives the address of Google's page. [done] hears the account signed in, or why not. */
    fun signIn(email: String? = null, done: (Result<AccountView>) -> Unit = {}): String = ask(null, ::add, done, email)

    /**
     * Starts a sign-in to a Microsoft account; gives the address of Microsoft's page. [again]: the address of one Mail
     * has, signed in to again. [done] hears the account signed in, or why not. Its progress is [signInState], as Google's.
     */
    fun signInMicrosoft(again: String? = null, done: (Result<AccountView>) -> Unit = {}): String {
        val ms = microsoft ?: throw IllegalStateException("Mail has no Microsoft client to sign in with")
        signIn?.cancel()
        val attempt = Any()
        latest = attempt
        signInState = SignInState("waiting")
        return ms.start(again) { result ->
            val added = result.mapCatching { keyring.settle(); keepMicrosoft(it) }
            added.exceptionOrNull()?.let { log("A sign-in didn't finish (${(it.cause ?: it).javaClass.simpleName})") }
            if (latest === attempt) signInState = added.fold(
                { SignInState("signed-in", email = it.email) },
                { SignInState("failed", error = (it as? SignInFailed)?.message ?: "Mail couldn't finish signing in. Try again in a moment.") },
            )
            done(added)
        }
    }

    /** A finished Microsoft sign-in kept as [keep] keeps Google's: the keyring, the list, the store, then its work. */
    @Synchronized
    private fun keepMicrosoft(signed: SignedIn): AccountView {
        val email = signed.email.lowercase()
        checkFits(signed)
        val entry = AccountEntry(email, provider = "microsoft")
        try {
            signIns.putToken(entry.secretName, signed.token)
        } catch (e: SecretNotKeptException) {
            throw SignInFailed(notKept(e, "sign-in"), e)
        }
        list.update { it.with(entry) }
        if (store.account(entry.id) == null) store.saveAccount(AccountNode(id = entry.id, provider = "microsoft", email = email, subjectsJoined = true))
        startKept(list.all().first { it.id == entry.id })
        log("Signed in as $email (Microsoft)")
        return all().first { it.id == entry.id }
    }

    /** The work of [entry], whose sign-in was just kept. The window is told, as it may have given up waiting for it, or be a new one (#844). */
    private fun startKept(entry: AccountEntry) = try {
        signedInAt[entry.id] = clock.next()
        // Until its work has it ([replaceWork]).
        outdated += entry.id
        start(entry)
    } catch (_: KeyringNotOpenException) {
        // Locked just after it was kept: its work starts once that is open ([opened]), in place of any with the sign-in before.
        runs.remove(entry.id)?.stop()
    } catch (e: Exception) {
        // Kept and listed, so it starts once it is given back; any work with the sign-in before goes on until then. The person is told it failed, as before.
        keyring.later(::startUnstarted)
        throw e
    } finally {
        // Once its work is the new one: that before may say its sign-in was refused.
        store.changes.publish(Changes.Kind.ACCOUNTS, setOf(entry.id))
    }

    /**
     * Asks Google, in the browser, to let Mail read the contacts of [id] as well as its mail; gives the address of
     * Google's page, or null: no Google account of Mail's. Once Google says yes, they are on ([allowContacts]).
     * Refused, cancelled, cut off, or another account chosen there: nothing has changed, and the mail goes on with the
     * sign-in it has.
     */
    fun askContacts(id: String, done: (Result<AccountView>) -> Unit = {}): String? {
        val entry = list.all().firstOrNull { it.id == id && it.provider == "gmail" } ?: return null
        return ask(entry, { allowContacts(id, it) }, done)
    }

    /** Ends the asking for [id]'s contacts, if that is what is under way: nothing changes, whatever the browser still says. */
    @Synchronized
    fun cancelAskContacts(id: String) {
        val asking = signInState?.takeIf { it.state == "waiting" && it.contacts == id } ?: return
        latest = null
        signInState = asking.copy(state = "cancelled")
        signIn?.cancel()
    }

    /** A sign-in in the browser, with contacts too for [contactsOf]; what comes of it goes to [keep]. */
    private fun ask(contactsOf: AccountEntry?, keep: (SignedIn) -> AccountView, done: (Result<AccountView>) -> Unit, email: String? = null): String {
        val google = signIn ?: throw IllegalStateException("Mail has no OAuth client to sign in with")
        microsoft?.cancel()
        val id = contactsOf?.id
        // Only the latest sign-in says how it went: the one it ends ("a newer sign-in took its place") doesn't.
        val attempt = Any()
        latest = attempt
        signInState = SignInState("waiting", contacts = id)
        return google.start(contactsOf?.email, email) { result ->
            val added = result.mapCatching { keep(it) }
            added.exceptionOrNull()?.let { log("A sign-in didn't finish (${(it.cause ?: it).javaClass.simpleName})") }
            if (latest === attempt) signInState = added.fold(
                { SignInState("signed-in", email = it.email, contacts = id) },
                { SignInState("failed", error = (it as? SignInFailed)?.message ?: "Mail couldn't finish signing in. Try again in a moment.", contacts = id) },
            )
            done(added)
        }
    }

    /**
     * Google lets Mail read [id]'s contacts: [signed], a whole sign-in for its mail and its contacts both, takes the
     * place of the one it had in one write, and its work starts again with it. An access token in use goes on until then,
     * and the refresh token before stays good at Google: it isn't revoked, as that would end the whole grant, the new
     * one with it. One that can't be kept leaves the one before.
     */
    private fun allowContacts(id: String, signed: SignedIn): AccountView {
        keyring.ask()
        return keepAllowed(id, signed)
    }

    @Synchronized
    private fun keepAllowed(id: String, signed: SignedIn): AccountView {
        // Both are looked at under the lock: not signed out of meanwhile, nor cancelled as the answer came.
        val entry = list.all().firstOrNull { it.id == id } ?: throw SignInFailed("Mail was signed out of this account meanwhile, so nothing was changed.")
        if (signInState.let { it?.state != "waiting" || it.contacts != id }) throw SignInFailed("The sign-in was cancelled.")
        if (!signed.email.equals(entry.email, ignoreCase = true)) throw SignInFailed("That was another Google account, so nothing was changed.")
        checkFits(signed)
        try {
            signIns.putToken(entry.secretName, signed.token)
        } catch (e: Exception) {
            throw SignInFailed("Mail couldn't keep Google's permission, so this account's contacts stay off. Its mail works as before. If the system keyring is locked, unlock it and try again.", e)
        }
        startAllowed(entry)
        // Said while the lock is held: Cancel comes before all this, or finds it done.
        signInState = signInState?.takeIf { it.state != "waiting" || it.contacts != id } ?: SignInState("signed-in", email = entry.email, contacts = id)
        return all().first { it.id == id }
    }

    private fun checkFits(signed: SignedIn) = try {
        signIns.check(signed.token)
    } catch (e: SecretTooLargeException) {
        throw SignInFailed("Mail can't keep this sign-in: ${e.message}")
    }

    /**
     * A finished sign-in: its token in the keyring, the account in the list and the store, and its sync started, in place
     * of any it has ([start]). In that order, so whatever fails leaves the account's mail going on as it was. Never
     * at the same time as [remove], so signing in again to an account being signed out leaves it signed in.
     */
    fun add(signed: SignedIn): AccountView {
        // Before this object's lock is taken, here and in the others that may ask ([Keyring.ask]).
        keyring.settle()
        return keep(signed)
    }

    @Synchronized
    private fun keep(signed: SignedIn): AccountView {
        val email = signed.email.lowercase()
        // A sign-out of this address still withdrawing its access at Google finishes first: GoogleRevoke gives up within
        // about 15 s, so 30 s is ample. Past that the sign-in goes ahead anyway (a revoke still running might then end it).
        withdrawing[email]?.await(30, TimeUnit.SECONDS)
        checkFits(signed)
        // From here on a refresh by the work before can't replace it (SignIns).
        try {
            signIns.putToken(email, signed.token)
        } catch (e: SecretNotKeptException) {
            throw SignInFailed(notKept(e, "sign-in"), e)
        }
        list.update { it.with(AccountEntry(email)) }
        val id = Ids.account(email)
        if (store.account(id) == null) store.saveAccount(AccountNode(id = id, provider = "gmail", email = email, subjectsJoined = true))
        startKept(list.all().first { it.id == id })
        log("Signed in as $email")
        return all().first { it.id == id }
    }

    /**
     * Signs in to an IMAP account (Zoho Mail, iCloud Mail, another server): logs in once with [password] to check it,
     * trying each of the provider's ways in turn ([Presets.candidates]), then keeps the password in the keyring, the
     * account and the settings that worked in the list, makes it in the store, and starts its sync. Signing in again
     * to one Mail has (a new app password) replaces its password and keeps its name and mail.
     *
     * Throws [ImapSettingsException] for a request that can't be tried as it is, [ImapSignInException] when the server
     * turns the sign-in down or can't be reached; neither ever holds the password.
     */
    fun addImap(request: ImapRequest, password: String): AccountView {
        val email = Presets.checkEmail(request.email)
        val candidates = Presets.candidates(request)
        if (password.isEmpty()) throw ImapSettingsException("Enter the password Mail should sign in with.")
        try {
            signIns.checkPassword(password)
        } catch (e: SecretTooLargeException) {
            throw ImapSettingsException("Mail can't keep this password: ${e.message}")
        }
        // Outside the lock: a server can take seconds to answer, and other accounts' changes needn't wait.
        val settings = ImapConnection.check(candidates, password)
        keyring.settle()
        return addCheckedImap(AccountEntry(email, provider = "imap", imap = settings), password)
    }

    /** GNOME's accounts that Mail can have, by address: IMAP ones it reaches safely, and Google's. */
    fun gnomeAccounts(): List<GnomeAccountView> {
        val mine = list.all()
        return gnome?.list().orEmpty().mapNotNull { a ->
            val service = when {
                a.provider == "google" -> "Gmail"
                a.imap != null -> runCatching { Presets.label(Presets.found(a.imap)) }.getOrNull() ?: return@mapNotNull null
                else -> return@mapNotNull null
            }
            // One removed in GNOME and added there again has another id: offered, to go on with that.
            GnomeAccountView(a.id, a.email, if (a.imap == null) "google" else "imap", service, mine.any { it.email == a.email && it.provider == (if (a.imap == null) "gmail" else "imap") && !(a.imap != null && it.serversLost) && (it.gnome == null || it.gnome == a.id) })
        }.sortedBy { it.email }
    }

    /** Adds GNOME's IMAP account [id] as [addImap] does, but that its password stays GNOME's. Null: GNOME has no such account now. */
    fun addGnome(id: String): AccountView? {
        val (request, password) = try {
            val account = gnome?.ask()?.firstOrNull { it.id == id } ?: return null
            (account.imap ?: return null) to (gnome.password(id) ?: return null)
        } catch (e: Exception) {
            log("GNOME didn't give an account's password (${e.javaClass.simpleName})")
            throw ImapSettingsException("GNOME didn't give Mail this account's password. If your keyring is locked, unlock it, then try again.")
        }
        val settings = Presets.found(request)
        val email = Presets.checkEmail(request.email)
        refuseOwnPassword(email)
        try {
            ImapConnection.check(listOf(settings), password)
        } catch (e: ImapSignInException) {
            // Its words are for a password typed in Mail; this one is put right in GNOME.
            throw if (e.refused) ImapSignInException("${Presets.label(settings)} turned down the password GNOME has. Sign in to it again $IN_GNOME.", refused = true) else e
        }
        return addCheckedImap(AccountEntry(email, provider = "imap", imap = settings, gnome = id), password)
    }

    /** Why [what] wasn't kept, as the person is told: a keyring not answering is never passed over for the file ([Keyring.settle]). */
    private fun notKept(e: SecretNotKeptException, what: String) =
        if ((e.cause as? KeyringNotOpenException)?.state == KeyringState.MISSING) KEYRING_NOT_ANSWERING else "Mail couldn't keep this $what: ${e.message}"

    /** One signed in to by hand isn't replaced by GNOME's. */
    private fun refuseOwnPassword(email: String) {
        if (list.all().any { it.email == email && it.provider == "imap" && it.gnome == null && !it.serversLost }) throw ImapSettingsException("Mail already has $email.")
    }

    @Synchronized
    private fun addCheckedImap(entry: AccountEntry, password: String): AccountView {
        val email = entry.email
        val settings = entry.imap!!
        // Again, as it may have been signed in to by hand while its server was asked.
        if (entry.gnome != null) refuseOwnPassword(email)
        // In [add]'s order: whatever fails leaves the account's mail going on as it was.
        try {
            if (entry.gnome == null) signIns.put(entry.secretName, password)
        } catch (e: SecretNotKeptException) {
            throw ImapSettingsException(notKept(e, "password"))
        }
        addressBooks?.signedIn(entry.id)
        // The password it had from before its servers were lost: with GNOME's in use, signing out would leave it in the keyring.
        // Before the list says GNOME's: nothing uses it, and stopped or failing here, adding it again removes it.
        if (entry.gnome != null) list.all().firstOrNull { it.id == entry.id && it.serversLost }?.let(::removeSignIn)
        list.update { now -> now.with(entry).map { if (it.id == entry.id) it.copy(imap = settings, gnome = entry.gnome) else it } }
        if (store.account(entry.id) == null) store.saveAccount(AccountNode(id = entry.id, provider = "imap", email = email, subjectsJoined = true, siblingsJoined = true))
        startKept(list.all().first { it.id == entry.id })
        log("Signed in as $email (${Presets.label(settings)})")
        return all().first { it.id == entry.id }
    }

    /** [OnceOutbox.Outcomes.mayHaveGone]. */
    fun mayHaveGone(account: String?, request: SendRequest): Boolean = outcomes.mayHaveGone(account, request)

    /** Signing out goes on whatever happens to the file. */
    private fun forgetContacts(id: String) {
        dropPeople(id)
        forgetPreferences { it.copy(contactsOff = it.contactsOff - id, contactsOn = it.contactsOn - id) }
    }

    /** The settings [without] an account, if that changes anything. */
    private fun forgetPreferences(without: (PreferenceValues) -> PreferenceValues) {
        runCatching { if (preferences.get().let { without(it) != it }) preferences.update(without) }
            .onFailure { log("What the settings say of an account couldn't be removed (${it.javaClass.simpleName})") }
    }

    private fun dropPeople(id: String) {
        runCatching { addressBooks?.forget(id) }.onFailure { log("An account's contacts couldn't be removed (${it.javaClass.simpleName})") }
    }

    /**
     * Removes everything of [entry]'s on this computer. Its messages first, some at a time, each with their files and their
     * words in the search index, as other accounts' changes would wait for all of them (#678). What is left goes in one hold of
     * the store's lock, the list last: nothing of it is written between. A stop partway (the app killed), in either, leaves
     * it in the list, to sign out of again, rather than its mail hidden. Then the files of that last part, which nothing
     * names by now: the lock isn't kept for those. One that can't be deleted keeps none of the others. Any that this or a stop there leaves are found by [sweepFiles] after the next
     * start: [SIGNING_OUT] names them, written before the store forgets them, so they may go, however many, and no others.
     */
    private fun forget(entry: AccountEntry) {
        var left = 0
        var kept = emptyList<String>()
        // Before anything goes: Mail stopped before the erase is over finishes it at its next start ([eraseLeft]).
        runCatching { Files.write(files.root.resolve(ERASING), ByteArray(0)) }.onFailure { log("What is deleted may not be erased from the disk if Mail stops first (${it.javaClass.simpleName})") }
        try {
            store.removeMessages(entry.id, named = { if (it.isNotEmpty()) runCatching { nameSignedOut(it) } }) { ids, paths ->
                left += files.deleteEach(paths)
                // One that can't be written says so below, with the rest gone.
                runCatching { index?.removeMessages(ids) }
            }
            store.alone {
                // A draft of no account outlasts this one: it goes now if its message went, as nothing knows that after.
                store.writeUnwritten()
                outcomes.forget(entry.id)
                kept = store.transaction { store.removeAccount(entry.id).also { gone -> runCatching { nameSignedOut(gone) } } }
                store.forgetUnwritten(entry.id)
                index?.removeAccount(entry.id)
                list.update { now -> now.filterNot { it.id == entry.id } }
            }
            // Off the list: what else is kept of it goes, outside the store's lock (the AI's passages are written apart).
            runCatching { forgetQuietMoves() }.onFailure { log("What Mail noted of its changes in Gmail couldn't be removed (${it.javaClass.simpleName}): removed at the next start") }
            runCatching { signedOut(entry.id) }.onFailure { log("What Mail's AI kept of an account couldn't be removed (${it.javaClass.simpleName}): removed at the next start") }
            erase()
        } finally {
            // Also when the index or the list couldn't be written, and the account stays in the list: the store has forgotten these.
            left += files.deleteEach(kept)
            if (left > 0) log("$left files of ${entry.email} couldn't be deleted: tried again after the next start")
        }
    }

    /**
     * Signing out erases the account's data from disk, not only from Mail's view: once it is off the list, the people only
     * its mail named go ([MailStore.forgetUnnamedPeople], some at a time), then what SQLite kept of everything deleted goes
     * from the store and the search index too ([MailStore.erase], [SearchIndex.erase]); the AI's passages do that as they
     * forget it. Each part goes on whatever the one before did; one that fails is logged, by its kind only, and [ERASING]
     * stays, so the next start does it all again ([eraseLeft]).
     */
    private fun erase() {
        val people = runCatching { store.forgetUnnamedPeople() }.onFailure { log("Who only an account's mail named couldn't all be removed (${it.javaClass.simpleName})") }.isSuccess
        val kept = runCatching { store.erase().also { if (!it) log("What was deleted from the store isn't all erased from the disk yet (a read kept it in its log): done again at the next start") } }
            .onFailure { log("What was deleted from the store couldn't be erased from the disk (${it.javaClass.simpleName})") }.getOrDefault(false)
        val words = runCatching { (index?.erase() ?: true).also { if (!it) log("What was deleted from the search index is still in its log: a search kept it there") } }
            .onFailure { log("What was deleted from the search index couldn't be erased from the disk (${it.javaClass.simpleName})") }.getOrDefault(false)
        if (people && kept && words) runCatching { Files.deleteIfExists(files.root.resolve(ERASING)) }
    }

    /**
     * At the start: an erase that Mail stopping, or a read going on, kept from being over ([ERASING] still there) is done
     * now. Never throws.
     */
    @Synchronized
    fun eraseLeft() {
        if (Files.exists(files.root.resolve(ERASING))) erase()
    }

    /**
     * At the start, once its other work is done, and once per store: what Mail 0.1.8 and earlier left of the accounts they
     * signed out of ([eraseLeftoversNow]). Never throws.
     */
    @Synchronized
    fun eraseLeftovers() {
        runCatching { if (!store.leftoversErased()) eraseLeftoversNow() }
            .onFailure { log("What an earlier Mail left of accounts signed out of couldn't be erased (${it.javaClass.simpleName}): tried again at the next start") }
        if (Files.exists(files.root.resolve(ERASING))) erase()
    }

    /**
     * Mail 0.1.8 and earlier signed out without erasing: the account's deleted words stayed in the stores' free space and
     * logs, and the people only its mail named, its tombstones and what the others' noted of it stayed in the store. Done
     * once per store, as a sign-out now does it, for every account neither listed nor in the store: its words left in the
     * search index ([SearchIndex.removeAccount]) and what is left of it in the store go ([MailStore.eraseLeftovers], which
     * marks the store done), in one hold of the store's lock, then [erase] (the people, the store and the search index),
     * and the AI's passages are erased too. [ERASING] and the passages' own mark are written first, so Mail stopping
     * partway finishes it at the next start; before the store is marked, the next start does it all again.
     */
    private fun eraseLeftoversNow() {
        // The list read first: one that can't be read, or isn't written yet ([migrate] waiting for the keyring), leaves
        // it all, unmarked, for a later start, as an account signed in to might be taken for one signed out of.
        if (!list.exists()) return log("What an earlier Mail left of accounts signed out of isn't erased yet: their list isn't written (tried again at the next start)")
        val listed = list.all().map { it.id }
        Files.write(files.root.resolve(ERASING), ByteArray(0))
        runCatching { erasePassages() }.onFailure { log("What Mail's AI forgot before isn't erased from the disk yet (${it.javaClass.simpleName}): done as it is next opened") }
        val gone = store.alone {
            // Every account whose words a search index can have: no sign-in or sign-out goes on, as both hold this one's lock.
            val mine = store.accounts().mapTo(HashSet()) { it.id } + listed
            val words = index?.let { i -> (i.accounts() - mine).onEach(i::removeAccount).size } ?: 0
            store.eraseLeftovers(listed).also { if (words > 0) it["search index's accounts"] = words }
        }
        log("Erasing what an earlier Mail left on the disk of accounts signed out of" + if (gone.isEmpty()) "" else ": " + gone.entries.joinToString { (kind, n) -> "$n $kind" })
    }

    /**
     * Received mail's files the store doesn't know, removed ([FileSweep]): a while after the start, whoever's they are, and
     * on signing out. However many, when they are surely of an account signed out of: named so, or no account is left.
     * Never throws.
     */
    fun sweepFiles(atStart: Boolean = false) {
        val sweep = FileSweep(store, files)
        runCatching { sweep.run(signedOutFiles(), however = !atStart && list.all().isEmpty()) }
            .onSuccess { n -> sweep.why?.let { log("Files left over aren't removed: $it") }; if (n != null && n > 0) log("Removed $n files left over from before") }
            .onFailure { log("Looking for files left over stopped (${it.javaClass.simpleName})") }
        // Those still there, and not the mail's of an account signed in to again, are for the next start.
        runCatching {
            store.alone {
                val there = signedOutFiles().filter { Files.exists(files.root.resolve(it), LinkOption.NOFOLLOW_LINKS) }
                saveSignedOut(if (there.isEmpty()) emptySet() else there - store.contentPaths())
            }
        }
    }

    /**
     * The files named in [SIGNING_OUT], read and written with the store's lock held, but for a look. A line a disk damaged
     * names none, and keeps nothing from going.
     */
    private fun signedOutFiles(): Set<String> = files.root.resolve(SIGNING_OUT).let { mark ->
        if (Files.exists(mark)) Files.readAllLines(mark, Charsets.ISO_8859_1).filterTo(HashSet(), SIGNED_OUT::matches) else emptySet()
    }

    /** Names [paths] too, about to be forgotten by the store, and those named before that are still there. */
    private fun nameSignedOut(paths: Collection<String>) =
        saveSignedOut(signedOutFiles().filter { Files.exists(files.root.resolve(it), LinkOption.NOFOLLOW_LINKS) } + paths)

    private fun saveSignedOut(paths: Collection<String>) {
        val mark = files.root.resolve(SIGNING_OUT)
        if (paths.isEmpty()) Files.deleteIfExists(mark) else writeOwnerOnly(mark, paths.joinToString("\n").toByteArray())
    }

    /** Sets the name [id] sends as, over the one name for every account; blank for none (the one name then). */
    fun rename(id: String, name: String?): AccountView? {
        val clean = oneLineName(name)
        var found = false
        list.update { now -> now.map { if (it.id == id) it.copy(name = clean).also { found = true } else it } }
        return if (found) all().firstOrNull { it.id == id } else null
    }

    /** Signs out of [id] (see [signOut]); false when there's no such account. */
    fun remove(id: String): Boolean = signOut(id) != null

    /**
     * What signing out did: [revoked] whether Mail's access at Google was withdrawn (false: the user removes it there).
     * Always true for an IMAP account, which has none to withdraw. False for a Microsoft account: Microsoft has no way
     * for an app like Mail to withdraw one sign-in of its own, so its refresh token is only forgotten here (it lapses
     * after 90 days unused), and the person removes Mail's access in their account if they want it gone there too. [left]: the name of its keyring entry, when that may still be
     * there (locked, say): Mail removes it once it can ([removeLeft]). [at]: when; a sign-in to it after is later (#844).
     */
    data class SignedOut(val revoked: Boolean, val left: String? = null, val at: RunTime? = null)

    /** The drafts signing out would delete for good ([draftsNotCopied]): how many, and how many of them another device may have sent (#179). */
    data class DraftsLeft(val notCopied: Int, val maybeSent: Int)

    /**
     * Before signing out of [id]: its drafts copied to its own Drafts now, [copyDraftsWithin] at most, and how many still
     * aren't there as they are here (too large, just written, deleted, changed or sent there since), which signing out would delete for good (#66).
     * Null: no such account. Only a copy its server just said is there counts as one: throws an IOException when it didn't say of
     * each (offline, too slow, its sign-in refused), as the count could be too low. [unsaved]: its drafts the page couldn't
     * save here, too large to keep (#445), so not there as they are here whatever the server says: counted once each, an
     * earlier version kept here or not.
     */
    fun draftsNotCopied(id: String, unsaved: Collection<String> = emptyList()): DraftsLeft? {
        if (id !in ids()) return null
        val seen = runs[id]?.drafts?.flush(copyDraftsWithin.toMillis(), look = true).orEmpty()
        val (copied, not) = store.draftsCopied(id)
        if (!seen.keys.containsAll(copied)) throw java.io.IOException("not every draft's copy could be looked at")
        // Changed or sent there since, the server's may not say what the one here does.
        val left = (not + copied.filter { seen[it] != CopyState.SAME } + unsaved).toSet()
        return DraftsLeft(left.size, left.count { seen[it] == CopyState.SENT || store.draft(it)?.sentAs != null })
    }

    /** What signing out could lose of an account's Sent ([copiesNotInSent]): the messages that went and aren't in it, and those still being sent, whose copies come after (#574). */
    data class CopiesLeft(val notInSent: Int, val sending: Int)

    /**
     * Before signing out of [id]: the copies in its Sent that Mail still has to make (an IMAP account's: its server away as the
     * message went, say) are made now, [copyDraftsWithin] at most, and how many still aren't, which signing out would lose
     * for good (#571): the messages went, but Sent wouldn't have them. A message still being sent is waited for as long, then
     * counted apart. Null: no such account.
     */
    fun copiesNotInSent(id: String): CopiesLeft? {
        if (id !in ids()) return null
        runs[id]?.fileCopies?.invoke(copyDraftsWithin.toMillis())
        // In this order: one taken meanwhile is in both, never in neither.
        val sending = outcomes.handing(id)
        return CopiesLeft(outcomes.notFiled(id).size, sending)
    }

    /**
     * Signs out of [id]: its work stopped, its sign-in and its mail on this computer gone, then Mail's access at Google
     * withdrawn with the sign-in it had. Last, so no sync still running sees its sign-in refused and asks to sign
     * in again; a failure (offline, say) still signs out. Null when there's no such account.
     */
    fun signOut(id: String): SignedOut? = try {
        signOutNow(id)
    } finally {
        // Done or failed: a window that gave up waiting for the answer, or a new one, asks who is listed now (#844).
        store.changes.publish(Changes.Kind.ACCOUNTS, setOf(id))
    }

    private fun signOutNow(id: String): SignedOut? {
        val entry = list.all().firstOrNull { it.id == id } ?: return null
        if (entry.gnome == null) keyring.ask()
        val provider = entry.provider
        val (email, token, latch, gmail, left, at) = forgetAccount(id) ?: return null
        sweepFiles()
        // An IMAP account's password is only forgotten: there is no access at the provider to withdraw, so nothing failed.
        // A Microsoft account's refresh token is only forgotten too, but its access stays at Microsoft until removed there.
        if (!gmail) return SignedOut(revoked = provider != "microsoft", left, at)
        // Outside the lock: Google may take seconds to answer, and other accounts' changes needn't wait for it.
        val revoked = try {
            revoke != null && token != null && revoke.invoke(token)
        } finally {
            if (latch != null) {
                withdrawing.remove(email, latch)
                latch.countDown()
            }
        }
        if (revoke != null) log(if (revoked) "Withdrew Mail's access to $email at Google" else "Couldn't withdraw Mail's access to $email at Google")
        return SignedOut(revoked, left, at)
    }

    /** What [forgetAccount] took away: the address, its sign-in, and the latch a sign-in to it waits on (see [withdrawing]); [left], as [SignedOut]'s. */
    private data class Forgotten(val email: String, val token: String?, val latch: CountDownLatch?, val gmail: Boolean, val left: String?, val at: RunTime)

    /** [entry]'s sign-in removed from the keyring; when that still has it, or doesn't say, it is written down in [LEFT_IN_KEYRING]. Gives the entry's name then. */
    private fun removeSignIn(entry: AccountEntry): String? {
        // GNOME's stays there: Mail never had it.
        if (entry.gnome != null) return null
        val why = try {
            signIns.delete(entry.secretName)
            // Nor is one left from a sign-out before, should this have been signed in to again since.
            runCatching { leftInKeyring().let { if (entry.secretName in it) saveLeft(it - entry.secretName) } }
            return null
        } catch (e: SecretNotRemovedException) {
            e.cause
        } catch (e: KeyringNotOpenException) {
            e
        }
        log("The sign-in for ${entry.email} may still be in the keyring (${why?.javaClass?.simpleName}): removed once that can be done")
        saveLeft(leftInKeyring() + entry.secretName)
        return "${KeyringSecrets.SERVICE}|${entry.secretName}"
    }

    /**
     * The sign-ins that signing out couldn't remove from the keyring, removed now it is open. Without [ask], asking nobody:
     * not tried where that may ask all the same ([Secrets.asksToRemove]), but left to [removeLeftNow].
     */
    private fun removeLeft(ask: Boolean = false) {
        val left = leftInKeyring()
        // Kept in a file now, the keyring with the others isn't here.
        if (left.isEmpty() || keyring.isFile || (!ask && keyring.asksToRemove)) return
        saveLeft(signedOutOf(left).filterTo(LinkedHashSet()) { runCatching { signIns.delete(it, ask) }.isFailure })
    }

    /** Those of [left] not of an account signed in to again since. One added from GNOME since has none of its own there: what is left is from before. */
    private fun signedOutOf(left: Set<String>): Set<String> = left - list.all().filter { it.gnome == null }.mapTo(HashSet()) { it.secretName }

    /** The entries of accounts signed out of that the keyring, open, still has, for Settings to offer to remove ([removeLeftNow]); none while it isn't open, as it is tried again then, nor while they can't be read: the accounts are given with them. */
    fun leftSignIns(): List<String> = if (keyring.state != KeyringState.OPEN) emptyList() else runCatching(::leftEntries).getOrDefault(emptyList())

    private fun leftEntries(): List<String> =
        if (keyring.isFile) emptyList() else leftInKeyring().let { if (it.isEmpty()) it else signedOutOf(it) }.map { "${KeyringSecrets.SERVICE}|$it" }

    /**
     * Tries them again, as the person asked: the keyring may ask them, to unlock it first should it be locked since. Gives those
     * still there, also while it isn't open. An account waiting for it is listed then ([listAgain]).
     */
    fun removeLeftNow(): List<String> {
        keyring.ask()
        return removeLeftAsked()
    }

    @Synchronized
    private fun removeLeftAsked(): List<String> {
        step("Removing what signing out left in the keyring") { removeLeft(ask = true) }
        step("Listing the accounts that were only in the store", ::listAgain)
        store.changes.publish(Changes.Kind.ACCOUNTS, ids().toSet())
        return leftEntries()
    }

    private fun leftInKeyring(): Set<String> = files.root.resolve(LEFT_IN_KEYRING).let { if (Files.exists(it)) Files.readAllLines(it).filterTo(LinkedHashSet()) { n -> n.isNotBlank() } else emptySet() }

    private fun saveLeft(names: Set<String>) {
        val file = files.root.resolve(LEFT_IN_KEYRING)
        if (names.isEmpty()) Files.deleteIfExists(file) else writeOwnerOnly(file, names.joinToString("\n").toByteArray())
    }

    /**
     * The order, which is what leaves nothing behind (#184):
     *
     *  1. The run stops ([AccountRun.stop]): marked, its fetches cut off, and the store's lock taken once, so that what was
     *     being written is in the store and nothing of the run's is written after, whichever of its threads still
     *     runs: a batch of headers being saved, a conversation being opened, a file fetched ahead.
     *  2. The sign-in goes: a run still in a call has none to go on with. One the keyring doesn't let go of now goes later ([removeLeft]).
     *  3. Everything of the account goes ([forget]): its messages some at a time; then, with the store's lock held throughout, the rest of
     *     the store's nodes, the search index, then the list; and after each the files those nodes named. The store's other writers (a label change, a send, a draft, a thumbnail, a
     *     sender's picture) look under that same lock whether the message or the account is still there, and write nothing.
     *     Then it is erased from the disk, not only from Mail's view ([erase]).
     *  4. Files the store doesn't know are looked for ([signOut]).
     *
     * All of 1 to 3 under this object's lock, which a sign-in takes too: it starts on an empty account, with a run of its
     * own that the old one's [AccountRun.stopped] says nothing about. Locks are always taken in that order: this, an
     * IMAP connection's or the pictures', the search index's against an erase ([SearchIndex.erasing]), the store's.
     */
    @Synchronized
    private fun forgetAccount(id: String): Forgotten? {
        val entry = list.all().firstOrNull { it.id == id } ?: return null
        // Read and marked in the lock: a sign-in to this address just before is the one signed out, and one after waits.
        // One that can't be read (a damaged entry) still signs out; there is just nothing to revoke with. An IMAP
        // account's password is never revoked anywhere: it is only forgotten here.
        val token = if (entry.provider == "gmail") runCatching { signIns.get(entry.secretName) }.getOrNull() else null
        // Its people first, as nothing of them waits for the mail's work to end.
        forgetContacts(id)
        // Left out of [all] once its sign-in has gone, and of [checkNow]; listed again, signed out, should forget fail, so it
        // can be signed out of again, or in to.
        leaving += id
        val left = try {
            runs.remove(id)?.stop(signedOut = true)
            sendersOpened.remove(id)
            // Its work has been told to stop, so it isn't noted again ([learnAliases]).
            forgetPreferences { it.copy(aliasesRead = it.aliasesRead - id) }
            // A refresh still in flight can't put the sign-in back after (SignIns).
            removeSignIn(entry).also { forget(entry) }
        } finally {
            leaving -= id
        }
        readComputerContacts()
        log("Signed out of ${entry.email}")
        // Marked last, still in the lock: a sign-out that failed above leaves no mark for signOut to clear, and so no
        // sign-in to the address waiting on it.
        val latch = if (revoke != null && token != null) CountDownLatch(1).also { withdrawing[entry.email] = it } else null
        // In the lock, and off the list: a sign-in after is later, and no list asked for before says so of this one.
        signedInAt.remove(id)
        return Forgotten(entry.email, token, latch, entry.provider == "gmail", left, clock.next())
    }

    internal companion object {
        /** Beside the store while an account is removed, and after if some of its files couldn't be: their names, hashes, a line each ([sweepFiles]). */
        const val SIGNING_OUT = "signing-out"

        /** Beside the store from when an account's mail starts going until it is erased from the disk too ([eraseLeft]). Empty. */
        const val ERASING = "erasing"

        /** Beside it while the keyring may still have the sign-in of an account signed out of: the entries' names, a line each ([removeLeft]). */
        const val LEFT_IN_KEYRING = "left-in-keyring"

        /** A sign-in refused as the keyring with the others doesn't answer: KeePassXC's Secret Service is only there while it runs, unlocked. */
        const val KEYRING_NOT_ANSWERING = "Mail keeps your sign-ins in your keyring, which isn't answering. If you use KeePassXC, open it and unlock its database, then try again."
        /** Where an account is signed in to again ([signInPlace]). */
        private const val IN_MAIL = "in Settings › Accounts"
        private const val IN_GNOME = "in GNOME’s Settings, under Online Accounts"

        /** A Microsoft account's service, in words (Outlook.com, Hotmail and Microsoft 365 alike). */
        const val MICROSOFT = "Outlook"

        /** How long an account's aliases are taken as they are before its provider is asked again ([learnAliases]). */
        private const val ALIASES_EVERY_NANOS = 3_600_000_000_000L

        private val SIGNED_OUT = Regex("[a-z]+/[0-9a-zA-Z./-]+")
    }
}
