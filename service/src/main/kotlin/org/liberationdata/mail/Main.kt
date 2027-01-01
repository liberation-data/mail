package org.liberationdata.mail

import org.liberationdata.mail.pictures.DomainIcons
import org.liberationdata.mail.pictures.Gravatar
import org.liberationdata.mail.pictures.HttpCrlFetcher
import org.liberationdata.mail.pictures.HttpsMarkFetcher
import org.liberationdata.mail.pictures.SystemTxtResolver
import org.liberationdata.mail.accounts.Keyring
import org.liberationdata.mail.accounts.elsewhere
import org.liberationdata.mail.accounts.openSecrets

import org.liberationdata.mail.accounts.findOAuthClient
import org.liberationdata.mail.accounts.findMicrosoftClient
import org.liberationdata.mail.accounts.microsoftClientFiles
import org.liberationdata.mail.accounts.MicrosoftSignIn
import org.liberationdata.mail.accounts.OnlineAccounts
import org.liberationdata.mail.graph.GraphClient
import org.liberationdata.mail.accounts.oauthClientFiles

import org.liberationdata.mail.accounts.GoogleSignIn

import org.liberationdata.mail.accounts.Accounts

import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Preferences
import org.liberationdata.mail.accounts.GoogleRevoke

import org.liberationdata.mail.ai.Ai
import org.liberationdata.mail.ai.Passages
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.api.FirstPages
import org.liberationdata.mail.contacts.AddressBooks
import org.liberationdata.mail.contacts.ComputerContacts
import org.liberationdata.mail.contacts.GnomeContacts
import org.liberationdata.mail.models.FornaxModels
import org.liberationdata.mail.models.FornaxRestart
import org.liberationdata.mail.models.ModelWork
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.ModelsStatus
import org.liberationdata.mail.models.ModelsWatch
import org.liberationdata.mail.models.RoleModels
import org.liberationdata.mail.models.ServerDiscovery
import org.liberationdata.mail.models.smokeTest
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.GmailOutbox
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.search.SmartMailboxes
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.SnippetRepair
import org.liberationdata.mail.store.FileSweep
import org.liberationdata.mail.store.Thumbs
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.OwnerOnly
import org.liberationdata.mail.store.QuietMoved
import org.liberationdata.mail.store.QuietRules
import org.liberationdata.mail.store.StoreInUseException
import org.liberationdata.mail.store.StoreLock
import org.liberationdata.mail.summaries.Readers
import org.liberationdata.mail.summaries.Summaries
import org.liberationdata.mail.summaries.SummariesAhead
import org.liberationdata.mail.sync.ContentFetcher
import org.liberationdata.mail.sync.ForgetContent
import org.liberationdata.mail.sync.SyncEngine
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/*
 * The Mail service.
 *
 *   mail-service sync                     sync once (the first sync, carried on if stopped, or incremental) and exit
 *   mail-service bodies                   fetch bodies and attachments' names (newest first), and the last 14 days'
 *                                         files, until none are left, and exit
 *   mail-service serve [--port 5198]      the API on 127.0.0.1, syncing at start and every --every seconds (120),
 *                                         fetching bodies and files in the background
 *                      [--no-sync]        the API alone, over what is stored
 *                                         One at a time on a store (store/StoreLock.kt): a second waits 10 s, then exits with 75
 *   mail-service status                   counts in the store
 *   mail-service models [--try]           whether Fornax4j runs on this computer, and each role's model; --try asks
 *                                         the chat and embedding models one small thing each
 *
 * The database is ~/.local/share/mail/mail.db (MAIL_DB to change it), in a directory only its owner can read; HTML
 * bodies and files are beside it (bodies/, files/), and the search index (search.db), the AI's passages (passages.db, ai/Passages.kt) and serve's lock (mail.db.lock). The OAuth token is
 * ~/.config/mail/token.json (MAIL_TOKEN), refreshed in place. MAIL_GMAIL_UNITS (a Gmail account's
 * quota units a second as Google counts them, 85, see gmail/GmailCall.kt; it counted 5 a message until 2026-12) and
 * MAIL_GMAIL_CONCURRENCY (requests at once, 4) set how hard the sync pulls. ~ is the
 * home folder of the user's account, whatever HOME says, or the one the app gives (-Duser.home, electron/service.cjs). The models run in a separate
 * Fornax4j server this user's apps share on this computer, found by fornax-api (models/ServerDiscovery.kt; FORNAX_DATA_DIR moves it).
 */

private val home: Path = Path.of(System.getProperty("user.home"))
private val dbFile: Path = System.getenv("MAIL_DB")?.takeIf { it.isNotEmpty() }?.let(Path::of) ?: home.resolve(".local/share/mail/mail.db")
private val tokenFile: Path = System.getenv("MAIL_TOKEN")?.takeIf { it.isNotEmpty() }?.let(Path::of) ?: home.resolve(".config/mail/token.json")
/**
 * The account's own home folder, [home] unless the app gave another: a person's own OAuth clients may be there (#646). [home]
 * too where its name is no path: Windows gives Java a "?" for each letter its code page doesn't have.
 */
private val accountHome: Path = runCatching { Path.of(accountHome()) }.getOrDefault(home)
/** Where Mail's OAuth client with Google may be, for signing in from the app (oauthClientFiles: the order they're tried). */
private val clientFiles: List<Path> = oauthClientFiles(System::getenv, home, accountHome)
/** Where Mail's Microsoft client may be (microsoftClientFiles): with none, Microsoft accounts can't be added. */
private val microsoftFiles: List<Path> = microsoftClientFiles(System::getenv, home, accountHome)

private val dataDir: Path get() = dbFile.toAbsolutePath().parent
private val concurrency: Int get() = System.getenv("MAIL_GMAIL_CONCURRENCY")?.toInt() ?: 4

/** The accounts, once they are known: what [say] names them by. */
@Volatile private var logNames = LogNames { emptyList() }

/** A line in the log, with no mail address in it ([LogNames]). */
private fun say(msg: String) = println("${LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))} ${logNames.without(msg)}")

fun main(args: Array<String>) {
    val command = args.firstOrNull() ?: "serve"
    val opts = args.drop(1)
    fun opt(name: String): String? = opts.indexOf(name).takeIf { it >= 0 }?.let { opts.getOrNull(it + 1) }
    when (command) {
        "sync" -> openStore().use { store ->
            SearchIndex(dataDir.resolve("search.db")).use { index ->
                val engine = SyncEngine(gmail(), store, concurrency = concurrency, log = ::say, forget = ForgetContent(store, ContentFiles(dataDir), index))
                val started = System.currentTimeMillis()
                engine.run()
                say("Sync done in ${(System.currentTimeMillis() - started) / 1000}s")
                printCounts(store, engine.account)
            }
        }
        "bodies" -> openStore().use { store ->
            val account = store.accounts().firstOrNull()?.id ?: return say("No account synced yet: run sync first")
            SearchIndex(dataDir.resolve("search.db")).use { index ->
                ContentFetcher(gmail(), store, ContentFiles(dataDir), index, concurrency = concurrency, log = ::say).use { content ->
                    store.resummarise(account).takeIf { it > 0 }?.let { say("Summarised $it threads again") }
                    val started = System.currentTimeMillis()
                    content.runOnce(account)
                    say("Bodies done in ${(System.currentTimeMillis() - started) / 1000}s")
                }
            }
            printCounts(store, account)
        }
        "serve" -> {
            OwnerOnly.dir(dataDir)
            storeLock = try {
                StoreLock.take(dbFile, ::say)
            } catch (e: StoreInUseException) {
                System.err.println(e.message)
                exitProcess(STORE_IN_USE)
            }
            val store = openStore()
            val port = opt("--port")?.toInt() ?: 5198
            val every = (opt("--every")?.toLong() ?: 120L) * 1000
            val files = ContentFiles(dataDir)
            val index = SearchIndex(dataDir.resolve("search.db"))
            val preferences = Preferences(dataDir.resolve("preferences.json"))
            // The local models, on a Fornax4j server found on this computer (started by Mail only with the launcher Fornax4j's install names: ModelsWatch, Start Fornax4j and Check again), and the
            // background queue for model work nobody waits for.
            val discovery = ServerDiscovery(log = ::say)
            val models = models(preferences, discovery)
            val modelWork = ModelWork(models, log = ::say).start()
            // The window's first pages before the start's own work: each account's first sync round and content fetch,
            // and the passes below, wait until they are out (issue #37).
            val firstPages = FirstPages()
            // Each account's sign-in in the system keyring; the accounts and their names beside the store.
            val list = AccountList(dataDir.resolve("accounts.json"))
            logNames = LogNames { list.known }
            // A file only when the sign-ins Mail lists aren't in a keyring: while they are, a sign-in waits for that keyring too.
            val keyring = Keyring({ openSecrets(dataDir.resolve("sign-ins.json"), ::say) { list.elsewhere(it) } })
            // On Linux it may wait for the person, so it is opened once the service answers (startAll, below). Elsewhere, and
            // where a file is asked for, it answers at once.
            if (System.getProperty("os.name") != "Linux" || System.getenv("MAIL_SECRETS") == "file") keyring.open()
            // GNOME's accounts and address books. Never where a file is asked for: tests, which don't reach the person's own.
            val desktopAsked = System.getProperty("os.name") == "Linux" && System.getenv("MAIL_SECRETS") != "file"
            val aiMade = AtomicReference<Ai>()
            val accounts = Accounts(
                store = store,
                secrets = keyring,
                list = list,
                preferences = preferences,
                quietMoved = QuietMoved(dataDir.resolve(QuietMoved.FILE)),
                quietRules = quietRules::get,
                revoke = GoogleRevoke(),
                // Senders' pictures: BIMI records through the system's DNS, mark certificates over HTTPS, their CAs'
                // CRLs over http:// (Settings › Privacy).
                pictureDns = SystemTxtResolver(),
                pictureMarks = HttpsMarkFetcher(),
                pictureCrls = HttpCrlFetcher(),
                pictureSources = listOf(Gravatar(), DomainIcons()),
                files = files,
                index = index,
                gmailFor = { GmailClient(OAuthToken(it), log = ::say) },
                signIn = findOAuthClient(clientFiles, ::say)?.let { GoogleSignIn(it) },
                microsoft = findMicrosoftClient(microsoftFiles, ::say)?.let { MicrosoftSignIn(it) },
                graphFor = { GraphClient(OAuthToken(it, keepAccess = false), log = ::say) },
                concurrency = concurrency,
                everyMillis = every,
                sync = "--no-sync" !in opts,
                log = ::say,
                firstPages = firstPages,
                // iCloud's, Zoho's and Google's address books, read only, once the window's first pages are out (#163, #178).
                addressBooks = AddressBooks(dataDir.resolve("contacts"), log = ::say, startAfter = { firstPages.await(it) }),
                gnome = if (desktopAsked) OnlineAccounts() else null,
                computerContacts = if (desktopAsked) ComputerContacts(GnomeContacts(), log = ::say, startAfter = { firstPages.await(it) }) else null,
                // The AI's passages of it, once the AI is made (below); till they are open, their opening forgets them.
                signedOut = { aiMade.get()?.forgetAccount(it) },
                // What they forgot before, erased: now if they are open, else as they are opened.
                erasePassages = { Passages.owe(dataDir.resolve(Passages.FILE)); aiMade.get()?.erasePassages() },
            )
            // A sign-in from before the app could sign in (token.json) moves into the keyring, once.
            accounts.migrate(tokenFile)
            // From a name on each account to one name for all, once.
            accounts.adoptOneName()
            runCatching { accounts.forgetQuietMoves() }.onFailure { say("What Mail noted of its changes in Gmail couldn't be read or written: ${it.javaClass.simpleName}") }
            // The app's secret for this run: without one, this service changes nothing (ApiServer).
            val secret = System.getenv("MAIL_SERVICE_SECRET")?.takeIf { it.length >= 32 }
            store.accounts().forEach { a -> store.resummarise(a.id).takeIf { it > 0 }?.let { say("Summarised $it threads again") } }
            // Written as a long conversation is opened (#12), or ahead of that (below), and only with a Fornax4j running.
            // Who reads the mail, by the names it calls them (#783), for the summaries.
            val readers = Readers(store, accountName = { accounts.nameOf(it) }, log = ::say)
            val summaries = Summaries(store, files, models, modelWork, preferences, ::say, readers = readers::of)
            runCatching { summaries.keepOn() }.onFailure { say("Summaries may be off until the next start, as whether they were on couldn't be read or saved: ${it.javaClass.simpleName}") }
            runCatching { summaries.dropOld() }.onSuccess { if (it > 0) say("Removed $it summaries another model wrote, or an older Mail: they are written again") }
                .onFailure { say("Summaries of another model stay until the next start: ${it.javaClass.simpleName}") }
            val api = ApiServer(store, null, port, files = files, search = index, secret = secret, accounts = accounts, models = models, restart = FornaxRestart(models, discovery, log = ::say), summaries = summaries, smartMailboxes = SmartMailboxes(dataDir.resolve(SmartMailboxes.FILE)), quietRules = quietRules, firstPages = firstPages, log = ::say,
                // The shutdown hook below runs, as on SIGTERM. On a thread of its own: exit waits for the hook.
                stopService = { Thread.ofPlatform().name("stop").start { exitProcess(0) } })
            api.start()
            say("Mail service on http://127.0.0.1:$port/api/")
            // While the app opens its window: the Inbox's first page read once, so the window's own isn't the first.
            Thread.ofPlatform().daemon().name("warm").start { api.warm() }
            accounts.startAll()
            // Mail's AI (#714): Embabel and Dice, loaded at the lowest priority once the window's first pages are out, as
            // the start's other background work. Nothing waits for it; no feature uses it yet beyond Ai.propositions (#713).
            // The reader's own addresses in [ids]' accounts, in lower case: who a summary, or the AI, calls "you".
            val mine = { ids: Collection<String> -> (ids.map(Ids::emailOf) + ids.flatMap(accounts::aliasesOf)).mapTo(HashSet()) { it.lowercase() } }
            val ai = Ai(models, messagesOf = { id ->
                val shown = accounts.ids().toSet()
                store.thread(id)?.takeIf { it.account in shown && it.mailbox != null }?.let { summaries.ownMessages(it, shown, mine(shown)) }
            }, log = ::say, openPassages = { Passages(dataDir.resolve(Passages.FILE)) }, accounts = accounts::kept).also(aiMade::set).start { firstPages.await() }
            // New mail wakes each account's content fetch, so a body is there by the time it is opened.
            store.changes.listen { kind, _ -> if (kind == Changes.Kind.MAIL) accounts.runs().forEach { it.content.wake() } }
            // Snippets kept from before they were made without markup (#27): made again once, in the background.
            val snippetRepair = Thread.ofPlatform().daemon().name("snippet-repair").priority(Thread.MIN_PRIORITY).start {
                runCatching {
                    firstPages.await()
                    SnippetRepair(store, files, index, ::say).run()
                }
                    .onFailure { say("Making old snippets again stopped: ${it.javaClass.simpleName}") }
            }
            // The Inbox and Quiet by the person's rules (#428), which a Mail from before them sorts without.
            val quietRulesKept = Thread.ofPlatform().daemon().name("quiet-rules").priority(Thread.MIN_PRIORITY).start {
                runCatching {
                    firstPages.await()
                    store.applyQuietRules().takeIf { it > 0 }?.let { say("Sorted $it conversations again by the rules over Quiet") }
                }.onFailure { say("Sorting by the rules over Quiet stopped: ${it.javaClass.simpleName}") }
            }
            // Junk in a conversation that isn't in Junk (#856), which a Mail from before that leaves there, shown nowhere.
            val junkApart = Thread.ofPlatform().daemon().name("junk-apart").priority(Thread.MIN_PRIORITY).start {
                runCatching {
                    firstPages.await()
                    store.keepJunkApart().takeIf { it > 0 }?.let { say("Listed the junk of $it conversations in Junk") }
                }.onFailure { say("Listing the junk of conversations stopped: ${it.javaClass.simpleName}") }
            }
            // Each place's listings, for a store from before them (#359): made once, in the background; till then each list page reads every thread of its place.
            // Once made, checked at each start against the threads, which a Mail from before them may have changed.
            val listings = Thread.ofPlatform().daemon().name("listings").priority(Thread.MIN_PRIORITY).start {
                runCatching {
                    firstPages.await()
                    store.keepListings().takeIf { it > 0 }?.let { say("Listed $it threads in their places") }
                }.onFailure { say("Listing threads in their places stopped: ${it.javaClass.simpleName}") }
            }
            // Who is in the mail, for Compose's suggestions (#152).
            val peopleFirst = Thread.ofPlatform().daemon().name("people-first").priority(Thread.MIN_PRIORITY).start {
                runCatching {
                    firstPages.await()
                    api.warmPeople()
                }.onFailure { say("Reading who is in the mail stopped: ${it.javaClass.simpleName}") }
            }
            // Who each thread's mail is from and to, counted by address, for a store from before them (#360): made once,
            // in the background; till then the suggestions read every message. Once made, checked at each start.
            val peopleKept = Thread.ofPlatform().daemon().name("people").priority(Thread.MIN_PRIORITY).start {
                runCatching {
                    firstPages.await()
                    store.keepPeople().takeIf { it > 0 }?.let { say("Counted who $it threads are from and to") }
                }.onFailure { say("Counting who the mail is from and to stopped: ${it.javaClass.simpleName}") }
            }
            // What the sync's own reads find, for a store from before it was kept (#362): made once, in the background; till
            // then each round reads every message of the account, as before. Once made, checked at each start.
            val readsKept = Thread.ofPlatform().daemon().name("reads").priority(Thread.MIN_PRIORITY).start {
                runCatching {
                    firstPages.await()
                    store.keepReads().takeIf { it > 0 }?.let { say("Kept what the sync reads for $it threads") }
                }.onFailure { say("Keeping what the sync reads stopped: ${it.javaClass.simpleName}") }
            }
            // When each message and file is from, for a store from before they were found by it (#361): made once, in the
            // background; till then a search with no words reads all of an account's. Checked at each start.
            val timeSpans = Thread.ofPlatform().daemon().name("time-spans").priority(Thread.MIN_PRIORITY).start {
                runCatching {
                    firstPages.await()
                    store.keepTimeSpans().takeIf { it > 0 }?.let { say("Kept when $it messages and files are from") }
                }.onFailure { say("Keeping when the mail is from stopped: ${it.javaClass.simpleName}") }
            }
            // A sign-out's erase from the disk that Mail stopping kept from being over, done once the first pages are shown.
            val eraseLeft = Thread.ofPlatform().daemon().name("erase-left").priority(Thread.MIN_PRIORITY).start {
                runCatching { firstPages.await(); accounts.eraseLeft() }
            }
            // Summaries of conversations or messages no longer here.
            val summarySweep = Thread.ofPlatform().daemon().name("summary-sweep").priority(Thread.MIN_PRIORITY).start {
                runCatching {
                    firstPages.await()
                    store.sweepSummaries().takeIf { it > 0 }?.let { say("Removed $it summaries of mail no longer here") }
                }.onFailure { say("Removing summaries of mail no longer here stopped: ${it.javaClass.simpleName}") }
            }
            // Once per store, what an earlier Mail's sign-outs left there (#826): once the start's own work above is done,
            // so it doesn't hold them up.
            val startWork = listOf(snippetRepair, quietRulesKept, junkApart, listings, peopleFirst, peopleKept, readsKept, timeSpans, eraseLeft, summarySweep)
            Thread.ofPlatform().daemon().name("erase-leftovers").priority(Thread.MIN_PRIORITY).start {
                runCatching { startWork.forEach(Thread::join); accounts.eraseLeftovers() }
            }
            // Thumbnails for the files kept before they were made: once, newest first, in small batches, a minute after
            // the start so the first sync goes first.
            Thread.ofPlatform().daemon().name("thumbnail-backlog").priority(Thread.MIN_PRIORITY).start {
                runCatching {
                    Thread.sleep(60_000)
                    Thumbs(store, files, ::say).backlog()
                }.onFailure { say("Thumbnails for files kept before stopped: ${it.javaClass.simpleName}") }
            }
            // Files to send that no draft or message names any more, removed a day after: at start, once it is over, and daily.
            Thread.ofPlatform().daemon().name("outgoing-sweep").priority(Thread.MIN_PRIORITY).start {
                Thread.sleep(120_000)
                while (true) {
                    runCatching { accounts.outgoing.sweep() }
                        .onSuccess { if (it > 0) say("Removed $it files that were attached and no longer are") }
                        .onFailure { say("Removing files no longer attached stopped: ${it.javaClass.simpleName}") }
                    Thread.sleep(24 * 60 * 60_000L)
                }
            }
            // Received mail's files that a crash left and the store doesn't know: once, when those of the last run are old enough to go.
            Thread.ofPlatform().daemon().name("file-sweep").priority(Thread.MIN_PRIORITY).start {
                Thread.sleep(FileSweep.AGE.plusMinutes(5).toMillis())
                accounts.sweepFiles(atStart = true)
            }
            // Fornax4j looked for now (started if none runs and its install names a launcher), then every 30 s: work held
            // back for want of it goes on once it is found.
            val watch = ModelsWatch(models, found = modelWork::wake).start()
            // Recent long conversations summarised before they are opened, from five minutes after the start (#659).
            val ahead = SummariesAhead(store, summaries, shown = { accounts.ids().toSet() },
                mine = mine, log = ::say).start()
            Runtime.getRuntime().addShutdownHook(Thread {
                // Quitting (the app's SIGTERM, or POST /api/stop on Windows, 5 s before it kills): drafts not yet in their accounts' Drafts go now (#43).
                runCatching { accounts.flushDrafts(3_000) }
                watch.close()
                ahead.close()
                modelWork.close()
                ai.close()
            })
        }
        "models" -> {
            val models = models(Preferences(dataDir.resolve("preferences.json")))
            val status = models.status(check = true)
            say(status.said())
            status.roles.forEach { r ->
                say("  ${r.role}: ${r.title ?: r.model} (${r.model})${when (r.available) { true -> if (r.loaded) ", loaded" else ", on this computer"; false -> ", not downloaded: fornax pull ${r.model}"; null -> "" }}")
            }
            if ("--try" in opts && status.state == ModelsStatus.RUNNING) smokeTest(models).forEach(::say)
        }
        "status" -> openStore().use { store -> printCounts(store, store.accounts().firstOrNull()?.id) }
        else -> {
            System.err.println("Usage: mail-service sync | bodies | serve [--port 5198] [--every 120] [--no-sync] | status | models [--try]")
            exitProcess(2)
        }
    }
}

/** The service's own, until it ends: kept here, as a lock nothing refers to is closed by the garbage collector. */
@Suppress("unused")
private var storeLock: StoreLock? = null

/** What the service exits with when another has the store; the app tells it by this (STORE_IN_USE in electron/service.cjs). */
private const val STORE_IN_USE = 75

/** What keeps mail out of Quiet (#428), beside the store. */
private val quietRules by lazy { QuietRules(dataDir.resolve(QuietRules.FILE)) }

private fun openStore(): MailStore {
    val dir = dbFile.toAbsolutePath().parent
    OwnerOnly.dir(dir)
    // Not known, as the disk doesn't give them: sorted as filed till they are asked for again.
    return MailStore(dbFile, ::say).also { it.quietRules = { runCatching { quietRules.get().rules }.getOrDefault(emptyList()) } }
}

/** The models on the Fornax4j server found on this computer, each role's model as preferences.json says, else the default. */
private fun models(preferences: Preferences, discovery: ServerDiscovery = ServerDiscovery(log = ::say)): FornaxModels =
    FornaxModels(discovery, roles = { RoleModels.withOverrides(preferences.get().models) }, log = ::say)

private fun gmail() = GmailClient(OAuthToken(tokenFile), log = ::say)

private fun printCounts(store: MailStore, account: String?) {
    if (account == null) return say("No account synced yet")
    val a = store.account(account)
    val stored = store.stored(account)
    val c = stored.counts
    say("Mailbox: ${a?.messagesTotal} messages, ${a?.threadsTotal} threads; phase ${a?.phase}, historyId ${a?.historyId}")
    say("Stored: ${c.messages} messages (${c.fetched} fetched), ${c.threads} threads, ${c.people} people, ${c.labels} labels")
    say("Places: ${stored.places}")
    val cc = stored.content
    say("Bodies: ${cc.bodies} stored, ${cc.waiting} to fetch, ${cc.bodyless} with none; attachments: ${cc.attachments} (${cc.listed} listed), ${cc.files} files on disk")
    say("Database: ${Files.size(dbFile) / 1024 / 1024} MB (+ WAL ${dbFile.resolveSibling(dbFile.fileName.toString() + "-wal").let { if (Files.exists(it)) Files.size(it) / 1024 / 1024 else 0 }} MB)")
}
