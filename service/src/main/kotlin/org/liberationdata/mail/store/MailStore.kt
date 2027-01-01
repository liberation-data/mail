package org.liberationdata.mail.store

import org.drivine.Drivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.manager.NullPolicy
import org.drivine.query.QuerySpecification
import org.drivine.schema.SchemaCatalog
import org.drivine.schema.SchemaManager
import org.liberationdata.mail.ai.Passages
import org.liberationdata.mail.gmail.Addresses
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Headers
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.Misread
import org.liberationdata.mail.gmail.ParsedMessage
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.EnumMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * How many threads or messages one write of a pass over the whole store does: other writes, a change made in the window
 * among them, go between two (#665).
 */
private const val PASS = 100

/**
 * The mail graph on Drivine, in one SQLite file. Nodes are saved with the object manager (`saveAll`, batched);
 * relationships and reads are Cypher, which Drivine compiles to SQL over its node and edge tables.
 *
 * Writes come from the sync and the background content fetch, one at a time (a lock in [transaction]); the HTTP
 * API reads alongside, outside any transaction, which on SQLite's write-ahead log never waits for a writer. Each
 * write's changed threads are published on [changes] once it commits.
 */
class MailStore(
    private val file: Path,
    log: (String) -> Unit = {},
    /** What its reads take: the slow ones are logged. */
    internal val readTimes: ReadTimes = ReadTimes(log),
    /** How long each write keeps the store to itself: the slow ones are logged. */
    internal val writeTimes: WriteTimes = WriteTimes(log),
    /** How long after a write SQLite's log is copied into the store. */
    checkpointMillis: Long = Checkpoints.WAIT,
) : AutoCloseable {

    /**
     * Whether the store is made now, beside no search index or passages of an earlier Mail's: it has nothing of an earlier
     * Mail's ([leftoversErased]). Made again beside those, they may hold what that Mail left.
     */
    private val made = (listOf(file) + BESIDE.map(file::resolveSibling)).none(Files::exists)

    private val drivine = Drivine(DataSourceMap(mapOf(DB to ConnectionProperties(type = DatabaseType.SQLITE, databaseName = Checkpoints.name(file)))))
    private val gom = TimedSaves(drivine.graphObjectManager(DB), writeTimes)
    private val pm = writeTimes.timing(readTimes.timing(drivine.persistenceManager(DB)))

    init {
        val catalog = SchemaCatalog.fromFragments(
            AccountNode::class, MessageNode::class, MessageIdNode::class, ThreadNode::class, PersonNode::class, LabelNode::class, AttachmentNode::class, BodyNode::class, FolderNode::class, PictureNode::class, SplitNode::class, DraftNode::class, DraftCopyNode::class, DraftVersionNode::class, DraftTombstoneNode::class, SendNode::class, OutgoingFileNode::class, InviteAnswerNode::class, OrganisedEventNode::class, EventTryNode::class,
            ListingNode::class, ListingSpanNode::class, ListingsKeptNode::class,
            ThreadPeopleNode::class, CorrespondentNode::class, PeopleKeptNode::class, TimeSpansKeptNode::class,
            ThreadReadsNode::class, AccountReadsNode::class, WebPictureNode::class, DmarcDomainNode::class, UnbodiedSpanNode::class, ReadsKeptNode::class, SummaryNode::class, LeftoversErasedNode::class,
        ).forDatabase(DB)
        SchemaManager(drivine.persistenceManagerFactory, drivine.databaseRegistry, listOf(catalog)).enforce()
        RetiredIndexes.drop(pm, log)
    }

    override fun close() {
        checkpoints.close()
        drivine.close()
    }

    val changes = Changes()

    /** The accounts' aliases, lowercased, the person's own as their addresses are (#275): kept with the accounts, not here, so Accounts sets it. */
    @Volatile var aliases: () -> Set<String> = { emptySet() }

    /** The rules over Quiet (#428), kept in a file of their own ([QuietRules]), which who makes the store sets. After a change: [applyQuietRules]. */
    @Volatile var quietRules: () -> List<QuietRule> = { emptyList() }

    /**
     * One write at a time, in the order they came. A lock that isn't fair goes back to the thread that has just let it go, so a
     * sync's short writes, one after another, would keep a change made in the window waiting for many of them (#665).
     */
    private val lock = ReentrantLock(true)
    private val checkpoints = Checkpoints(file, lock, waitMillis = checkpointMillis, log = log)
    private val pending = ThreadLocal<EnumMap<Changes.Kind, MutableSet<String>>>()

    /** Whether every thread has its listings ([ListingNode]), so list pages read them; until then, the threads themselves. */
    @Volatile private var listingsKept = false

    /** Whether every thread has its people kept ([ThreadPeopleNode]), so Compose's suggestions read the correspondents; until then, every message. */
    @Volatile private var peopleKept = false

    /** Whether every message and thread has its reads kept ([keepReads]), so the sync's reads use them ([Reads]); until then, every message. */
    @Volatile private var readsKept = false

    /** Whether every message and file has its span ([TimeSpans]), so a search reads the newest by them; until then, all of an account's. */
    @Volatile private var timeSpansKept = false

    init {
        val fresh = pm.query(QuerySpecification.withStatement("MATCH (t:Thread) RETURN t.id LIMIT 1").transform(String::class.java)).isEmpty()
        // A new store lists its threads from the first; one from before listings has them made once ([keepListings]).
        listingsKept = count("MATCH (k:ListingsKept {id: \$id}) RETURN count(k)", mapOf("id" to Listings.KEPT)) > 0 ||
            (fresh && transaction { gom.save(ListingsKeptNode(Listings.KEPT)); true })
        // The same for who the mail is from and to ([keepPeople]).
        peopleKept = count("MATCH (k:PeopleKept {id: \$id}) RETURN count(k)", mapOf("id" to People.KEPT)) > 0 ||
            (fresh && transaction { gom.save(PeopleKeptNode(People.KEPT)); true })
        // And what the sync's own reads find ([keepReads]).
        readsKept = count("MATCH (k:ReadsKept {id: \$id}) RETURN count(k)", mapOf("id" to Reads.KEPT)) > 0 ||
            (fresh && transaction { gom.save(ReadsKeptNode(Reads.KEPT)); true })
        // And for when each message and file is from ([keepTimeSpans]).
        timeSpansKept = count("MATCH (k:TimeSpansKept {id: \$id}) RETURN count(k)", mapOf("id" to TimeSpans.KEPT)) > 0 ||
            (fresh && transaction { gom.save(TimeSpansKeptNode(TimeSpans.KEPT)); true })
        // Not when it has no threads: an earlier Mail signing out of its only account left that, with deleted words on the disk.
        if (made) transaction { gom.save(LeftoversErasedNode(LEFTOVERS)) }
        // What the last run left in the log, and what the schema's making wrote, in no [transaction].
        checkpoints.wrote()
    }

    /**
     * One write at a time, in one transaction; the threads it changed are published once it commits. A transaction
     * inside another is part of it.
     */
    fun <T> transaction(block: () -> T): T = writeTimes.hold(lock) {
        if (pending.get() != null) return@hold block()
        val changed = EnumMap<Changes.Kind, MutableSet<String>>(Changes.Kind::class.java)
        pending.set(changed)
        val result = try {
            writeTimes.committing { within -> drivine.transaction { within(block) } }
        } finally {
            pending.remove()
        }
        checkpoints.wrote()
        for ((kind, ids) in changed) changes.publish(kind, ids)
        result
    }

    /**
     * [block] with no write of anyone else's while it runs, in one transaction or several, or none: for what must go with
     * a write and isn't the store's (a file put in its place, the search index), and for looking at something and writing by
     * what was found. Signing out rests on this lock ([org.liberationdata.mail.accounts.Accounts]), and so does what is
     * known of the files ([FileSweep]): every file is put in its place and recorded inside one such block. Nothing slow in
     * it, never the network; a lock of an IMAP connection or of the senders' pictures is taken before it, never inside.
     */
    fun <T> alone(block: () -> T): T {
        if (!lock.isHeldByCurrentThread) arriving?.invoke()
        return writeTimes.hold(lock, block)
    }

    /** Whether this thread holds the store's lock: in [alone] or a [transaction]. */
    fun holdsLock(): Boolean = lock.isHeldByCurrentThread

    /** For tests: run by a thread come to [alone] and not in it yet, so one can be kept there while something else happens. */
    @Volatile internal var arriving: (() -> Unit)? = null

    private fun changed(kind: Changes.Kind, threads: Collection<String>) {
        val p = pending.get()
        if (p != null) p.getOrPut(kind) { HashSet() } += threads else changes.publish(kind, threads.toSet())
    }

    // ---- accounts -------------------------------------------------------------------------------------------------

    fun account(id: String): AccountNode? = pm.query(
        QuerySpecification.withStatement("MATCH (a:Account {id: \$id}) RETURN properties(a)")
            .bind(mapOf("id" to id)).transform(AccountNode::class.java),
    ).firstOrNull()

    fun accounts(): List<AccountNode> = pm.query(
        QuerySpecification.withStatement("MATCH (a:Account) RETURN properties(a)").transform(AccountNode::class.java),
    )

    /** The whole account node as given: a null field clears what was there (the sync state is one value). */
    fun saveAccount(a: AccountNode) {
        transaction { gom.save(a, nullPolicy = NullPolicy.CLEAR) }
    }

    /**
     * Before [removeAccount], which is one write: the account's messages, [batch] or so at a time, each time in a write of
     * its own, so that others' go between (#678); a conversation is never parted, so a longer one goes in one write.
     * [named] is told of the kept files of each, in the write that forgets them; [gone] of the messages and those files once it is written, with the lock let go.
     *
     * Each conversation goes with what is kept of it alone. The account's sums (how many threads a place lists, how much
     * mail an address has) aren't counted down, which took about as long again as all the rest: they go with the account, and
     * the next start puts them right should it stop partway ([keepListings], [keepPeople], [keepReads]).
     *
     * How far its sync has got goes first. Stopped partway, the account is still there: signed in to again, everything is
     * listed again, where it would else take the messages gone from here for ones it has.
     */
    fun removeMessages(id: String, batch: Int = 50, named: (paths: List<String>) -> Unit, gone: (ids: List<String>, paths: List<String>) -> Unit) {
        transaction {
            account(id)?.let {
                gom.save(it.copy(phase = null, listPageToken = null, listed = null, startHistoryId = null, historyId = null, relabel = null, notYet = null, firstSyncStartedAt = null, firstSyncFinishedAt = null, lastSyncAt = null), nullPolicy = NullPolicy.CLEAR)
            }
            // A reply written here goes later than what it answers: it keeps what it says of it, should the account stay ([noteDeparted]).
            noteDeparted(draftsAndGone().filter { it.account == id }.mapNotNull { it.inReplyTo }.filter { Ids.accountOf(it) == id })
            // Not the folders themselves: by its UIDVALIDITY a sync knows whether what is still here is the server's.
            for (f in folders(id)) saveFolder(f.copy(lastUid = null, messages = null, complete = null, lastSyncAt = null, delta = null, relisting = null))
        }
        val threads = pairs("MATCH (m:Message) WHERE m.account = \$a RETURN {a: m.threadId, b: m.id}", mapOf("a" to id)).groupBy({ it.first }, { it.second })
        val some = LinkedHashMap<String, List<String>>()
        fun go() {
            if (some.isEmpty()) return
            val ids = some.values.flatten()
            val paths = alone {
                transaction {
                    delete(ids).also {
                        for (own in listOf("Thread {id: id}", "Listing {thread: id}", "ThreadPeople {id: id}", "ThreadReads {id: id}")) exec("UNWIND \$ids AS id MATCH (n:$own) DETACH DELETE n", mapOf("ids" to some.keys.toList()))
                        named(it)
                    }
                }
            }
            gone(ids, paths)
            some.clear()
        }
        for ((thread, messages) in threads) {
            if (some.values.sumOf { it.size } + messages.size > batch) go()
            some[thread] = messages
        }
        go()
    }

    /**
     * Everything of one account gone (signing out): its messages, threads, labels, bodies, files' records and the
     * account itself, its discarded drafts' tombstones (a sent one's stays, without its account, as does a draft of no account's: without what they noted of this account's mail), and Message-IDs no other account's
     * message holds or points at ([dropUnheldMessageIds]). People stay while other accounts' mail names them ([forgetUnnamedPeople]); with no account left, they all go.
     * The other accounts' drafts, and those of none, stay as they were, its mail's ids they name too (their own); so do their
     * threads, the conversation id too, which may name one of its threads (Compose finds a draft's conversation by it);
     * and summaries of a conversation with it go. The files its drafts and sends
     * named go too, unless another account's do. Gives the paths of its kept files (bodies' HTML, fetched files, files to send), for [ContentFiles] to delete.
     */
    fun removeAccount(id: String): List<String> = transaction {
        val messages = pm.query(
            QuerySpecification.withStatement("MATCH (m:Message) WHERE m.account = \$a RETURN m.id").bind(mapOf("a" to id)).transform(String::class.java),
        )
        val bodyFiles = pm.query(
            QuerySpecification.withStatement("MATCH (b:Body) WHERE b.account = \$a AND b.htmlFile IS NOT NULL RETURN b.htmlFile").bind(mapOf("a" to id)).transform(String::class.java),
        )
        // Files saved before attachments named their account are found by their message.
        val files = messages.chunked(500).flatMap { batch ->
            pm.query(
                QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (f:Attachment {messageId: id}) WHERE f.localPath IS NOT NULL RETURN f.localPath")
                    .bind(mapOf("ids" to batch)).transform(String::class.java),
            ) + pm.query(
                QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (f:Attachment {messageId: id}) WHERE f.thumbPath IS NOT NULL RETURN f.thumbPath")
                    .bind(mapOf("ids" to batch)).transform(String::class.java),
            )
        } + listOf("localPath", "thumbPath").flatMap { path ->
            // Those a fetch stored as it ended, its message removed already (signed out meanwhile).
            pm.query(
                QuerySpecification.withStatement("MATCH (f:Attachment) WHERE f.account = \$a AND f.$path IS NOT NULL RETURN f.$path")
                    .bind(mapOf("a" to id)).transform(String::class.java),
            )
        }
        val pictureFiles = pictures(id).mapNotNull { it.file } + webPictures(id).mapNotNull { it.file }
        val linked = messageIdsOf(messages)
        val toSend = draftsAndGone().filter { it.account == id }.flatMap { it.attachments } + sendsOf(id).flatMap { it.files.orEmpty() }
        for (batch in messages.chunked(500)) exec("UNWIND \$ids AS id MATCH (f:Attachment {messageId: id}) DETACH DELETE f", mapOf("ids" to batch))
        // A draft of no account stays, and what was kept of its sends doesn't: no longer known not to have been sent.
        exec("UNWIND \$ids AS id MATCH (d:Draft {sendId: id}) SET d.pressedAt = null", mapOf("ids" to sendsOf(id).map { it.sendId }))
        for (label in ACCOUNT_NODES) exec("MATCH (n:$label) WHERE n.account = \$a DETACH DELETE n", mapOf("a" to id))
        exec("MATCH (a:Account {id: \$a}) DETACH DELETE a", mapOf("a" to id))
        forgetTombstonesOf(id)
        // The last account gone, nobody's mail is left to name anyone. With others left, the people no message names go
        // after ([forgetUnnamedPeople]).
        if (accounts().isEmpty()) exec("MATCH (n:Person) DETACH DELETE n", emptyMap())
        removeSummariesOf { it == id }
        departed.keys.removeIf { Ids.accountOf(it) == id }
        dropUnheldMessageIds(linked)
        val free = if (toSend.isEmpty()) emptyList() else outgoing(toSend).map { it.id } - namedOutgoing()
        removeOutgoing(free)
        bodyFiles + files.distinct() + pictureFiles + free.map(OutgoingFiles::pathOf)
    }

    /**
     * [account]'s tombstones, as it is signed out of: its discarded drafts' go; a sent one's stays, without its account, so
     * a copy the page kept can't send it twice should it be signed in to again. A draft of no account outlasts it, and so
     * does its tombstone, as do those of the other accounts' drafts: but none keeps what it noted of [account]'s mail
     * ([forgetInTombstones]). Call in a transaction.
     */
    private fun forgetTombstonesOf(account: String) {
        exec("MATCH (g:DraftTombstone {account: \$a, reason: \$sent}) SET g.account = null", mapOf("a" to account, "sent" to DraftTombstoneNode.SENT))
        exec("MATCH (g:DraftTombstone) WHERE g.account = \$a DETACH DELETE g", mapOf("a" to account))
        forgetInTombstones(account)
    }

    /**
     * The summaries with words of an account [gone]: of its conversations, of one with it, and of another's part of one
     * named by its thread (all that other's own now, they'd go at the next sweep). Call in a transaction.
     */
    private fun removeSummariesOf(gone: (String) -> Boolean) =
        removeSummaries(summaries().filter { s -> gone(s.account) || s.accounts.any(gone) || Ids.accountOf(s.conversation)?.let(gone) == true })

    /**
     * Whether what Mail 0.1.8 and earlier left of the accounts they signed out of is gone ([eraseLeftovers]). A store made
     * since has none of it: it is marked so as it is made.
     */
    fun leftoversErased(): Boolean = count("MATCH (k:LeftoversErased {id: \$id}) RETURN count(k)", mapOf("id" to LEFTOVERS)) > 0

    /**
     * Mail 0.1.8 and earlier, signing out, deleted the account's nodes but left the people only its mail named, its
     * tombstones, what the others' tombstones noted of it, and summaries of another's part of a conversation named by its
     * thread (Mail before 0.1.2 left more of its kinds of node). Once per store, for every account that is neither in the
     * store nor [signedIn] (the list's): what [removeAccount] now does with those, in one write, which marks it done
     * ([leftoversErased]). The people go after, as with a sign-out ([forgetUnnamedPeople]), then the store is erased
     * ([erase]). The other accounts' drafts and threads stay as they are. How many nodes of each kind went or changed.
     */
    fun eraseLeftovers(signedIn: Collection<String>): MutableMap<String, Int> = transaction {
        val mine = accounts().mapTo(HashSet()) { it.id } + signedIn
        val gone = LinkedHashMap<String, Int>()
        for (label in ACCOUNT_NODES) {
            val left = pm.query(QuerySpecification.withStatement("MATCH (n:$label) WHERE n.account IS NOT NULL RETURN DISTINCT n.account").transform(String::class.java)).filter { it !in mine }
            for (a in left) {
                val n = count("MATCH (n:$label) WHERE n.account = \$a RETURN count(n)", mapOf("a" to a)).toInt()
                // As [removeAccount]: a draft of no account isn't known not to have been sent by them any more.
                if (label == "Send") exec("UNWIND \$ids AS id MATCH (d:Draft {sendId: id}) SET d.pressedAt = null", mapOf("ids" to sendsOf(a).map { it.sendId }))
                exec("MATCH (n:$label) WHERE n.account = \$a DETACH DELETE n", mapOf("a" to a))
                gone.merge(label, n, Int::plus)
            }
        }
        val tombstones = pm.query(QuerySpecification.withStatement("MATCH (g:DraftTombstone) RETURN properties(g)").transform(DraftTombstoneNode::class.java))
        val named = tombstones.flatMapTo(HashSet()) { g -> listOfNotNull(g.account, g.adopt?.let(Ids::accountOf), g.sentAs?.let(Ids::accountOf)) + g.goneIn.orEmpty() } - mine
        if (named.isNotEmpty()) {
            named.forEach(::forgetTombstonesOf)
            val after = pm.query(QuerySpecification.withStatement("MATCH (g:DraftTombstone) RETURN properties(g)").transform(DraftTombstoneNode::class.java)).toSet()
            gone["DraftTombstone"] = tombstones.count { it !in after }
        }
        val summaries = summaries().size
        removeSummariesOf { it !in mine }
        (summaries - summaries().size).takeIf { it > 0 }?.let { gone["Summary"] = it }
        gom.save(LeftoversErasedNode(LEFTOVERS))
        gone
    }

    /**
     * What the tombstones left (of no account's drafts, or another's, opened from or copied to [account]'s Drafts) noted of
     * [account]'s mail (the copy they were opened from, where they went), forgotten.
     */
    private fun forgetInTombstones(account: String) {
        val left = pm.query(QuerySpecification.withStatement("MATCH (g:DraftTombstone) RETURN properties(g)").transform(DraftTombstoneNode::class.java))
        for (g in left) {
            val of = KeptOf(account, g.adopt, g.goneIn)
            val without = g.copy(
                adopt = g.adopt.takeUnless { of.opened }, adopted = g.adopted.takeUnless { of.opened }, changedTo = g.changedTo.takeUnless { of.opened },
                tookFiles = g.tookFiles.takeUnless { of.opened }, sentAs = g.sentAs.takeUnless(of::its), goneIn = of.goneIn,
                goneFrom = g.goneFrom.takeIf { of.gone }, goneAt = g.goneAt.takeIf { of.gone },
            )
            if (without != g) gom.save(without, nullPolicy = NullPolicy.CLEAR)
        }
    }

    /**
     * What a tombstone kept of [account]'s Drafts as its draft was opened from or copied to them ([forgetInTombstones]):
     * whether it was opened from [account]'s draft ([opened]), the Drafts left that its copy was found gone from ([goneIn];
     * null for none but its own account's), and whether what is known of that stays ([gone]).
     */
    private class KeptOf(private val account: String, adopt: String?, goneIn: List<String>?) {
        fun its(id: String?) = id != null && Ids.accountOf(id) == account
        val opened = its(adopt)
        val goneIn = goneIn?.filter { it != account }?.takeIf { it.isNotEmpty() }
        // Found gone from its own Drafts, or another's still.
        val gone = this.goneIn != null || goneIn == null
    }

    /**
     * People no message names any more, gone (signing out: those only the account's mail named, its owner among them, and
     * any whose mail went before): [batch] at a time, each in a write of its own, so other writes go between (#678). One a
     * message names as it is looked at stays, as the look is in the write. One that stays keeps a name only as the mail
     * left calls them: the newest that gives one, else none, as what the account's mail called them goes with it. How many went.
     */
    fun forgetUnnamedPeople(batch: Int = 500): Int {
        val all = pm.query(QuerySpecification.withStatement("MATCH (p:Person) RETURN p.id").transform(String::class.java))
        return all.chunked(batch).sumOf { some ->
            transaction {
                val named = ids("UNWIND \$ids AS id MATCH (p:Person {id: id})-[e]-(:Message) WHERE type(e) IN ['SENT', 'TO', 'CC'] RETURN DISTINCT p.id", some).toHashSet()
                val unnamed = some.filter { it !in named }
                if (unnamed.isNotEmpty()) exec("UNWIND \$ids AS id MATCH (p:Person {id: id}) DETACH DELETE p", mapOf("ids" to unnamed))
                renamePeople(named.toList())
                unnamed.size
            }
        }
    }

    /** Of [ids], people the mail names, those whose name no message they are in gives: named as the newest that gives one does, else not. Call in a transaction. */
    private fun renamePeople(ids: List<String>) {
        if (ids.isEmpty()) return
        val given = ids(
            "UNWIND \$ids AS id MATCH (p:Person {id: id})-[e]-(m:Message) WHERE type(e) IN ['SENT', 'TO', 'CC'] AND p.name IS NOT NULL " +
                "AND (m.fromName = p.name OR p.name IN coalesce(m.toNames, []) OR p.name IN coalesce(m.ccNames, []) " +
                // Mail kept before its To and Cc names were may give it: not known not to.
                "OR (type(e) = 'TO' AND m.toNames IS NULL) OR (type(e) = 'CC' AND m.ccNames IS NULL)) RETURN DISTINCT p.id",
            ids,
        ).toHashSet()
        val named = ids(PERSON_NAMED, ids).toHashSet()
        for (id in named - given) {
            @Suppress("UNCHECKED_CAST")
            val rows = pm.query(QuerySpecification.withStatement(PERSON_IN).bind(mapOf("id" to id)).transform(Map::class.java)) as List<Map<String, Any?>>
            fun names(emails: Any?, names: Any?): String? = (emails as List<*>?).orEmpty().indexOfFirst { (it as String?)?.lowercase() == id }.takeIf { it >= 0 }
                ?.let { (names as List<*>?)?.getOrNull(it) as String? }
            val name = rows.sortedByDescending { (it["at"] as Number?)?.toLong() ?: 0 }.firstNotNullOfOrNull { r ->
                (r["fn"] as String?).takeIf { (r["f"] as String?)?.lowercase() == id } ?: names(r["te"], r["tn"]) ?: names(r["ce"], r["cn"])
            }?.takeIf { it.isNotBlank() }
            exec("MATCH (p:Person {id: \$id}) SET p.name = \$n", mapOf("id" to id, "n" to name))
        }
    }

    /**
     * Signing out erases the account's data from disk, not only from Mail's view: once its nodes are deleted, what SQLite
     * kept of them goes too. A deleted row's bytes stay in the file's free space; copies of rows moved between pages before
     * (as pages split and fill) stay in the unused part of pages still used, which deleting never overwrites; and the log
     * beside it (`mail.db-wal`) holds the pages as they were before. So the file is written again whole and its log cut to
     * nothing ([Checkpoints.erase]): the other accounts' writes wait for the rewrite and the cut, with the store's lock held,
     * not for the copy of the rewrite from the log into the store between (SignOutEraseBench). Giving back the free pages
     * in steps, with writes between, left those copies. True when it is all done; false when a long read kept the log from
     * being cut, for [Checkpoints.ERASE_WAIT]. Not with the store's lock held: the copying after a write, which the erase
     * waits for, may be waiting for that lock.
     */
    fun erase(): Boolean = checkpoints.erase { alone(it) }

    // ---- summaries by a local model (#12) ---------------------------------------------------------------------------

    fun summary(id: String): SummaryNode? = pm.query(
        QuerySpecification.withStatement("MATCH (s:Summary {id: \$id}) RETURN properties(s)").bind(mapOf("id" to id)).transform(SummaryNode::class.java),
    ).firstOrNull()

    private fun summaries(): List<SummaryNode> = pm.query(QuerySpecification.withStatement("MATCH (s:Summary) RETURN properties(s)").transform(SummaryNode::class.java))

    /** Keeps [s] in place of the one before, unless [wanted] says no by now, or an account it has words of has been signed out of: then false. */
    fun saveSummary(s: SummaryNode, wanted: () -> Boolean = { true }): Boolean = transaction {
        val keep = wanted() && (s.accounts + s.account).distinct().all { account(it) != null }
        if (keep) gom.save(s, nullPolicy = NullPolicy.CLEAR)
        keep
    }

    /** Whether any is kept. */
    fun hasSummaries(): Boolean = pm.query(QuerySpecification.withStatement("MATCH (s:Summary) RETURN s.id LIMIT 1").transform(String::class.java)).isNotEmpty()

    /** All of them gone, but those [writtenWith] this where it is given: how many. */
    fun removeSummaries(writtenWith: String? = null): Int = transaction { summaries().filter { writtenWith == null || it.writtenWith != writtenWith }.also(::removeSummaries).size }

    private fun removeSummaries(gone: List<SummaryNode>) {
        for (batch in gone.chunked(500)) exec("UNWIND \$ids AS id MATCH (s:Summary {id: id}) DETACH DELETE s", mapOf("ids" to batch.map { it.id }))
    }

    /**
     * Summaries nothing shows any more, gone: their conversation is, or has another id since; or it no longer has a message
     * they cover, whose words they would keep; or they are of one account's part of what is now all its own. How many.
     * Each is looked at outside the lock, as this is background work.
     */
    fun sweepSummaries(): Int {
        val gone = summaries().filter(::unshown)
        if (gone.isEmpty()) return 0
        return transaction { gone.filter { summary(it.id) == it }.also(::removeSummaries).size }
    }

    private fun unshown(s: SummaryNode): Boolean {
        if (thread(s.threadId)?.conversationOf != s.conversation) return true
        val threads = threadsById(conversationThreads(s.threadId))
        if (s.id != s.conversation && threads.all { it.account in s.accounts }) return true
        return !messagesOf(threads.map { it.id }).mapTo(HashSet()) { it.messageId ?: it.id }.containsAll(s.covers)
    }

    /** Every file the store knows of beside it, received mail's and senders' pictures (not the files to send): as paths [ContentFiles] gives. */
    fun contentPaths(): Set<String> {
        val all = HashSet<String>()
        for ((label, path) in listOf("Body" to "htmlFile", "Attachment" to "localPath", "Attachment" to "thumbPath", "Picture" to "file", "WebPicture" to "file")) {
            all += pm.query(QuerySpecification.withStatement("MATCH (n:$label) WHERE n.$path IS NOT NULL RETURN n.$path").transform(String::class.java))
        }
        return all
    }

    /** The database's file. */
    internal val path: Path get() = file

    // ---- sends: how far each got ------------------------------------------------------------------------------------

    // ---- invitations' answers (#227) ----------------------------------------------------------------------------------

    fun inviteAnswer(id: String): InviteAnswerNode? = pm.query(
        QuerySpecification.withStatement("MATCH (i:InviteAnswer {id: \$id}) RETURN properties(i)").bind(mapOf("id" to id)).transform(InviteAnswerNode::class.java),
    ).firstOrNull()

    /** [account]'s calendar parts (text/calendar, application/ics) of messages from [since] (epoch millis) on, the latest [limit], newest first. */
    fun calendarFilesSince(account: String, since: Long, limit: Int): List<AttachmentNode> = pm.query(
        QuerySpecification.withStatement(
            "MATCH (a:Attachment) WHERE a.account = \$a AND a.at >= \$since AND a.mimeType IN \$types RETURN properties(a) ORDER BY a.at DESC LIMIT \$n",
        ).bind(mapOf("a" to account, "since" to since, "types" to CALENDAR_TYPES, "n" to limit)).transform(AttachmentNode::class.java),
    )

    /** Keeps [a], in place of the answer before; not once its account has been signed out of. */
    fun saveInviteAnswer(a: InviteAnswerNode): Unit = transaction {
        if (account(a.account) != null) gom.save(a, nullPolicy = NullPolicy.CLEAR)
    }

    // ---- events organised from Mail (#238) ------------------------------------------------------------------------

    fun organisedEvent(id: String): OrganisedEventNode? = pm.query(
        QuerySpecification.withStatement("MATCH (e:OrganisedEvent {id: \$id}) RETURN properties(e)").bind(mapOf("id" to id)).transform(OrganisedEventNode::class.java),
    ).firstOrNull()

    /** When [account]'s first event organised here went, epoch millis; null for none. */
    fun firstOrganised(account: String): Long? = pm.query(
        QuerySpecification.withStatement("MATCH (e:OrganisedEvent) WHERE e.account = \$a RETURN e.sentAt ORDER BY e.sentAt LIMIT 1")
            .bind(mapOf("a" to account)).transform(Long::class.javaObjectType),
    ).firstOrNull()

    /**
     * [account]'s calendar parts of messages from [since] (epoch millis) on not yet read for a guest's reply
     * ([AttachmentNode.replyRead], #244), the latest [limit], newest first.
     */
    fun repliesUnread(account: String, since: Long, limit: Int): List<AttachmentNode> = pm.query(
        QuerySpecification.withStatement(
            "MATCH (a:Attachment) WHERE a.account = \$a AND a.at >= \$since AND a.mimeType IN \$types AND a.replyRead IS NULL RETURN properties(a) ORDER BY a.at DESC LIMIT \$n",
        ).bind(mapOf("a" to account, "since" to since, "types" to CALENDAR_TYPES, "n" to limit)).transform(AttachmentNode::class.java),
    )

    /** These calendar parts' messages have been read for a guest's reply (#244). */
    fun markRepliesRead(ids: Collection<String>) {
        if (ids.isNotEmpty()) transaction {
            exec("UNWIND \$ids AS id MATCH (a:Attachment {id: id}) SET a.replyRead = true", mapOf("ids" to ids.toList()))
        }
    }

    /** Keeps [e] (a new one, or its guests' answers changed); not once its account has been signed out of. */
    fun saveOrganisedEvent(e: OrganisedEventNode): Unit = transaction {
        if (account(e.account) != null) gom.save(e, nullPolicy = NullPolicy.CLEAR)
    }

    /** The versions of [event] handed over to be sent (#301), the earliest first. */
    fun eventTries(event: String): List<EventTryNode> = pm.query(
        QuerySpecification.withStatement("MATCH (t:EventTry {event: \$e}) RETURN properties(t) ORDER BY t.sequence").bind(mapOf("e" to event)).transform(EventTryNode::class.java),
    )

    /** Keeps [t]; not once its account has been signed out of. */
    fun saveEventTry(t: EventTryNode): Unit = transaction {
        if (account(t.account) != null) gom.save(t, nullPolicy = NullPolicy.CLEAR)
    }

    /** Forgets the version [id], which surely didn't go. */
    fun dropEventTry(id: String): Unit = transaction { exec("MATCH (t:EventTry {id: \$id}) DETACH DELETE t", mapOf("id" to id)) }

    /** Forgets [event]'s versions before [sequence], which has gone and says all they did. */
    fun dropEventTriesBefore(event: String, sequence: Long): Unit = transaction {
        exec("MATCH (t:EventTry {event: \$e}) WHERE t.sequence < \$s DETACH DELETE t", mapOf("e" to event, "s" to sequence))
    }

    /** How far the message [sendId] got from each account it was sent from: more than one when From was changed between tries. */
    fun sends(sendId: String): List<SendNode> = pm.query(
        QuerySpecification.withStatement("MATCH (s:Send {sendId: \$id}) RETURN properties(s)").bind(mapOf("id" to sendId)).transform(SendNode::class.java),
    )

    /** How far each message from [account] got, as is known: that one went may not be written yet. */
    fun sendsOf(account: String): List<SendNode> = pm.query(
        QuerySpecification.withStatement("MATCH (s:Send {account: \$a}) RETURN properties(s)").bind(mapOf("a" to account)).transform(SendNode::class.java),
    ).map { unwritten[it.id]?.send ?: it }

    /**
     * Keeps [s], unless its account has been signed out of. One the server took ([SendNode.went]) takes its draft
     * with it, in the same write, so nothing can open or send that draft again ([removeSent]). [message] is what was
     * sent, kept under [s]'s own id until its copy is in Sent ([SendNode.SENT]), with what its draft noted of the one it answers.
     * Throws when it can't be written; that [s] went is known all the same, and written later ([writeUnwritten]).
     */
    fun saveSend(s: SendNode, message: DraftNode? = null) {
        alone {
            try {
                transaction {
                    if (account(s.account) == null) return@transaction
                    gom.save(s, nullPolicy = NullPolicy.CLEAR)
                    named(s.files.orEmpty())
                    if (s.went) {
                        // Noted on it already when it was kept before, and written again ([removeSent]).
                        val answers = message?.let { m -> m.answered() ?: s.draft?.let(::draft)?.takeIf { it.inReplyTo == m.inReplyTo }?.answered() ?: m.inReplyTo?.let(::whenItLeft) }
                        s.draft?.let { removeUnlessChanged(it, s) }
                        if (s.state == SendNode.SENT && message != null) gom.save(message.noting(answers), nullPolicy = NullPolicy.CLEAR)
                        else exec("MATCH (d:Draft {id: \$id}) DETACH DELETE d", mapOf("id" to s.id))
                    }
                }
                // Its draft changed since, and so still here: known until that goes, so what went, saved late, is never put in its place.
                if (unwritten[s.id] != null && s.draft?.let(::draft) != null) unwritten[s.id] = Unwritten(s, null, written = true) else unwritten.remove(s.id)
            } catch (e: Exception) {
                // Not when what it said isn't known: its draft may say something else, and stays.
                if (s.went && (s.digest != null || s.draft == null)) unwritten[s.id] = Unwritten(s, message)
                throw e
            }
        }
    }

    /** Whether [d] says something else than the message [s] as it was handed over: the person has changed it since. */
    private fun changedSince(s: SendNode, d: DraftNode) = d.sendId == s.sendId && s.digest != null && s.digest != d.sendDigest(s.sendId, s.account)

    /**
     * The draft [id] of the message [s], which went, is removed ([removeDraft]), unless it was changed since: those words
     * haven't gone. When that can't be written, it is known to have gone, as what is kept of its send says, or as [s] does.
     */
    fun removeSent(id: String, s: SendNode) {
        alone {
            try {
                transaction { removeUnlessChanged(id, s) }
            } catch (e: Exception) {
                // Its copy in Sent may be still to make: written again as it is, not as done.
                val kept = runCatching { sends(s.sendId).firstOrNull { it.id == s.id && it.went }?.let { Unwritten(it, draft(it.id)) } }.getOrNull()
                if (s.digest != null) unwritten.putIfAbsent(s.id, kept ?: Unwritten(s, null))
                throw e
            }
        }
    }

    private fun removeUnlessChanged(id: String, s: SendNode) {
        if (draft(id)?.let { changedSince(s, it) } != true) removeDraft(id, DraftTombstoneNode.SENT)
    }

    /** A send that went, and its message where its copy in Sent is still to be made: what [saveSend] is given. [written]: it has been since, but its draft, changed, is still here. */
    private class Unwritten(val send: SendNode, val message: DraftNode?, val written: Boolean = false)

    /**
     * The sends that went though that couldn't be written (the disk full), by id: written once they can be
     * ([writeUnwritten]). Until then the draft each was written in is no more, unless it was changed since ([hasGone]). The
     * only record of them, filled and cleared under the store's lock with the write itself, so none known before is written
     * over one that got further. In memory only: after a restart such a send is [SendNode.LEFT], one that may have gone, and is looked for.
     */
    private val unwritten = java.util.concurrent.ConcurrentHashMap<String, Unwritten>()

    /** Whether the message of draft [id] went and that couldn't be written with it. */
    fun wentUnwritten(id: String) = unwritten.values.any { it.send.draft == id }

    /** Whether draft [d], still in the store, is of a message that went, and says nothing else: not to be listed, opened or copied. */
    fun hasGone(d: DraftNode): Boolean = unwritten.values.any { it.send.draft == d.id && !changedSince(it.send, d) }

    /** Writes what couldn't be of the messages that went, if the store can be written again (#145): each whole, or not at all. */
    fun writeUnwritten() {
        for (u in unwritten.values) runCatching {
            // Not one that got further, or whose account was signed out of, while this waited for the lock.
            alone {
                if (unwritten[u.send.id] !== u) return@alone
                if (!u.written) saveSend(u.send, u.message) else if (draft(u.send.draft!!) == null) unwritten.remove(u.send.id)
            }
        }
    }

    /** [account] is gone from the store: what couldn't be written of its sends never is. Once that is committed, as signing out can fail (the disk full), and it stays. */
    fun forgetUnwritten(account: String) {
        unwritten.values.removeIf { it.send.account == account }
    }

    /**
     * Whether [d], a save of a draft whose message went, is newer than that and says something else: kept, or its words
     * would be lost. One still [SendNode.LEFT] went too, when that couldn't be written (the disk full).
     */
    fun changedSinceSent(d: DraftNode): Boolean = d.rev > (draftTombstone(d.id)?.rev ?: 0) &&
        d.sendId?.let(::sends)?.filter { it.state != SendNode.BEGUN }?.maxByOrNull { it.went }?.let { changedSince(it, d) } == true

    /**
     * Keeps [edited], a message changed since an earlier try that went, as a draft of its own in place of [was], the one it
     * was written in, whose kind and conversation it takes. The same one however often it is asked, so none is made twice; null
     * once the person has sent or discarded it.
     */
    fun keepEdited(edited: DraftNode, was: String?): DraftNode? = transaction {
        val before = was?.let(::draft)
        val kept = if (draftTombstone(edited.id) != null) null else draft(edited.id) ?: (
            before?.copy(
                id = edited.id, rev = edited.rev, account = edited.account, to = edited.to, cc = edited.cc, bcc = edited.bcc, subject = edited.subject,
                html = edited.html, attachments = edited.attachments, sendId = null, open = false, modifiedAt = edited.modifiedAt, fromAddress = edited.fromAddress,
            ) ?: edited.noting(edited.inReplyTo?.let(::whenItLeft))
            ).also {
            gom.save(it, nullPolicy = NullPolicy.CLEAR)
            named(it.attachments)
        }
        // Not one changed yet again meanwhile.
        if (was != null && (before == null || (before.to == edited.to && before.cc.trim() == edited.cc.trim() && before.bcc.trim() == edited.bcc.trim() && before.subject == edited.subject && before.html == edited.html && before.attachments == edited.attachments && before.account == edited.account && before.fromAddress == edited.fromAddress))) removeDraft(was, DraftTombstoneNode.SENT)
        kept
    }

    /** The messages that went and whose copy isn't in Sent yet, as far as is known. */
    fun sendsToFile(): List<SendNode> = pm.query(
        QuerySpecification.withStatement("MATCH (s:Send {state: \$state}) RETURN properties(s)").bind(mapOf("state" to SendNode.SENT)).transform(SendNode::class.java),
    )

    /** Forgets the sends last heard of before [before], but not one whose draft is still kept (it may be sent yet), nor whose copy isn't in Sent. */
    fun pruneSends(before: Long) = transaction {
        val old = pm.query(
            QuerySpecification.withStatement("MATCH (s:Send) WHERE s.at < \$before RETURN properties(s)").bind(mapOf("before" to before)).transform(SendNode::class.java),
        )
        for (s in old) if (s.state != SendNode.SENT && (s.draft == null || draft(s.draft) == null)) exec("MATCH (s:Send {id: \$id}) DETACH DELETE s", mapOf("id" to s.id))
    }

    /**
     * What has been written so far put on the disk itself, where a power cut doesn't lose it: SQLite, as Drivine sets it
     * (write-ahead log, synchronous NORMAL), leaves that to the system. Only the log is opened: SQLite's locks are on its
     * other files, and would be lost as one of those was closed here.
     */
    fun flushToDisk() {
        val log = file.resolveSibling("${file.fileName}-wal")
        WriteOut.of(log)
        runCatching { java.nio.channels.FileChannel.open(log, java.nio.file.StandardOpenOption.WRITE).use { it.force(false) } }
    }

    // ---- files to send (#137) --------------------------------------------------------------------------------------

    fun saveOutgoing(f: OutgoingFileNode) {
        transaction { gom.save(f, nullPolicy = NullPolicy.CLEAR) }
    }

    /** Those of [ids] that are kept, in no order. */
    fun outgoing(ids: Collection<String>): List<OutgoingFileNode> = if (ids.isEmpty()) emptyList() else pm.query(
        QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (f:OutgoingFile {id: id}) RETURN properties(f)")
            .bind(mapOf("ids" to ids.distinct())).transform(OutgoingFileNode::class.java),
    )

    private fun allOutgoing(): List<OutgoingFileNode> = pm.query(
        QuerySpecification.withStatement("MATCH (f:OutgoingFile) RETURN properties(f)").transform(OutgoingFileNode::class.java),
    )

    private fun removeOutgoing(ids: Collection<String>) {
        if (ids.isNotEmpty()) exec("UNWIND \$ids AS id MATCH (f:OutgoingFile {id: id}) DETACH DELETE f", mapOf("ids" to ids.toList()))
    }

    /** The files a draft names, or a message that may still go or whose copy isn't in Sent yet. */
    private fun namedOutgoing(): Set<String> {
        val sends = pm.query(QuerySpecification.withStatement("MATCH (s:Send) RETURN properties(s)").transform(SendNode::class.java))
        return draftsAndGone().flatMapTo(HashSet()) { it.attachments } + sends.filter { it.state != SendNode.FILED }.flatMap { it.files.orEmpty() }
    }

    /** [ids] are named by something kept: the day before they may go starts again once nothing does. */
    private fun named(ids: List<String>) {
        if (ids.isNotEmpty()) exec("UNWIND \$ids AS id MATCH (f:OutgoingFile {id: id}) SET f.freeSince = null", mapOf("ids" to ids))
    }

    /**
     * Notes the files nothing names as free from [now], and forgets those free since [before] or earlier: never one
     * named now. One noted later than [now] (the clock was put back since) is noted again. Gives the ids of every file still kept, for [OutgoingFiles.sweep] to remove any other from the disk.
     */
    fun sweepOutgoing(now: Long, before: Long): Set<String> = transaction {
        val wanted = namedOutgoing()
        val (held, free) = allOutgoing().partition { it.id in wanted }
        named(held.filter { it.freeSince != null }.map { it.id })
        val (gone, waiting) = free.partition { f -> f.freeSince.let { it != null && it <= before } }
        for (f in waiting) if (f.freeSince == null || f.freeSince > now) saveOutgoing(f.copy(freeSince = now))
        removeOutgoing(gone.map { it.id })
        (held + waiting).mapTo(HashSet()) { it.id }
    }

    // ---- drafts (#42) ----------------------------------------------------------------------------------------------

    /**
     * Every draft kept, the most recently changed first; not a message that has gone, kept only for its copy in Sent ([saveSend]),
     * or as its going couldn't be written ([hasGone]).
     */
    fun drafts(): List<DraftNode> {
        writeUnwritten()
        // Told by its id alone: asked of the sends, one that goes between the two reads would be listed, and copied to the account's Drafts.
        return draftsAndGone().filter { !SendNode.isId(it.id) && !hasGone(it) }.sortedByDescending { it.modifiedAt }
    }

    /** [drafts], and the messages that have gone, kept for their copies in Sent. */
    private fun draftsAndGone(): List<DraftNode> = pm.query(
        QuerySpecification.withStatement("MATCH (d:Draft) RETURN properties(d)").transform(DraftNode::class.java),
    )

    fun draft(id: String): DraftNode? = pm.query(
        QuerySpecification.withStatement("MATCH (d:Draft {id: \$id}) RETURN properties(d)").bind(mapOf("id" to id)).transform(DraftNode::class.java),
    ).firstOrNull()

    /**
     * Keeps [d] as given, in place of what was kept under its id (a field left empty is emptied), when it is newer: its
     * [DraftNode.rev] greater than the kept one's. Gives what is kept after: [d], or the newer one that stays. Keeping it
     * lifts a Discard's tombstone (Undo; the caller checks its revision first, [draftTombstone]), never a send's. What
     * was noted of the message it answers stays, or is noted now if that one left before it was first kept; so does when Send was
     * first pressed on it, noted as a draft without a send id, or its very first revision, has one.
     */
    fun saveDraftIfNewer(d: DraftNode): DraftNode = transaction {
        val kept = draft(d.id)
        val pressedAt = if (d.sendId == null) null else if (kept?.sendId == d.sendId) kept.pressedAt else if (kept != null || d.rev == 1L) System.currentTimeMillis() else null
        val left = if (kept == null) draftTombstone(d.id) else null
        if (kept != null && d.rev <= kept.rev) kept
        else d.copy(adopt = kept?.adopt ?: d.adopt ?: left?.adopt, adopted = kept?.adopted ?: left?.adopted ?: d.adopted.takeIf { kept?.adopt == null && left?.adopt == null }, changedTo = kept?.changedTo ?: left?.changedTo, bccFrom = d.bccFrom ?: kept?.bccFrom, pressedAt = pressedAt, tookFiles = kept?.tookFiles ?: left?.tookFiles ?: d.tookFiles,
            goneFrom = kept?.goneFrom ?: left?.goneFrom, goneAt = kept?.goneAt ?: left?.goneAt, goneIn = kept?.goneAccounts() ?: left?.goneIn, sentAs = kept?.sentAs ?: left?.sentAs).noting(kept?.takeIf { it.inReplyTo == d.inReplyTo }?.answered() ?: d.inReplyTo?.let(::whenItLeft)).also {
            gom.save(it, nullPolicy = NullPolicy.CLEAR)
            named(it.attachments)
            exec("MATCH (g:DraftTombstone {id: \$id, reason: \$why}) DETACH DELETE g", mapOf("id" to d.id, "why" to DraftTombstoneNode.DISCARDED))
        }
    }

    /**
     * Notes what became of the draft made elsewhere that draft [id] took over ([DraftNode.adopted], [DraftNode.changedTo]):
     * on its tombstone once it is discarded, for an Undo. What was noted as changed or gone stays so.
     */
    fun noteAdopted(id: String, what: String, changedTo: String? = null): Unit = transaction {
        draft(id)?.let { if (it.adopted != DraftNode.CHANGED && it.adopted != DraftNode.GONE) gom.save(it.copy(adopted = what, changedTo = changedTo), nullPolicy = NullPolicy.CLEAR) }
            ?: draftTombstone(id)?.let { if (it.adopted != DraftNode.CHANGED && it.adopted != DraftNode.GONE) gom.save(it.copy(adopted = what, changedTo = changedTo), nullPolicy = NullPolicy.CLEAR) }
    }

    /**
     * Notes that draft [id]'s copy, made at [from], was found gone at [at] ([DraftNode.goneFrom], #179): on its tombstone once it
     * is discarded, for an Undo. The earliest such copy's time stays. [account]: whose Drafts it was in, after any others noted before. [sent]: its message is in Sent for certain.
     */
    fun noteGone(id: String, account: String, from: Long, at: Long, sent: Boolean = false): Unit = transaction {
        val known = if (sent) DraftNode.SOMEWHERE else null
        draft(id)?.let { gom.save(it.copy(goneFrom = minOf(from, it.goneFrom ?: from), goneAt = at, goneIn = it.goneAccounts().orEmpty() - account + account, sentAs = it.sentAs ?: known), nullPolicy = NullPolicy.CLEAR) }
            ?: draftTombstone(id)?.let { gom.save(it.copy(goneFrom = minOf(from, it.goneFrom ?: from), goneAt = at, goneIn = it.goneIn.orEmpty() - account + account, sentAs = it.sentAs ?: known), nullPolicy = NullPolicy.CLEAR) }
    }

    /** Notes [message], in Sent, as what draft [id] was most likely sent as ([DraftNode.sentAs]). */
    fun noteSentAs(id: String, message: String): Unit = transaction {
        draft(id)?.let { gom.save(it.copy(sentAs = message), nullPolicy = NullPolicy.CLEAR) }
    }

    /** A message in Sent, as far as a draft is told by it: who it went to (To and Cc) and its subject. */
    data class SentMessage(val id: String, val subject: String?, val to: List<String>)

    /** [account]'s messages in Sent from [since] and before [until], newest first (#179). */
    fun sentBetween(account: String, since: Long, until: Long): List<SentMessage> {
        val spans = (TimeSpans.of(until) downTo TimeSpans.of(since)).toList()
        val found = if (timeSpansKept) rows(SENT_IN_SPANS, within(listOf(account), since, until) + ("spans" to spans)) else rows(SENT_WITHIN, within(listOf(account), since, until))
        return found.filter { isSent((it["labels"] as? List<*>).orEmpty().map(Any?::toString)) }
            .map { m -> SentMessage(m["id"] as String, m["subject"] as String?, listOf("to", "cc").flatMap { (m[it] as? List<*>).orEmpty().map(Any?::toString) }) }
    }

    /** The store id of the version Mail made of draft [id], made elsewhere, by flagging it ([DraftVersionNode]); else [id]. */
    fun draftNow(id: String): String = pm.query(
        QuerySpecification.withStatement("MATCH (v:DraftVersion {id: \$id}) RETURN v.now").bind(mapOf("id" to id)).transform(String::class.java),
    ).firstOrNull() ?: id

    /** Whether [version] is draft [id] as it was, or as Mail made it since. */
    fun isDraftVersion(id: String, version: String) = version == id || version == draftNow(id)

    /** The message of draft [id], made elsewhere, that something here was opened from: as that version, or as the one Mail made of it since. */
    fun draftOpened(id: String): MessageNode? = messages(listOf(id)).firstOrNull() ?: draftNow(id).takeIf { it != id }?.let { messages(listOf(it)).firstOrNull() }

    /** Mail made version [now] of [account]'s draft [was], changing nothing it says; not noted once the account has been signed out of. */
    fun noteDraftVersion(account: String, was: String, now: String) {
        if (was == now) return
        transaction {
            if (account(account) == null) return@transaction
            exec("MATCH (v:DraftVersion {now: \$was}) SET v.now = \$now", mapOf("was" to was, "now" to now))
            gom.save(DraftVersionNode(was, account, now))
        }
    }

    /** [account]'s copy of draft [id] (#43), if there is one. */
    fun draftCopy(id: String, account: String): DraftCopyNode? = pm.query(
        QuerySpecification.withStatement("MATCH (c:DraftCopy {id: \$id}) RETURN properties(c)").bind(mapOf("id" to DraftCopyNode.idOf(id, account))).transform(DraftCopyNode::class.java),
    ).firstOrNull()

    /** Every copy in [account]'s Drafts, its draft still here or not. */
    fun draftCopiesIn(account: String): List<DraftCopyNode> = pm.query(
        QuerySpecification.withStatement("MATCH (c:DraftCopy {account: \$a}) RETURN properties(c)").bind(mapOf("a" to account)).transform(DraftCopyNode::class.java),
    )

    /**
     * [account]'s drafts, by id: those its own Drafts has a copy of that says the same, as Mail last knew, and those it hasn't,
     * whose words signing out would lose (#66). One whose window or revision alone changed since says the same ([DraftCopyNode.says]);
     * one with a recipient half typed never does, as copies leave that out (#341).
     */
    fun draftsCopied(account: String): Pair<List<String>, List<String>> =
        drafts().filter { it.account == account }.partition { d -> draftCopy(d.id, account).let { it?.serverId != null && (it.rev >= d.rev || it.says == d.says()) } && listOf(d.to, d.cc, d.bcc).none(Addresses::halfTyped) }
            .let { (copied, not) -> copied.map { it.id } to not.map { it.id } }

    /** Keeps copy [c] as given: for one just begun; after a call to the server, [updateDraftCopy]. */
    fun saveDraftCopy(c: DraftCopyNode): DraftCopyNode = transaction { gom.save(c, nullPolicy = NullPolicy.CLEAR); c }

    /**
     * Changes copy [c] as it is kept now ([change] giving null deletes it), only if it is still there with [c]'s
     * Message-ID: false, and nothing written, when the account was signed out since, or a new copy begun.
     */
    fun updateDraftCopy(c: DraftCopyNode, change: (DraftCopyNode) -> DraftCopyNode?): Boolean = transaction {
        val now = draftCopy(c.draftId, c.account)?.takeIf { it.messageId == c.messageId } ?: return@transaction false
        val next = change(now)
        if (next != null) saveDraftCopy(next) else exec("MATCH (c:DraftCopy {id: \$id}) DETACH DELETE c", mapOf("id" to now.id))
        true
    }

    /** Provider ids and Message-IDs (bare, lower case) that are Mail's own copies of drafts in [account]'s Drafts. */
    data class DraftCopies(val providerIds: Set<String>, val messageIds: Set<String>) {
        val isEmpty get() = providerIds.isEmpty() && messageIds.isEmpty()

        /** Whether [m] (a message the sync brings) is one of them: a draft whose id or Message-ID is a handle's. */
        fun holds(m: MessageNode): Boolean =
            Gmail.DRAFT in m.labelIds.orEmpty() && (m.providerId in providerIds || m.messageId?.let(::bareMessageId) in messageIds)
    }

    fun draftCopies(account: String): DraftCopies {
        val linked = draftCopiesIn(account).filter { it.messageId != null }
        return DraftCopies(
            providerIds = linked.flatMap { listOfNotNull(it.serverId, it.serverMessage) }.toSet(),
            // By Message-ID only while the copy's id isn't known (being made, its answer lost): a message carrying it
            // under another id is another app's version, the server's own draft (Gmail's sync never brings it again).
            messageIds = linked.filter { it.serverId == null }.map { bareMessageId(it.messageId!!) }.toSet(),
        )
    }

    /** Notes that the discarded draft [id]'s copy, saying [says], was sent on another device ([DraftTombstoneNode.sentElsewhere]). */
    fun noteSentElsewhere(id: String, says: String) = transaction {
        draftTombstone(id)?.takeIf { it.reason == DraftTombstoneNode.DISCARDED }?.let { gom.save(it.copy(sentElsewhere = says), nullPolicy = NullPolicy.CLEAR) }
    }

    /** What is left of a draft removed by a send or a Discard ([removeDraft]), if it was. */
    fun draftTombstone(id: String): DraftTombstoneNode? = pm.query(
        QuerySpecification.withStatement("MATCH (g:DraftTombstone {id: \$id}) RETURN properties(g)").bind(mapOf("id" to id)).transform(DraftTombstoneNode::class.java),
    ).firstOrNull()

    /**
     * Removes a draft (its message sent, or discarded), leaving its tombstone: its revision the newest of the kept
     * draft's, [rev] (the newest the page had given out) and an earlier tombstone's; sent once either removal was a
     * send. Left though there was no draft, as a save may still be on its way; but not for a Discard of one never
     * saved (no draft, no revision given out: a Compose window closed untouched), which nothing can make again. True if
     * there was one.
     */
    fun removeDraft(id: String, reason: String, rev: Long = 0, at: Long = System.currentTimeMillis()): Boolean = transaction {
        val kept = draft(id)
        val before = draftTombstone(id)
        if (kept != null) exec("MATCH (d:Draft {id: \$id}) DETACH DELETE d", mapOf("id" to id))
        // An Undo keeps it again: as the same reply.
        kept?.answered()?.let { departed[kept.inReplyTo!!] = it }
        if (kept == null && before == null && rev <= 0 && reason == DraftTombstoneNode.DISCARDED) return@transaction false
        val sent = reason == DraftTombstoneNode.SENT || before?.reason == DraftTombstoneNode.SENT
        gom.save(
            DraftTombstoneNode(
                id = id, rev = maxOf(rev, kept?.rev ?: 0, before?.rev ?: 0), reason = if (sent) DraftTombstoneNode.SENT else DraftTombstoneNode.DISCARDED,
                at = at, sentElsewhere = before?.sentElsewhere, adopt = kept?.adopt ?: before?.adopt,
                adopted = if (kept != null) kept.adopted else before?.adopted, changedTo = if (kept != null) kept.changedTo else before?.changedTo,
                tookFiles = if (kept != null) kept.tookFiles else before?.tookFiles,
                goneFrom = if (kept != null) kept.goneFrom else before?.goneFrom, goneAt = if (kept != null) kept.goneAt else before?.goneAt, goneIn = if (kept != null) kept.goneAccounts() else before?.goneIn,
                sentAs = if (kept != null) kept.sentAs else before?.sentAs,
                account = kept?.account ?: before?.account,
            ),
        )
        kept != null
    }

    /**
     * What replies say of messages no longer held, by the id each was held by: for a reply first kept, or sent, after
     * its message left (its Compose window open meanwhile). A draft already kept has it noted ([noteDeparted]). In
     * memory: the last [DEPARTED_KEPT] to leave since Mail started, as no window outlasts that without its draft.
     */
    private val departed: MutableMap<String, Answered> = Collections.synchronizedMap(object : LinkedHashMap<String, Answered>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Answered>) = size > DEPARTED_KEPT
    })

    /** What was noted of message [id] as it left, unless it is held (again). */
    private fun whenItLeft(id: String): Answered? = departed[id]?.takeIf { messages(listOf(id)).isEmpty() }

    private fun DraftNode.noting(a: Answered?) = copy(answersMessageId = a?.messageId, answersReferences = a?.references, answersThread = a?.thread)

    private fun MessageNode.asAnswered() =
        Answered(messageId ?: "".takeIf { idsRead == true }, references.orEmpty(), Splits.providerThread(threadId), providerId)

    /** Notes what replies say of [leaving], messages about to be deleted: on the drafts kept (and the messages waiting for their copy in Sent) that answer them, and for those kept later. */
    private fun noteDeparted(leaving: Collection<String>) {
        val waiting = draftsAndGone().filter { it.inReplyTo != null && it.answersMessageId == null }.groupBy { it.inReplyTo!! }
        for (batch in leaving.chunked(500)) for (m in messages(batch)) {
            val a = m.asAnswered().copy(providerId = null)
            if (a.messageId == null) continue
            departed[m.id] = a
            for (d in waiting[m.id].orEmpty()) gom.save(d.noting(a), nullPolicy = NullPolicy.CLEAR)
        }
    }

    /**
     * What a reply from [account] says of the message it answers, by the id that had when it was answered: as noted on
     * [draft] (the draft it was written in, when it answers that message) if it has left since, else the message held
     * by that id, else as noted when it left this run. Null for one [account] never held, or whose headers weren't read
     * before it left: never guessed. The note comes first, as another message may have the id by now (another IMAP
     * folder with the same UIDVALIDITY).
     */
    fun answered(account: String, id: String, draft: DraftNode?): Answered? {
        if (Ids.accountOf(id) != account) return null
        val noted = draft?.takeIf { it.inReplyTo == id }?.answered()
            ?: messages(listOf(id)).firstOrNull()?.let { return it.asAnswered() }
            ?: departed[id]
        return noted?.let { it.copy(thread = it.thread?.takeIf { t -> holdsProviderThread(account, t) }) }
    }

    /** Whether [account] holds a message of the provider's thread [thread], [besides] one (by its node id). */
    fun holdsProviderThread(account: String, thread: String, besides: String? = null): Boolean = messagesOf(
        pm.query(
            QuerySpecification.withStatement("MATCH (t:Thread {providerId: \$p}) WHERE t.account = \$a RETURN t.id")
                .bind(mapOf("p" to thread, "a" to account)).transform(String::class.java),
        ),
    ).any { it.id != besides }

    // ---- sender pictures (BIMI logos) -----------------------------------------------------------------------------

    /** The domains an account's mail passed DMARC for ([MessageNode.dmarcDomain]), each once, in no order: as kept ([DmarcDomainNode]), a row a domain. */
    fun dmarcDomains(account: String): List<String> =
        if (readsKept) rows(DMARC_DOMAINS_OF_ACCOUNT, mapOf("a" to account)).map { it["d"] as String } else dmarcDomainsScanned(account)

    /** [dmarcDomains] from every message of the account: before the reads are kept, and for tests to compare with. */
    internal fun dmarcDomainsScanned(account: String): List<String> = pm.query(
        QuerySpecification.withStatement("MATCH (m:Message {account: \$a}) WHERE m.dmarcDomain IS NOT NULL RETURN DISTINCT m.dmarcDomain")
            .bind(mapOf("a" to account)).transform(String::class.java),
    )

    /** An account's pictures looked up, with a logo or not. */
    fun pictures(account: String): List<PictureNode> = pm.query(
        QuerySpecification.withStatement("MATCH (p:Picture {account: \$a}) RETURN properties(p)")
            .bind(mapOf("a" to account)).transform(PictureNode::class.java),
    )

    /** Every account's lookups of [domain]: another account's fresh one is used rather than looked up again. */
    fun picturesOf(domain: String): List<PictureNode> = pm.query(
        QuerySpecification.withStatement("MATCH (p:Picture) WHERE p.domain = \$d RETURN properties(p)")
            .bind(mapOf("d" to domain)).transform(PictureNode::class.java),
    )

    /** A logo by its hash, if one of [accounts] has it. */
    fun pictureByHash(hash: String, accounts: Collection<String>): PictureNode? = pm.query(
        QuerySpecification.withStatement("MATCH (p:Picture {hash: \$h}) RETURN properties(p)")
            .bind(mapOf("h" to hash)).transform(PictureNode::class.java),
    ).firstOrNull { it.account in accounts && it.file != null }

    /** The threads with mail of [account] that passed DMARC for [domain]: all that show its logo are among them. */
    private fun threadsPassing(account: String, domain: String): List<String> = threadsPassing(account, listOf(domain))

    /** [threadsPassing] for any of [domains]. */
    internal fun threadsPassing(account: String, domains: Collection<String>): List<String> = domains.toSet().chunked(500).flatMap { batch ->
        rows(THREADS_PASSING, mapOf("ds" to batch)).filter { it["a"] == account }.map { it["t"] as String }
    }.distinct()

    /**
     * Keeps [p], replacing what was kept for its account and domain; an open window is told of a new logo's threads.
     * Gives the file it replaced, if any, to delete.
     */
    fun savePicture(p: PictureNode): String? = transaction {
        val before = pm.query(
            QuerySpecification.withStatement("MATCH (p:Picture {id: \$id}) RETURN properties(p)").bind(mapOf("id" to p.id)).transform(PictureNode::class.java),
        ).firstOrNull()
        exec("MATCH (p:Picture {id: \$id}) DETACH DELETE p", mapOf("id" to p.id))
        gom.saveAll(listOf(p))
        if (p.hash != null && p.hash != before?.hash) changed(Changes.Kind.CONTENT, threadsPassing(p.account, p.domain))
        before?.file?.takeIf { it != p.file }
    }

    /** Forgets every picture (lookups turned off): gives their files, to delete. */
    fun removePictures(): List<String> = transaction {
        val files = pm.query(
            QuerySpecification.withStatement("MATCH (p:Picture) WHERE p.file IS NOT NULL RETURN p.file").transform(String::class.java),
        )
        exec("MATCH (p:Picture) DETACH DELETE p", emptyMap())
        files
    }

    // ---- senders' pictures from the web ---------------------------------------------------------------------------

    /** Someone mail is from, their address proven theirs by DMARC for its [domain]. */
    data class Sender(val email: String, val domain: String)

    /**
     * Who [account]'s mail since [since] is from, newest first, each once: only mail proven for them ([MessageNode.provenDomain]) that isn't spam.
     * None until the spans it is found by are kept ([TimeSpans]).
     */
    fun sendersProven(account: String, since: Long): List<Sender> {
        if (!timeSpansKept) return emptyList()
        val now = System.currentTimeMillis()
        return TimeSpans.newestFirst(since, null, now).flatMap { spans ->
            rows(SENDERS_PROVEN_IN_SPANS, mapOf("a" to account, "spans" to spans, "since" to since))
                .sortedByDescending { (it["at"] as Number).toLong() }
                .map { Sender(it["e"] as String, it["d"] as String) }
        }.distinct().toList()
    }

    /** What each source of pictures on the web gave for [account]'s senders, or [source] alone. */
    fun webPictures(account: String, source: String? = null): List<WebPictureNode> = pm.query(
        QuerySpecification.withStatement("MATCH (p:WebPicture {account: \$a}) RETURN properties(p)")
            .bind(mapOf("a" to account)).transform(WebPictureNode::class.java),
    ).filter { source == null || it.source == source }

    /** Every account's, of [source] for [key]. */
    fun webPicturesOf(source: String, key: String): List<WebPictureNode> = pm.query(
        QuerySpecification.withStatement("MATCH (p:WebPicture {key: \$k}) RETURN properties(p)")
            .bind(mapOf("k" to key)).transform(WebPictureNode::class.java),
    ).filter { it.source == source }

    /** The hashes of those of [ids] ([WebPictureNode.idOf]) that have a picture, by id. */
    fun webPictureHashes(ids: Collection<String>): Map<String, String> = ids.toSet().chunked(500).flatMap { batch ->
        rows("UNWIND \$ids AS id MATCH (p:WebPicture {id: id}) WHERE p.hash IS NOT NULL RETURN {id: p.id, h: p.hash}", mapOf("ids" to batch))
    }.associate { it["id"] as String to it["h"] as String }

    /** A picture from the web by its hash, if one of [accounts] has it. */
    fun webPictureByHash(hash: String, accounts: Collection<String>): WebPictureNode? = pm.query(
        QuerySpecification.withStatement("MATCH (p:WebPicture {hash: \$h}) RETURN properties(p)")
            .bind(mapOf("h" to hash)).transform(WebPictureNode::class.java),
    ).firstOrNull { it.account in accounts && it.file != null }

    /** The threads with [account]'s mail from [email] that passed DMARC: those that show their picture. */
    internal fun threadsProvenFrom(account: String, email: String): List<String> = pm.query(
        QuerySpecification.withStatement("MATCH (m:Message {account: \$a, fromEmail: \$e}) WHERE m.senderRead = '${MessageNode.SENDER_STRICTLY}' RETURN DISTINCT m.threadId")
            .bind(mapOf("a" to account, "e" to email)).transform(String::class.java),
    )

    /** Keeps [p] in place of what was kept for its sender, an open window told of the [threads] that show it when the picture is another; gives the file it replaced, if any, to delete. */
    fun saveWebPicture(p: WebPictureNode, threads: (List<WebPictureNode>) -> Collection<String> = { emptyList() }): String? = transaction {
        val before = pm.query(
            QuerySpecification.withStatement("MATCH (p:WebPicture {id: \$id}) RETURN properties(p)").bind(mapOf("id" to p.id)).transform(WebPictureNode::class.java),
        ).firstOrNull()
        gom.save(p, nullPolicy = NullPolicy.CLEAR)
        if (p.hash != before?.hash) changed(Changes.Kind.CONTENT, threads(listOf(p)))
        before?.file?.takeIf { it != p.file }
    }

    /** Forgets every picture from [source], open windows told of the [threads] that showed each; gives their files, to delete. */
    fun removeWebPictures(source: String, threads: (List<WebPictureNode>) -> Collection<String> = { emptyList() }): List<String> = transaction {
        val kept = pm.query(
            QuerySpecification.withStatement("MATCH (p:WebPicture {source: \$s}) RETURN properties(p)").bind(mapOf("s" to source)).transform(WebPictureNode::class.java),
        )
        exec("MATCH (p:WebPicture {source: \$s}) DETACH DELETE p", mapOf("s" to source))
        val shown = kept.filter { it.hash != null }
        if (shown.isNotEmpty()) changed(Changes.Kind.CONTENT, threads(shown))
        shown.mapNotNull { it.file }
    }

    // ---- IMAP folders ---------------------------------------------------------------------------------------------

    fun folders(account: String): List<FolderNode> = pm.query(
        QuerySpecification.withStatement("MATCH (f:ImapFolder) WHERE f.account = \$a RETURN properties(f)")
            .bind(mapOf("a" to account)).transform(FolderNode::class.java),
    )

    /** The whole folder node as given: a null field clears what was there. */
    fun saveFolder(f: FolderNode) {
        transaction { gom.save(f, nullPolicy = NullPolicy.CLEAR) }
    }

    fun deleteFolder(id: String) {
        transaction { exec("MATCH (f:ImapFolder {id: \$id}) DETACH DELETE f", mapOf("id" to id)) }
    }

    /**
     * One stored message's id, provider id and labels: what a sync compares with the server. [answersUnread]: a
     * draft that answers something, stored before Mail kept what ([MessageNode.answersId]).
     */
    data class Held(val id: String, val providerId: String, val labelIds: Set<String>, val answersUnread: Boolean = false, /** Its headers are here. */ val fetched: Boolean = true)

    /** Every message of [account] stored, as [Held]. */
    fun held(account: String): List<Held> = pm.query(
        QuerySpecification.withStatement("MATCH (m:Message) WHERE m.account = \$a RETURN $HELD")
            .bind(mapOf("a" to account)).transform(Map::class.java),
    ).map(::heldOf)

    private fun heldOf(r: Map<*, *>): Held {
        val labels = (r["l"] as? Collection<*>).orEmpty().map { it.toString() }.toSet()
        return Held(r["id"] as String, r["p"] as String, labels, answersUnread = r["r"] != null && r["a"] == null && Gmail.DRAFT in labels, fetched = r["f"] == true)
    }

    /**
     * Those of [account]'s messages stored under [providerIds], as [Held], found without reading the rest. The
     * account is looked at here: asked for in the query too, SQLite goes by its index, not the provider id's, and reads
     * every message of the account for each.
     */
    fun held(account: String, providerIds: Collection<String>): List<Held> = if (providerIds.isEmpty()) emptyList() else pm.query(
        QuerySpecification.withStatement(HELD_AS)
            .bind(mapOf("ids" to providerIds.toList())).transform(Map::class.java),
    ).map(::heldOf).filter { Ids.accountOf(it.id) == account }

    /**
     * The ids of [account]'s messages stored under [providerIds]: another than the provider id makes for a version of a
     * Microsoft draft.
     */
    fun heldAs(account: String, providerIds: Collection<String>): List<String> = held(account, providerIds).map { it.id }

    fun saveLabels(labels: Collection<LabelNode>) {
        if (labels.isNotEmpty()) transaction { gom.saveAll(labels) }
    }

    // ---- listing --------------------------------------------------------------------------------------------------

    /**
     * Stubs for listed messages, and their threads, owned by [account]. A stub carries no fetched fields, so listing
     * again (after an interrupted sync, or a full resync) leaves what was fetched as it was.
     */
    fun saveStubs(account: String, given: List<MessageNode>) {
        if (given.isEmpty()) return
        transaction {
            val held = storedThreads(given.map { it.id })
            // A message held in a part of its provider thread ([Splits]) stays there: listing knows only the provider's thread.
            val stubs = given.map { m -> held[m.id]?.takeIf { it != m.threadId && Splits.base(it) == m.threadId }?.let { m.copy(threadId = it) } ?: m }
            val threads = stubs.map { it.threadId }.distinct()
            gom.saveAll(stubs)
            // One held listed in another thread now: the reads of both ([Reads]) say so.
            val moved = stubs.filter { m -> held[m.id].let { it != null && it != m.threadId } }
            if (moved.isNotEmpty()) keepReadsOf(moved.flatMap { listOf(held.getValue(it.id), it.threadId) })
            gom.saveAll(threads.map(::threadNode))
            exec(
                """
                MATCH (a:Account {id: ${'$'}account})
                UNWIND ${'$'}threads AS tid
                MATCH (t:Thread {id: tid})
                MERGE (a)-[:OWNS]->(t)
                """,
                mapOf("account" to account, "threads" to threads),
            )
            exec(
                """
                UNWIND ${'$'}rows AS r
                MATCH (m:Message {id: r.m})
                MATCH (t:Thread {id: r.t})
                MERGE (m)-[:IN_THREAD]->(t)
                """,
                mapOf("rows" to stubs.map { mapOf("m" to it.id, "t" to it.threadId) }),
            )
        }
    }

    /** Listed messages not yet fetched, newest first. */
    fun unfetched(account: String, limit: Int): List<MessageNode> = pm.query(
        QuerySpecification.withStatement(
            """
            MATCH (m:Message) WHERE m.account = ${'$'}account AND m.fetched IS NULL
            RETURN properties(m) ORDER BY m.listOrder LIMIT ${'$'}limit
            """.trimIndent(),
        ).bind(mapOf("account" to account, "limit" to limit)).transform(MessageNode::class.java),
    )

    /** How many [unfetched] there are. */
    fun unfetchedCount(account: String): Long = count("MATCH (m:Message) WHERE m.account = \$a AND m.fetched IS NULL RETURN count(m)", mapOf("a" to account))

    /** Whether any message of [account] is here, headers and all. */
    fun holdsFetched(account: String): Boolean = count("MATCH (m:Message) WHERE m.account = \$a AND m.fetched = true RETURN count(m)", mapOf("a" to account)) > 0

    /** Those of [threadIds] with a message listed and not yet fetched ([unfetched]). */
    fun threadsToCome(threadIds: Set<String>): Set<String> =
        ids(THREADS_TO_COME, threadIds.toList()).toSet()

    /** Messages of [account] the listing [run] didn't see (node ids). */
    fun unlisted(account: String, run: String): List<String> = pm.query(
        QuerySpecification.withStatement(
            "MATCH (m:Message) WHERE m.account = \$account AND (m.listedIn IS NULL OR m.listedIn <> \$run) RETURN m.id",
        ).bind(mapOf("account" to account, "run" to run)).transform(String::class.java),
    )

    /** Stubs Gmail refuses to give (fetched = false): not asked for again, and counted in the status. */
    fun markUnfetchable(stubs: List<MessageNode>) {
        if (stubs.isNotEmpty()) transaction {
            gom.saveAll(stubs.map { it.copy(fetched = false) })
            keepReadsOf(threadsOfMessages(stubs.map { it.id }))
        }
    }

    // ---- threads from headers ------------------------------------------------------------------------------------

    /**
     * Each message's place among messages by Message-ID ([MessageIdNode]): it IS its id; its id REPLIES_TO the one it
     * answers and REFERS_TO each of its References. Ids not held are placeholders, joined as their messages arrive.
     * MERGE only: the headers of a message never change, and a copy in another account links to the same ids. Call in
     * a transaction.
     */
    private fun linkThreading(nodes: List<MessageNode>) {
        val withId = nodes.filter { it.messageId != null }
        if (withId.isEmpty()) return
        val ids = withId.flatMap { listOfNotNull(it.messageId, it.inReplyTo) + it.references.orEmpty() }.distinct()
        gom.saveAll(ids.map { MessageIdNode(id = it) })
        exec(
            "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) MATCH (i:MessageId {id: r.i}) MERGE (m)-[:IS]->(i)",
            mapOf("rows" to withId.map { mapOf("m" to it.id, "i" to it.messageId) }),
        )
        val replies = withId.filter { it.inReplyTo != null && it.inReplyTo != it.messageId }
        if (replies.isNotEmpty()) exec(
            "UNWIND \$rows AS r MATCH (i:MessageId {id: r.i}) MATCH (p:MessageId {id: r.p}) MERGE (i)-[:REPLIES_TO]->(p)",
            mapOf("rows" to replies.map { mapOf("i" to it.messageId, "p" to it.inReplyTo) }),
        )
        val refs = withId.flatMap { m -> m.references.orEmpty().filter { it != m.messageId }.map { mapOf("i" to m.messageId, "r" to it) } }
        if (refs.isNotEmpty()) exec(
            "UNWIND \$rows AS r MATCH (i:MessageId {id: r.i}) MATCH (p:MessageId {id: r.r}) MERGE (i)-[:REFERS_TO]->(p)",
            mapOf("rows" to refs),
        )
        joinConversations(withId)
    }

    /**
     * Joins the conversation of each of [nodes]' threads with those of every thread holding a message related to it:
     * the same Message-ID, one it answers or refers to, one that answers or refers to it, or one that answers or refers
     * to a message it answers or refers to that isn't held (two replies to a message sent from elsewhere). The joined conversation
     * takes the smallest id of those it joins. Conversations are split only by the person ([splitOff]): a message deleted later leaves
     * its threads joined. The threads moved are published as changed ([Changes.Kind.CONTENT]). Call in a transaction, after the links are made.
     */
    private fun joinConversations(nodes: List<MessageNode>) {
        val related = HashMap<String, MutableSet<String>>()  // message's thread -> related Message-IDs
        for (n in nodes) related.getOrPut(n.threadId) { HashSet() } += listOfNotNull(n.messageId, n.inReplyTo) + n.references.orEmpty()
        val own = nodes.mapNotNull { it.messageId }.distinct()
        val pointing = HashMap<String, MutableSet<String>>()  // Message-ID -> Message-IDs that answer or refer to it
        for (batch in own.chunked(500)) for (row in pairs(
            "UNWIND \$ids AS id MATCH (i:MessageId)-[e]->(:MessageId {id: id}) WHERE type(e) IN ['REPLIES_TO', 'REFERS_TO'] RETURN {a: id, b: i.id}", batch,
        )) pointing.getOrPut(row.first) { HashSet() } += row.second
        for (n in nodes) n.messageId?.let { pointing[it] }?.let { related.getValue(n.threadId) += it }
        val ids = related.values.flatten().distinct()
        val threadsOf = HashMap<String, MutableSet<String>>()  // Message-ID -> threads of messages that are it
        fun threadsOf(ids: Collection<String>) {
            for (batch in ids.toList().chunked(500)) for (row in pairs(
                "UNWIND \$ids AS id MATCH (m:Message)-[:IS]->(:MessageId {id: id}) RETURN {a: id, b: m.threadId}", batch,
            )) threadsOf.getOrPut(row.first) { HashSet() } += row.second
        }
        threadsOf(ids)
        // A message answered or referred to that no message here is (sent from elsewhere, in a folder Mail doesn't sync,
        // deleted, or not read yet: IMAP reads the Inbox before Sent) joins nothing by itself, so the messages that
        // answer or refer to it are related to each other through it, as in JWZ's threading (#286). Gmail's threads
        // hold such replies together by themselves; an IMAP message is a thread of its own.
        val unheld = nodes.flatMap(::ancestorsOf).distinct().filter { it !in threadsOf }
        val siblingGroups = ArrayList<Set<String>>()
        if (unheld.isNotEmpty()) {
            val siblings = HashMap<String, MutableSet<String>>()  // Message-ID not held -> Message-IDs that answer or refer to it
            for (batch in unheld.chunked(500)) for (row in pairs(
                "UNWIND \$ids AS id MATCH (i:MessageId)-[e]->(:MessageId {id: id}) WHERE type(e) IN ['REPLIES_TO', 'REFERS_TO'] RETURN {a: id, b: i.id}", batch,
            )) siblings.getOrPut(row.first) { HashSet() } += row.second
            threadsOf(siblings.values.flatten().distinct().filter { it !in threadsOf })
            // One group for each message not held and side of a split, not its replies added to each of [nodes]' threads:
            // thousands of replies to one (a bot's alerts, an issue's notifications) would be thousands squared.
            val naming = HashMap<Pair<String, String?>, MutableSet<String>>()  // (Message-ID not held, side) -> threads of [nodes] naming it
            for (n in nodes) for (a in ancestorsOf(n)) if (a in siblings) naming.getOrPut(a to Splits.joinedBy(n.threadId)) { HashSet() } += n.threadId
            for ((key, ts) in naming) siblingGroups += siblings.getValue(key.first).flatMap { threadsOf[it].orEmpty() }.filter { Splits.joinedBy(it) == key.second }.toSet() + ts
        }
        // Never across a split ([Splits]): a reply to a split-off message names the messages before it too.
        mergeThreads(related.map { (t, rel) -> rel.flatMap { threadsOf[it].orEmpty() }.filter { Splits.joinedBy(it) == Splits.joinedBy(t) }.toSet() + t } + siblingGroups)
    }

    /**
     * Makes the threads of each of [groups] one conversation, joining any they are part of already, under the smallest
     * id of those joined, and publishes the threads moved. Call in a transaction.
     */
    private fun mergeThreads(groups: List<Set<String>>) {
        val joins = groups.filter { it.size > 1 }
        if (joins.isEmpty()) return
        val threads = joins.flatten().distinct()
        val conv = HashMap<String, String>()
        for (batch in threads.chunked(500)) for (row in pairs(
            "UNWIND \$ids AS id MATCH (t:Thread {id: id}) RETURN {a: t.id, b: coalesce(t.conversation, t.id)}", batch,
        )) conv[row.first] = row.second
        // Union-find over conversation ids: each group's conversations become one, under the smallest id.
        val parent = HashMap<String, String>()
        fun find(x: String): String { var r = x; while (parent[r] != null && parent[r] != r) r = parent[r]!!; return r }
        for (g in joins) {
            val cs = g.mapNotNull { conv[it] }.map(::find).distinct().sorted()
            for (c in cs.drop(1)) parent[c] = cs.first()
        }
        val moves = parent.keys.map { it to find(it) }.filter { it.first != it.second }
        if (moves.isEmpty()) return
        // The threads moved are published as changed, so a window holding them loads them again in their new
        // conversation: as CONTENT, so one that hasn't them doesn't fetch them (the pass over a whole mailbox moves
        // thousands of old threads), and the content fetch isn't woken for mail that is already stored.
        // Each conversation's threads are found by the conversation's index, and one of its own by its id: an OR of
        // the two would be a scan of every thread for each conversation moved.
        val to = moves.toMap()
        val rows = moves.map { it.first }.chunked(500).flatMap { batch -> pairs(MEMBERS_BY_CONVERSATION, batch) + pairs(MEMBERS_BY_ID, batch) }
            .map { (from, t) -> mapOf("t" to t, "c" to to.getValue(from)) }
        for (batch in rows.chunked(500)) exec("UNWIND \$rows AS r MATCH (t:Thread {id: r.t}) SET t.conversation = r.c, t.inConversation = true", mapOf("rows" to batch))
        val moved = rows.map { it.getValue("t") as String }
        changed(Changes.Kind.CONTENT, moved)
    }

    /**
     * Joins the conversations of every stored message of [account] that has a Message-ID, [batch] at a time, each
     * batch in its own transaction: once per account, for mail linked before conversations were kept, and once more for
     * an IMAP account's mail stored before replies to a message not held were joined ([AccountNode.siblingsJoined]). Gives the count.
     * Ends between batches once [stop] says so, the rest not done.
     */
    fun joinStoredConversations(account: String, batch: Int = PASS, stop: () -> Boolean = { false }): Int {
        var n = 0
        for (some in passIds(STORED_WITH_MESSAGE_ID, mapOf("a" to account)).chunked(batch)) {
            if (stop()) return n
            // Read again: one deleted since the ids were is left out.
            val nodes = messages(some).filter { it.messageId != null }.sortedBy { it.id }
            if (nodes.isNotEmpty()) transaction { joinConversations(nodes) }
            n += nodes.size
        }
        return n
    }

    /**
     * The ids [cypher] gives (it returns one id a row), in order: what a pass over the whole store goes through, a batch
     * at a time, each batch read by id. On SQLite, Drivine's SQL found rows by an index for an equality only (up to drivine4j 12.1), never for a
     * range or an order (#298): a pass that asked for each batch as `id > $after ORDER BY id LIMIT n` read and sorted
     * every row it might take, every batch, and took time as the square of the mailbox (a minute and a half for an account
     * of 120,000 messages). The ids read once, and each batch by them, read each row once or twice.
     */
    private fun passIds(cypher: String, params: Map<String, Any?> = emptyMap()): List<String> =
        pm.query(QuerySpecification.withStatement(cypher).bind(params).transform(String::class.java)).sorted()

    /**
     * A one-time pass's work ([keepListings], [keepPeople], [keepTimeSpans]): [each] of [ids], [batch] at a time, ending between batches
     * once [stop] says so. Gives how many were done, and whether all were (the pass's marker is saved then).
     */
    private fun inBatches(ids: List<String>, batch: Int, stop: () -> Boolean, each: (List<String>) -> Unit): Pair<Int, Boolean> {
        var n = 0
        for (some in ids.chunked(batch)) {
            if (stop()) return n to false
            each(some)
            n += some.size
        }
        return n to true
    }

    /**
     * The one fallback of threads from headers, JWZ's: a reply whose mail app sent no In-Reply-To or References
     * ([Subjects.headerless]) joins the conversation of the latest message before it, within [Subjects.WINDOW_MS],
     * with the same subject ([MessageNode.subjectKey]), in the same account, and between the same people
     * ([Subjects.between]); a guess never joins two accounts' mail (headers do, being exact). Either side may
     * be among [nodes]: mail arrives newest first, so the reply is often held before what it answers. Messages whose
     * headers aren't read yet are never joined by their subject: Gmail's own thread stands until they are, and nor is
     * mail in Spam or the Trash ([Subjects.binned]), on either side. Call in a transaction, after [nodes] are saved.
     */
    private fun joinBySubject(nodes: List<MessageNode>) {
        // Spam and the Trash by the stored labels, below: [nodes] may have been read before a move out of the Trash.
        val keyed = nodes.filter { it.subjectKey != null && it.at != null }
        if (keyed.isEmpty()) return
        // Each key's messages around [nodes]' times, by the subject's index and then by time: one range a key.
        val ranges = keyed.groupBy { it.subjectKey!! }.map { (k, ms) ->
            mapOf("k" to k, "lo" to ms.minOf { it.at!! } - Subjects.WINDOW_MS, "hi" to ms.maxOf { it.at!! } + Subjects.WINDOW_MS)
        }
        val pool = HashMap<String, MessageNode>()
        for (batch in ranges.chunked(500)) for (m in pm.query(
            QuerySpecification.withStatement(BY_SUBJECT).bind(mapOf("rows" to batch)).transform(MessageNode::class.java),
        )) pool[m.id] = m
        val fresh = keyed.associateBy { it.id }
        // The stored copy where there is one: [nodes] may have been read before a relabel (into the Trash, say).
        for (m in keyed) pool.putIfAbsent(m.id, m)
        val own = accounts().map { it.email.lowercase(Locale.ROOT) }.toSet() + aliases()
        val groups = ArrayList<Set<String>>()
        for (same in pool.values.filter { it.at != null && !Subjects.binned(it) }.groupBy { it.subjectKey }.values) {
            if (same.size < 2) continue
            val byTime = same.sortedWith(compareBy({ it.at }, { it.id }))
            for ((i, reply) in byTime.withIndex()) {
                if (!Subjects.headerless(reply)) continue
                val answered = (i - 1 downTo 0).asSequence().map { byTime[it] }
                    .takeWhile { reply.at!! - it.at!! <= Subjects.WINDOW_MS }
                    // A copy of the reply itself (in another folder) is not what it answers.
                    .firstOrNull { it.account == reply.account && !(reply.messageId != null && it.messageId == reply.messageId) && Subjects.between(it, reply, own) }
                    ?: continue
                if ((reply.id in fresh || answered.id in fresh) && reply.threadId != answered.threadId && Splits.joinedBy(reply.threadId) == Splits.joinedBy(answered.threadId)) {
                    groups += setOf(reply.threadId, answered.threadId)
                }
            }
        }
        mergeThreads(groups)
    }

    /**
     * Keys every stored message of [account] by its subject, then joins its replies without threading headers by
     * them ([joinBySubject]), [batch] at a time, each batch in its own transaction: once per account, for mail stored
     * before. Gives the count of replies looked at. Ends between batches once [stop] says so, the rest not done.
     */
    fun joinStoredSubjects(account: String, batch: Int = PASS, stop: () -> Boolean = { false }): Int {
        for (some in passIds(STORED_WITH_SUBJECT, mapOf("a" to account)).chunked(batch)) {
            if (stop()) return 0
            val keys = messages(some).mapNotNull { m -> m.subject?.let(Subjects::key)?.let { mapOf("m" to m.id, "k" to it) } }
            if (keys.isNotEmpty()) transaction { exec("UNWIND \$rows AS r MATCH (m:Message {id: r.m}) SET m.subjectKey = r.k", mapOf("rows" to keys)) }
        }
        // With every key set, each reply finds what it answers whatever batch that was in.
        var n = 0
        for (some in passIds(STORED_UNTHREADED, mapOf("a" to account)).chunked(batch)) {
            if (stop()) return n
            val replies = messages(some).filter { it.subjectKey != null && it.idsRead == true && it.inReplyTo == null && Subjects.headerless(it) }.sortedBy { it.id }
            if (replies.isNotEmpty()) transaction { joinBySubject(replies) }
            n += replies.size
        }
        return n
    }

    /**
     * How the conversations from headers differ from Gmail's own threads in [account], counts only, for checking
     * threads from headers on real mail: of its Gmail threads, how many are joined with another of its threads
     * ([ThreadingComparison.joined]: a reply Gmail split off), and how many hold messages that no header links to the
     * rest ([ThreadingComparison.unlinked]: Gmail joined them by subject, or wrongly). Messages whose headers aren't
     * read yet are left out. The counts are kept ([AccountReadsNode]); the joined are counted from the account's threads
     * in a conversation with others ([ThreadNode.inConversation]) and their reads ([ThreadReadsNode]).
     */
    fun threadingComparison(account: String): ThreadingComparison {
        if (!readsKept) return threadingComparisonScanned(account)
        val sums = accountReads(account)
        // A Mail from before them forgets a conversation and leaves the flag, till the start's check ([checkReads]).
        val conv = rows(IN_CONVERSATION, mapOf("a" to account)).mapNotNull { r -> (r["b"] as String?)?.let { r["a"] as String to it } }
        // Those counted (with headers read) of the threads in conversations, and of the conversations' own.
        val counted = readsOfThreads((conv.map { it.first } + conv.map { it.second }).distinct())
            .filter { it.account == account && it.headersRead == true }.mapTo(HashSet()) { it.id }
        return ThreadingComparison(threads = sums?.threads?.toInt() ?: 0, joined = joined(conv, counted), unlinked = sums?.unlinked?.toInt() ?: 0)
    }

    /**
     * Of [conv] (thread to conversation, for the threads that name one), how many threads of [counted] are joined with
     * another of them: a conversation's own thread names none, being the conversation's id. Only threads counted count
     * (a thread deleted for good may still be a conversation's id; another account's never is one of these).
     */
    private fun joined(conv: List<Pair<String, String>>, counted: Set<String>): Int {
        val members = conv.groupBy({ it.second }, { it.first }).mapValues { (c, ts) -> (ts + c).filter { it in counted } }
        return members.values.filter { it.size > 1 }.sumOf { it.size }
    }

    /** [threadingComparison] from every message of the account: before the reads are kept, and for tests to compare with. */
    internal fun threadingComparisonScanned(account: String): ThreadingComparison {
        @Suppress("UNCHECKED_CAST")
        val rows = pm.query(
            QuerySpecification.withStatement(
                "MATCH (m:Message) WHERE m.account = \$a AND m.idsRead = true RETURN {t: m.threadId, i: m.messageId, r: m.inReplyTo, refs: m.references}",
            ).bind(mapOf("a" to account)).transform(Map::class.java),
        )
        val byThread = rows.groupBy { it["t"] as String }
        var unlinked = 0
        for (ms in byThread.values) {
            if (ms.size < 2) continue
            // Messages are linked when they name a Message-ID in common: their own, one they answer or refer to.
            val parent = IntArray(ms.size) { it }
            fun find(x: Int): Int { var r = x; while (parent[r] != r) r = parent[r]; return r }
            val owner = HashMap<String, Int>()
            for ((i, m) in ms.withIndex()) {
                val names = listOfNotNull(m["i"] as String?, m["r"] as String?) + ((m["refs"] as List<*>?)?.filterIsInstance<String>().orEmpty())
                for (id in names) {
                    val o = owner.putIfAbsent(id, i) ?: continue
                    parent[find(i)] = find(o)
                }
            }
            if (ms.indices.map(::find).distinct().size > 1) unlinked++
        }
        @Suppress("UNCHECKED_CAST")
        val conv = pm.query(
            QuerySpecification.withStatement("MATCH (t:Thread) WHERE t.account = \$a AND t.conversation IS NOT NULL RETURN {a: t.id, b: t.conversation}")
                .bind(mapOf("a" to account)).transform(Map::class.java),
        ).map { (it["a"] as String) to (it["b"] as String) }
        return ThreadingComparison(threads = byThread.size, joined = joined(conv, byThread.keys), unlinked = unlinked)
    }

    private fun pairs(cypher: String, ids: List<String>): List<Pair<String, String>> = pairs(cypher, mapOf("ids" to ids))

    @Suppress("UNCHECKED_CAST")
    private fun pairs(cypher: String, params: Map<String, Any?>): List<Pair<String, String>> =
        pm.query(QuerySpecification.withStatement(cypher).bind(params).transform(Map::class.java))
            .map { (it["a"] as String) to (it["b"] as String) }

    /**
     * The Message-IDs [messages] (node ids) are or point at, read before they are deleted, for
     * [dropUnheldMessageIds] after: shared with other accounts and messages, so removed only where none is left.
     */
    private fun messageIdsOf(messages: List<String>): Set<String> {
        val linked = HashSet<String>()
        for (batch in messages.chunked(500)) {
            linked += ids("UNWIND \$ids AS id MATCH (:Message {id: id})-[:IS]->(i:MessageId) RETURN i.id", batch)
            for (rel in listOf("REPLIES_TO", "REFERS_TO")) linked += ids("UNWIND \$ids AS id MATCH (:Message {id: id})-[:IS]->(:MessageId)-[:$rel]->(p:MessageId) RETURN p.id", batch)
        }
        return linked
    }

    /** Of [linked] ([messageIdsOf] messages since deleted), drops what no message left still holds. Call in a transaction. */
    private fun dropUnheldMessageIds(linked: Set<String>) {
        // A Message-ID's own links come from the headers of a message that IS it, so one no message is any more keeps
        // none (they come back if such a message arrives). Then one goes when nothing points at it either: a
        // placeholder never points anywhere, so one pass leaves no chain or cycle behind.
        val unheld = ArrayList<String>()
        for (batch in linked.chunked(500)) {
            val held = HashSet(ids("UNWIND \$ids AS id MATCH (:Message)-[:IS]->(i:MessageId {id: id}) RETURN i.id", batch))
            unheld += batch.filter { it !in held }
        }
        for (batch in unheld.chunked(500)) exec(
            "UNWIND \$ids AS id MATCH (:MessageId {id: id})-[e]->(:MessageId) WHERE type(e) IN ['REPLIES_TO', 'REFERS_TO'] DELETE e",
            mapOf("ids" to batch),
        )
        for (batch in unheld.chunked(500)) {
            val pointedAt = HashSet<String>()
            for (rel in listOf("REPLIES_TO", "REFERS_TO")) pointedAt += ids("UNWIND \$ids AS id MATCH (:MessageId)-[:$rel]->(p:MessageId {id: id}) RETURN p.id", batch)
            val gone = batch.filter { it !in pointedAt }
            if (gone.isNotEmpty()) exec("UNWIND \$ids AS id MATCH (i:MessageId {id: id}) DETACH DELETE i", mapOf("ids" to gone))
        }
    }

    /** SQLite's plan for [cypher] as Drivine compiles it, one line per step: for tests that a lookup goes by an index, not a scan of every node of its label. */
    internal fun planOf(cypher: String, params: Map<String, Any?>): List<String> =
        pm.plan(QuerySpecification.withStatement(cypher.trimIndent()).bind(params)).lines

    private fun ids(cypher: String, batch: List<String>): List<String> =
        pm.query(QuerySpecification.withStatement(cypher).bind(mapOf("ids" to batch)).transform(String::class.java))

    /** A read as given, its rows as maps: for tests and benches that look at the store as Mail doesn't (ScaleBench). */
    internal fun rowsForTest(cypher: String, params: Map<String, Any?> = emptyMap()): List<Map<*, *>> =
        pm.query(QuerySpecification.withStatement(cypher).bind(params).transform(Map::class.java))

    /** Runs a change as given, for tests that need the store in a state Mail never writes (a damaged node). */
    internal fun execForTest(cypher: String, params: Map<String, Any?> = emptyMap()) = transaction { exec(cypher, params) }

    /** Forgets every conversation, for tests of [joinStoredConversations]. */
    internal fun clearConversationsForTest() = transaction { exec("MATCH (t:Thread) WHERE t.conversation IS NOT NULL SET t.conversation = null, t.inConversation = null", emptyMap()) }

    /** Every Message-ID node held, for tests: none should outlive the accounts whose messages named it. */
    internal fun messageIdNodes(): List<String> =
        pm.query(QuerySpecification.withStatement("MATCH (i:MessageId) RETURN i.id ORDER BY i.id").transform(String::class.java))

    /** Every stored copy of the message whose Message-ID is [messageId] (node ids, one per account that holds it). */
    fun copiesOf(messageId: String): List<String> = pm.query(
        QuerySpecification.withStatement("MATCH (m:Message)-[:IS]->(:MessageId {id: \$id}) RETURN m.id ORDER BY m.id")
            .bind(mapOf("id" to messageId)).transform(String::class.java),
    )

    /** The Message-ID that [messageId] answers, from the graph (REPLIES_TO), or null. */
    fun answers(messageId: String): String? = pm.query(
        QuerySpecification.withStatement("MATCH (:MessageId {id: \$id})-[:REPLIES_TO]->(p:MessageId) RETURN p.id")
            .bind(mapOf("id" to messageId)).transform(String::class.java),
    ).firstOrNull()

    /**
     * The message each of [drafts] is a reply to, by the draft's id: the one its In-Reply-To names
     * ([MessageNode.answersId]), as the draft's own account holds it. None when that account doesn't, or it isn't known
     * to be one message. Of two copies (IMAP: mail to oneself is in Sent and the Inbox), one not in the Trash or Spam, then
     * one in the draft's thread.
     */
    fun answeredBy(drafts: Collection<MessageNode>): Map<String, MessageNode> {
        val named = drafts.mapNotNull { it.answersId?.ifEmpty { null } }.distinct()
        if (named.isEmpty()) return emptyMap()
        val held = pm.query(
            QuerySpecification.withStatement(BY_MESSAGE_ID)
                .bind(mapOf("ids" to named)).transform(MessageNode::class.java),
        ).filter { Gmail.DRAFT !in it.labelIds.orEmpty() }.groupBy { it.account to it.messageId }
        return drafts.mapNotNull { d ->
            held[d.account to d.answersId]?.minWithOrNull(compareBy({ Subjects.binned(it) }, { it.threadId != d.threadId }, { it.id }))?.let { d.id to it }
        }.toMap()
    }

    /** Fetched messages of [account] whose threading headers haven't been read ([THREADING_UNREAD]), in list order: by their flag ([Reads.threadingUnread]). */
    fun threadingUnread(account: String, limit: Int): List<MessageNode> =
        if (readsKept) pm.query(
            QuerySpecification.withStatement(THREADING_UNREAD_KEPT).bind(mapOf("a" to account, "limit" to limit)).transform(MessageNode::class.java),
        ) else threadingUnreadScanned(account, limit)

    /** [threadingUnread] from every message of the account: before the reads are kept, and for tests to compare with. */
    internal fun threadingUnreadScanned(account: String, limit: Int): List<MessageNode> = pm.query(
        QuerySpecification.withStatement(
            """
            MATCH (m:Message) WHERE m.account = ${'$'}account AND m.fetched = true AND $THREADING_UNREAD
            RETURN properties(m) ORDER BY m.listOrder LIMIT ${'$'}limit
            """.trimIndent(),
        ).bind(mapOf("account" to account, "limit" to limit)).transform(MessageNode::class.java),
    )

    /**
     * Stores threading headers read again for messages already held ([threadingUnread]), and links them. Sets only
     * those properties, on messages still held: [nodes] were read before Gmail was asked, and saving them whole would
     * undo a relabel meanwhile, or bring back a message deleted meanwhile.
     */
    fun saveThreading(nodes: List<MessageNode>) {
        if (nodes.isEmpty()) return
        transaction {
            setOnMessages(nodes.associate { it.id to mapOf("messageId" to it.messageId, "inReplyTo" to it.inReplyTo, "references" to it.references, "answersId" to it.answersId, "idsRead" to true, "subjectKey" to (it.subjectKey ?: Subjects.key(it.subject))) })
            // Linked only for messages still held: a deleted one's headers would leave a Message-ID no message is, with links.
            val held = nodes.chunked(500).flatMap { b -> ids("UNWIND \$ids AS id MATCH (m:Message {id: id}) RETURN m.id", b.map { it.id }) }.toHashSet()
            val read = nodes.filter { it.id in held }
            // Headers read now may put a message under a split ([place]).
            val linked = place(read)
            val left = if (linked === read) emptySet() else rehome(linked)
            linkThreading(linked)
            joinBySubject(linked)
            if (left.isNotEmpty()) refreshThreads(left + linked.map { it.threadId })
            // Their flags and their threads' reads, which their headers change ([Reads]).
            keepReadsOf(threadsOfMessages(read.map { it.id }))
        }
    }

    /** A message whose To and Cc names aren't stored ([MessageNode.toNames]): its ids, and the addresses it went to. */
    data class Unnamed(val id: String, val providerId: String, val to: List<String>, val cc: List<String>)

    /** The newest [limit] fetched messages of [account] stored before Mail kept what each calls those it went to. */
    fun unnamed(account: String, limit: Int): List<Unnamed> = pm.query(
        QuerySpecification.withStatement(UNNAMED).bind(mapOf("a" to account, "limit" to limit)).transform(Map::class.java),
    ).map { r ->
        fun list(k: String) = (r[k] as? Collection<*>).orEmpty().map { it.toString() }
        Unnamed(r["id"] as String, r["p"] as String, list("t"), list("c"))
    }

    /**
     * Stores what each of [named] calls those it went to: its To names, then its Cc names. Sets only those, on messages
     * still held as they were: one moved meanwhile has another provider id, and is asked for again under it; one
     * whose addresses were read again meanwhile ([saveAddresses]) has its names.
     */
    fun saveNames(named: List<Triple<Unnamed, List<String>, List<String>>>) {
        if (named.isEmpty()) return
        transaction {
            exec(
                "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) WHERE m.providerId = r.p AND m.toNames IS NULL SET m.toNames = r.t, m.ccNames = r.c",
                mapOf("rows" to named.map { (m, to, cc) -> mapOf("m" to m.id, "p" to m.providerId, "t" to to, "c" to cc) }),
            )
        }
    }

    // ---- senders read again (#551) --------------------------------------------------------------------------------

    /** The newest [limit] messages of [account], from [since] on, that passed DMARC by the reading of From before #546. */
    fun sendersToRead(account: String, since: Long, limit: Int): List<MessageNode> = pm.query(
        QuerySpecification.withStatement(SENDERS_TO_READ).bind(mapOf("a" to account, "since" to since, "limit" to limit)).transform(MessageNode::class.java),
    )

    /** The From of each message of [domains] (node ids) was read again: it passed for that domain, or for none. */
    fun saveSenders(domains: Map<String, String?>) = transaction {
        setOnMessages(domains.mapValues { (_, d) -> mapOf("dmarcDomain" to d, "senderRead" to d?.let { MessageNode.SENDER_STRICTLY }) })
        keepReadsOf(threadsOfMessages(domains.keys))
        // The rest look as they did.
        changed(Changes.Kind.CONTENT, threadsOfMessages(domains.filterValues { it != null }.keys))
    }

    // ---- addresses read again (#599) -----------------------------------------------------------------------------

    /**
     * Messages of [account], newest first, with an address, a name or a subject that looks misread, or no sender ([MessageNode.misread]):
     * those from [since] on, and any from or to someone the suggestions offer ([correspondents]) by such an address.
     */
    fun misread(account: String, since: Long): List<MessageNode> {
        val people = rows(CORRESPONDENT_ROWS, mapOf("a" to account)).map { it["e"] as String }.filter(Misread::looksSo)
        val theirs = people.chunked(500).flatMap { some ->
            ids("UNWIND \$ids AS id MATCH (p:Person {id: id})-[e]-(m:Message) WHERE type(e) IN ['SENT', 'TO', 'CC'] RETURN DISTINCT m.id", some)
        }
        // Their texts alone as plain rows, which is several times quicker than as nodes.
        val texts = if (timeSpansKept) TimeSpans.newestFirst(since, null, System.currentTimeMillis()).flatMap { rows(TEXTS_IN_SPANS, mapOf("a" to account, "since" to since, "spans" to it)) }
        else rows(TEXTS_SINCE, mapOf("a" to account, "since" to since)).asSequence()
        fun looksSo(k: Any?, text: String?) = if (k in ADDRESSES_OF_TEXTS) Misread.looksSo(text) else Misread.textLooksSo(text)
        val recent = texts.filter { r -> r["f"] == null || r.any { (k, v) -> k != "id" && (if (v is Collection<*>) v.any { looksSo(k, it as String?) } else looksSo(k, v as String?)) } }.map { it["id"] as String }
        return (recent + theirs).distinct().chunked(500).flatMap { messages(it) }.filter { it.account == account && it.misread() }.sortedByDescending { it.at }.toList()
    }

    /**
     * The addresses, names and subject of each message of [read] (node ids) as its headers (by lowercased name) have them; all else of it stays. One they say nothing new of isn't stored, nor told of.
     * Its body has its sender and subject too, for search: [searched] is given each body they changed in, for the index. Should that fail, nothing is stored, and the message is read again.
     */
    fun saveAddresses(account: String, read: Map<String, Map<String, String>>, searched: (List<BodyNode>) -> Unit = {}) {
        val held = messages(read.keys).filter { it.account == account && it.fetched == true }
        val again = held.map { m ->
            val p = Mapping.parse(account, GmailMessage(m.providerId, "", m.labelIds.orEmpty(), null, m.at, null, null, read.getValue(m.id)))
            ParsedMessage(
                m.copy(
                    fromEmail = p.node.fromEmail, fromName = p.node.fromName, toEmails = p.node.toEmails, ccEmails = p.node.ccEmails,
                    toNames = p.node.toNames, ccNames = p.node.ccNames, replyToEmails = p.node.replyToEmails, subject = p.node.subject, subjectKey = p.node.subjectKey,
                ),
                p.from, p.to, p.cc,
            )
        }
        val before = held.toHashSet()
        val changed = again.filter { it.node !in before }
        // What there is none of now is taken off first, as [saveFetched] leaves what was there for a null.
        val none = changed.associate { (m) ->
            m.id to mapOf("fromEmail" to m.fromEmail, "fromName" to m.fromName, "replyToEmails" to m.replyToEmails, "subject" to m.subject, "subjectKey" to m.subjectKey).filterValues { it == null }
        }.filterValues { it.isNotEmpty() }
        transaction {
            setOnMessages(none)
            saveFetched(account, changed)
            val now = changed.associate { it.node.id to it.node }
            val bodies = bodies(now.keys).values.mapNotNull { b -> b.copy(subject = now.getValue(b.id).subject, sender = now.getValue(b.id).sender()).takeIf { it != b } }
            for (b in bodies) exec("MATCH (b:Body {id: \$id}) SET b.subject = \$subject, b.sender = \$sender", mapOf("id" to b.id, "subject" to b.subject, "sender" to b.sender))
            if (bodies.isNotEmpty()) searched(bodies)
        }
    }

    // ---- splitting a conversation ------------------------------------------------------------------------------

    /** What [splitOff] did: the split made and the threads it changed, or why it made none, in words. */
    sealed interface SplitResult {
        data class Done(val split: String, val threads: Set<String>) : SplitResult
        data class Refused(val why: String) : SplitResult
    }

    /**
     * Move to a new conversation: message [id] (a node id) and the messages of its account that answer it by their
     * headers, however deep, leave their conversation for one of their own, and stay there ([SplitNode], [Splits]).
     * A message joined only by its subject goes on its own. Refused for a conversation's first message in its
     * account (moving it would leave nothing behind, or be the same as moving the rest) and for the only one.
     * Every thread the conversation had is worked out again, and those changed are published.
     */
    fun splitOff(id: String, at: Long = System.currentTimeMillis()): SplitResult = transaction {
        val m = messages(listOf(id)).firstOrNull { it.fetched == true } ?: return@transaction SplitResult.Refused("That message is gone.")
        val members = conversationThreads(m.threadId)
        val mine = messagesOf(members).filter { it.account == m.account }
        if (mine.distinctBy { it.messageId ?: it.id }.size < 2) return@transaction SplitResult.Refused("It is the only message in its conversation.")
        if (startsOf(mine).any { it.id == m.id }) {
            return@transaction SplitResult.Refused("The conversation starts with this message. Move a later message to a new conversation instead.")
        }
        saveSplit(SplitNode(id = m.id, account = m.account, messageId = m.messageId, at = at))
        SplitResult.Done(m.id, regroup(members))
    }

    /**
     * The messages that start a conversation in one account, of [mine] (its messages there), which [splitOff] won't
     * move: the first by the reply graph, one that answers none of the others, the oldest of those (undated last); and
     * its copies (one Message-ID, as IMAP keeps one in each folder).
     */
    private fun startsOf(mine: List<MessageNode>): List<MessageNode> {
        if (mine.isEmpty()) return mine
        val held = mine.mapNotNullTo(HashSet()) { it.messageId }
        val first = mine.filter { r -> ancestorsOf(r).none { it in held } }.ifEmpty { mine }
            .minWith(compareBy({ it.at == null }, { it.at ?: 0L }, { it.id }))
        return mine.filter { it.id == first.id || (it.messageId != null && it.messageId == first.messageId) }
    }

    /**
     * Node ids of the messages that start the conversations of [threads] in their accounts ([startsOf]): those
     * [splitOff] refuses to move, for the app to offer Move to a new conversation only where it can be done.
     */
    fun conversationStarts(threads: Collection<ThreadNode>): Set<String> {
        if (threads.isEmpty()) return emptySet()
        val convs = threads.map { it.conversationOf }.distinct()
        // Each thread of each conversation, to its conversation: the threads given, and their conversations' others.
        val conversationOf = HashMap<String, String>()
        for (t in threads) conversationOf[t.id] = t.conversationOf
        for (batch in convs.chunked(500)) for ((c, t) in pairs(MEMBERS_BY_CONVERSATION, batch) + pairs(MEMBERS_BY_ID, batch)) conversationOf[t] = c
        return messagesOf(conversationOf.keys).groupBy { conversationOf.getValue(it.threadId) to it.account }.values
            .flatMap(::startsOf).mapTo(HashSet()) { it.id }
    }

    /**
     * Undo of [splitOff]: the split [id] is forgotten and its messages go back where threading puts them, joining
     * the conversation they left. Gives the threads changed, or null when there is no such split (undone already).
     */
    fun rejoin(id: String): Set<String>? = transaction { forget(id) }

    /**
     * The splits of an IMAP account whose message left the store ([deleteMessages]), at the end of a whole round of its
     * sync. A message another app moved, or one in a folder read again (UIDVALIDITY), is in the store again by then
     * under a new id, known by its Message-ID: the split names that one from now on. One whose message is nowhere is
     * forgotten as [rejoin] would, but only once a second round finds it so: moved to a folder that round had read
     * already, it is stored by the next.
     */
    fun settleSplits(account: String): Unit = transaction {
        for (s in splitsOf(listOf(account))) {
            // Deleting a message takes its relationship to the split too, so one still there never left.
            if (count("MATCH (s:Split {id: ${'$'}id})-[:${Rel.SPLITS}]->(m:Message) RETURN count(m)", mapOf("id" to s.id)) > 0) continue
            val copy = s.messageId?.let { copiesOf(it) }.orEmpty().firstOrNull { Ids.accountOf(it) == account }
            when {
                // Back under the id it had: its \Deleted flag taken off again, or its folder renamed.
                messages(listOf(s.id)).isNotEmpty() -> saveSplit(s.copy(missing = null))
                copy != null -> forget(s.id, copy)
                s.missing == true -> forget(s.id)
                else -> gom.saveAll(listOf(s.copy(missing = true)))
            }
        }
    }

    /**
     * [rejoin]'s work, also for a split whose message is deleted ([deleteMessages]). Given [now], the id its message has
     * now ([settleSplits]), the split goes on under that id instead. Call in a transaction.
     */
    private fun forget(id: String, now: String? = null): Set<String>? {
        if (count("MATCH (s:Split {id: ${'$'}id}) RETURN count(s)", mapOf("id" to id)) == 0L) return null
        val parts = pm.query(
            QuerySpecification.withStatement("MATCH (t:Thread {split: ${'$'}id}) RETURN t.id").bind(mapOf("id" to id)).transform(String::class.java),
        )
        val members = parts.flatMap { conversationThreads(it) }.toSet() + parts
        val was = splitsOf(listOf(Ids.accountOf(id)!!)).first { it.id == id }
        exec("MATCH (s:Split {id: ${'$'}id}) DETACH DELETE s", mapOf("id" to id))
        if (now != null) saveSplit(was.copy(id = now, missing = null))
        return regroup(members)
    }

    private fun saveSplit(s: SplitNode) {
        gom.saveAll(listOf(s), nullPolicy = NullPolicy.CLEAR)
        exec("MATCH (s:Split {id: ${'$'}id}) MATCH (m:Message {id: ${'$'}id}) MERGE (s)-[:${Rel.SPLITS}]->(m)", mapOf("id" to s.id))
    }

    /** The splits of [accounts]: few, as each is a person's choice. */
    fun splitsOf(accounts: Collection<String>): List<SplitNode> = accounts.flatMap { a ->
        pm.query(QuerySpecification.withStatement("MATCH (s:Split {account: ${'$'}a}) RETURN properties(s)").bind(mapOf("a" to a)).transform(SplitNode::class.java))
    }

    /**
     * Each of [threadIds] with every thread here that holds some of the same provider's thread: itself, and the parts
     * split off it ([Splits]).
     */
    fun withParts(threadIds: Set<String>): Map<String, Set<String>> {
        val parts = threadIds.toList().chunked(500).flatMap { batch ->
            pairs(
                "UNWIND ${'$'}ids AS p MATCH (t:Thread {providerId: p}) RETURN {a: t.account, b: t.id}",
                batch.map(Splits::providerThread).distinct(),
            )
        }.groupBy({ (_, id) -> Splits.base(id) }, { it.second })
        return threadIds.associateWith { parts[Splits.base(it)].orEmpty().toSet() + it }
    }

    /** Whether [thread]'s provider thread is held in more than one thread here (split: [Splits]): it is then changed a message at a time. */
    fun sharesProviderThread(thread: ThreadNode): Boolean =
        count("MATCH (t:Thread {providerId: ${'$'}p}) WHERE t.account = ${'$'}a RETURN count(t)", mapOf("p" to thread.providerId, "a" to thread.account)) > 1

    /** Every thread of the conversation [threadId] is in, itself included. */
    internal fun conversationThreads(threadId: String): Set<String> {
        val c = thread(threadId)?.conversationOf ?: return setOf(threadId)
        return (pairs(MEMBERS_BY_CONVERSATION, listOf(c)) + pairs(MEMBERS_BY_ID, listOf(c))).map { it.second }.toSet() + threadId
    }

    /** The thread a stored message is in, by its node id, for those held. */
    private fun storedThreads(ids: Collection<String>): Map<String, String> =
        ids.toList().chunked(500).flatMap { pairs("UNWIND ${'$'}ids AS id MATCH (m:Message {id: id}) RETURN {a: m.id, b: m.threadId}", it) }.toMap()

    /** A thread node as listing and fetching make it: its summary is worked out later ([refresh]). */
    private fun threadNode(id: String) = ThreadNode(
        id = id, account = Ids.accountOf(id) ?: id.substringBefore(":t:"), providerId = Splits.providerThread(id), split = Splits.sideOf(id),
    )

    private fun ancestorsOf(m: MessageNode): List<String> =
        (listOfNotNull(m.inReplyTo) + m.references.orEmpty().asReversed()).distinct().filter { it != m.messageId }

    /**
     * [nodes] (fetched messages), each with the thread it belongs in under its account's splits ([Splits]): the part
     * of its provider thread for a split of it (by node id, or a copy of it by Message-ID, as IMAP keeps one in each
     * folder), else the side of the nearest message it answers or refers to that its account holds, or that a split
     * names (an IMAP one may be away: [settleSplits]), so a reply follows what it answers; else its provider's
     * thread. [nodes] itself when their accounts have no split. Call in a transaction, before they are saved.
     */
    private fun place(nodes: List<MessageNode>): List<MessageNode> {
        // Junk of a conversation, in the Trash now, is still no part of it (#856): known only by where it is held.
        val trashed = storedThreads(nodes.filter { Gmail.TRASH in it.labelIds.orEmpty() }.map { it.id }).filterValues(Splits::isJunk)
        val placed = placeBySplits(nodes)
        return if (trashed.isEmpty()) placed else placed.map { if (it.id in trashed) it.copy(threadId = Splits.binned(it.threadId)) else it }
    }

    /** [place], but for what was junk. */
    @Suppress("UNCHECKED_CAST")
    private fun placeBySplits(nodes: List<MessageNode>): List<MessageNode> {
        if (nodes.isEmpty()) return nodes
        val splits = splitsOf(nodes.map { it.account }.distinct())
        // With none, every message is in its provider's thread: those of a split just undone go back there.
        if (splits.isEmpty()) return if (nodes.none { Splits.isPart(it.threadId) }) nodes else nodes.map { it.copy(threadId = Splits.base(it.threadId)) }
        val ids = splits.mapTo(HashSet()) { it.id }
        val byMessageId = splits.filter { it.messageId != null }.associate { (it.account to it.messageId!!) to it.id }
        val named = nodes.flatMap(::ancestorsOf).distinct()
        val held = HashMap<Pair<String, String>, String>()  // (account, Message-ID) -> the thread its copy is in
        for (batch in named.chunked(500)) for (r in pm.query(
            QuerySpecification.withStatement("UNWIND ${'$'}ids AS id MATCH (m:Message {messageId: id}) WHERE m.fetched = true RETURN {a: m.account, i: id, t: m.threadId}")
                .bind(mapOf("ids" to batch)).transform(Map::class.java),
        )) {
            // One in a junk part says nothing of its side: the next before it does, or the split naming it.
            val t = r["t"] as String
            if (!Splits.isJunk(t)) held[(r["a"] as String) to (r["i"] as String)] = t
        }
        val out = HashMap<String, MessageNode>()
        // Oldest first, so a reply in the same batch usually finds what it answers placed already; again until nothing
        // moves, so one dated before what it answers (a skewed clock) follows the reply graph, not the dates. Each
        // pass settles at least one more link of a chain, so it ends within as many passes as the batch has messages.
        val order = nodes.sortedWith(compareBy({ it.at ?: Long.MAX_VALUE }, { it.id }))
        var passes = 0
        do {
            var moved = false
            for (n in order) {
                val side = when {
                    n.id in ids -> n.id
                    n.messageId != null && (n.account to n.messageId) in byMessageId -> byMessageId.getValue(n.account to n.messageId)
                    else -> ancestorsOf(n).map { n.account to it }.firstOrNull { it in held || it in byMessageId }
                        ?.let { a -> if (a in held) Splits.sideOf(held.getValue(a)) else byMessageId.getValue(a) }
                }
                val placed = n.copy(threadId = side?.let { Splits.part(n.threadId, it) } ?: Splits.base(n.threadId))
                if (out.put(n.id, placed)?.threadId != placed.threadId) moved = true
                placed.messageId?.let { held[n.account to it] = placed.threadId }
            }
        } while (moved && ++passes < order.size)
        return nodes.map { out.getValue(it.id) }
    }

    /**
     * Stored messages of [placed] whose thread [place] changed are moved there, with their bodies and files; the
     * threads they go to are made. Gives the threads they left, for [refresh]. Call in a transaction.
     */
    private fun rehome(placed: List<MessageNode>): Set<String> {
        val stored = storedThreads(placed.map { it.id })
        val moved = placed.filter { stored[it.id] != null && stored[it.id] != it.threadId }
        if (moved.isEmpty()) return emptySet()
        for (batch in moved.map { mapOf("m" to it.id, "t" to it.threadId) }.chunked(500)) {
            val rows = mapOf("rows" to batch)
            exec("UNWIND ${'$'}rows AS r MATCH (m:Message {id: r.m})-[e:IN_THREAD]->() DELETE e", rows)
            exec("UNWIND ${'$'}rows AS r MATCH (m:Message {id: r.m}) SET m.threadId = r.t", rows)
            exec("UNWIND ${'$'}rows AS r MATCH (b:Body {id: r.m}) SET b.threadId = r.t", rows)
            exec("UNWIND ${'$'}rows AS r MATCH (f:Attachment {messageId: r.m}) SET f.threadId = r.t", rows)
        }
        val threads = moved.map { it.threadId }.distinct()
        gom.saveAll(threads.map(::threadNode))
        exec(
            "UNWIND ${'$'}ids AS tid MATCH (t:Thread {id: tid}) MATCH (a:Account {id: t.account}) MERGE (a)-[:OWNS]->(t)",
            mapOf("ids" to threads),
        )
        exec(
            "UNWIND ${'$'}rows AS r MATCH (m:Message {id: r.m}) MATCH (t:Thread {id: r.t}) MERGE (m)-[:IN_THREAD]->(t)",
            mapOf("rows" to moved.map { mapOf("m" to it.id, "t" to it.threadId) }),
        )
        return moved.mapTo(HashSet()) { stored.getValue(it.id) }
    }

    /**
     * Works out again the threads and conversations of every message in [threads], after a split is made or undone:
     * each message placed ([place]), the threads' conversations forgotten and joined again from headers and subjects,
     * their summaries made again (a thread left empty goes). Gives every thread touched, published. Call in a transaction.
     */
    private fun regroup(threads: Set<String>): Set<String> {
        val placed = place(messagesOf(threads))
        val left = rehome(placed)
        val all = threads + left + placed.map { it.threadId }
        // Only [threads] forget their conversation: each of their messages is joined again below. A thread they move
        // to from outside (the rest, on Undo) keeps its own, which links of messages not placed here may hold.
        for (batch in threads.chunked(500)) exec("UNWIND ${'$'}ids AS id MATCH (t:Thread {id: id}) SET t.conversation = null, t.inConversation = null", mapOf("ids" to batch))
        joinConversations(placed.filter { it.messageId != null })
        joinBySubject(placed)
        return refresh(all).also { changed(Changes.Kind.MAIL, it) }
    }

    /** How many fetched messages of [account] still wait for their threading headers: by their flag ([Reads.threadingUnread]). */
    fun threadingUnreadCount(account: String): Long =
        if (readsKept) count(THREADING_UNREAD_COUNT, mapOf("a" to account)) else threadingUnreadCountScanned(account)

    /** [threadingUnreadCount] from every message of the account: before the reads are kept, and for tests to compare with. */
    internal fun threadingUnreadCountScanned(account: String): Long = pm.query(
        QuerySpecification.withStatement("MATCH (m:Message) WHERE m.account = \$account AND m.fetched = true AND $THREADING_UNREAD RETURN count(m)")
            .bind(mapOf("account" to account)).transform(Long::class.java),
    ).firstOrNull() ?: 0L

    // ---- fetched messages -----------------------------------------------------------------------------------------

    /**
     * Fetched messages: the nodes, the people, and their SENT, TO, CC and LABELLED relationships (those a message had
     * before are replaced), and the summaries of their threads, in one transaction.
     */
    fun saveFetched(account: String, fetched: List<ParsedMessage>) {
        if (fetched.isEmpty()) return
        transaction {
            // Mail's own copies of its drafts in the account's Drafts (#43) aren't the server's drafts: not stored, so
            // a draft isn't listed twice.
            val copies = draftCopies(account)
            val kept = if (copies.isEmpty) fetched else fetched.filterNot { copies.holds(it.node) }
            if (kept.isNotEmpty()) saveFetchedIn(account, kept)
        }
    }

    private fun saveFetchedIn(account: String, fetched: List<ParsedMessage>) {
        // Each in the thread it belongs in: a part of its provider thread under a split ([place]).
        val nodes = fetched.map { it.node }
        val placed = place(nodes)
        val messages = if (placed === nodes) fetched else placed.associateBy { it.id }.let { byId -> fetched.map { it.copy(node = byId.getValue(it.node.id)) } }
        // A held message the provider now puts in another thread (Microsoft's conversation of a draft whose subject
        // changed) leaves its old one, worked out again below with its reads ([Reads]).
        val left = rehome(placed)
        val people = LinkedHashMap<String, PersonNode>()
        for (a in messages.flatMap { it.people }) {
            // The display name last seen wins; one with a name beats one without.
            val prev = people[a.email]
            if (prev == null || a.name != null) people[a.email] = PersonNode(id = a.email, email = a.email, name = a.name ?: prev?.name)
        }
        val labelIds = messages.flatMap { it.node.labelIds.orEmpty() }.toSet()
        run {
            gom.saveAll(people.values.toList())
            gom.saveAll(labelIds.map { LabelNode(id = labelId(account, it), account = account, providerId = it) })
            gom.saveAll(messages.map { it.node })
            gom.saveAll(messages.map { it.node.threadId }.distinct().map(::threadNode))
            linkThreading(messages.map { it.node })
            joinBySubject(messages.map { it.node })
            val ids = messages.map { it.node.id }
            // Their labels set too, as setLabels does: for watchingLabels.
            for (watch in labelWatches) watch += ids
            exec(
                """
                UNWIND ${'$'}ids AS id
                MATCH (m:Message {id: id})-[e]-()
                WHERE type(e) IN ['SENT', 'TO', 'CC', 'LABELLED']
                DELETE e
                """,
                mapOf("ids" to ids),
            )
            exec(
                """
                UNWIND ${'$'}rows AS r
                MATCH (m:Message {id: r.m})
                MATCH (t:Thread {id: r.t})
                MERGE (m)-[:IN_THREAD]->(t)
                """,
                mapOf("rows" to messages.map { mapOf("m" to it.node.id, "t" to it.node.threadId) }),
            )
            exec(
                """
                MATCH (a:Account {id: ${'$'}account})
                UNWIND ${'$'}threads AS tid
                MATCH (t:Thread {id: tid})
                MERGE (a)-[:OWNS]->(t)
                """,
                mapOf("account" to account, "threads" to messages.map { it.node.threadId }.distinct()),
            )
            val sent = messages.mapNotNull { m -> m.from?.let { mapOf("m" to m.node.id, "p" to it.email) } }
            if (sent.isNotEmpty()) exec(
                "UNWIND \$rows AS r MATCH (p:Person {id: r.p}) MATCH (m:Message {id: r.m}) CREATE (p)-[:SENT]->(m)",
                mapOf("rows" to sent),
            )
            for ((type, rows) in listOf(
                Rel.TO to messages.flatMap { m -> m.to.map { mapOf("m" to m.node.id, "p" to it.email) } },
                Rel.CC to messages.flatMap { m -> m.cc.map { mapOf("m" to m.node.id, "p" to it.email) } },
            )) {
                if (rows.isNotEmpty()) exec(
                    "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) MATCH (p:Person {id: r.p}) CREATE (m)-[:$type]->(p)",
                    mapOf("rows" to rows),
                )
            }
            relateLabels(account, messages.associate { it.node.id to it.node.labelIds.orEmpty() })
            refreshThreads(messages.map { it.node.threadId }.toSet() + left)
        }
    }

    private fun relateLabels(account: String, labels: Map<String, List<String>>) {
        val rows = labels.flatMap { (m, ls) -> ls.map { mapOf("m" to m, "l" to labelId(account, it)) } }
        if (rows.isNotEmpty()) exec(
            "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) MATCH (l:Label {id: r.l}) CREATE (m)-[:LABELLED]->(l)",
            mapOf("rows" to rows),
        )
    }

    /** The label ids each of [ids] (message node ids) holds; a message the store hasn't fetched is left out. */
    fun labelsOf(ids: Collection<String>): Map<String, Set<String>> {
        if (ids.isEmpty()) return emptyMap()
        return pm.query(
            QuerySpecification.withStatement(
                "UNWIND \$ids AS id MATCH (m:Message {id: id}) WHERE m.fetched = true RETURN properties(m)",
            ).bind(mapOf("ids" to ids.toList())).transform(MessageNode::class.java),
        ).associate { it.id to it.labelIds.orEmpty().toSet() }
    }

    /**
     * Sets the labels of stored messages (node id to label ids), and works out their threads again. One no longer stored
     * (its account signed out of while the provider was asked, say) is left out: nothing of it is made again.
     */
    fun setLabels(account: String, given: Map<String, Set<String>>) {
        if (given.isEmpty()) return
        transaction {
            val stored = given.keys.chunked(500).flatMap { ids("UNWIND \$ids AS id MATCH (m:Message {id: id}) RETURN m.id", it) }.toSet()
            val labels = given.filterKeys { it in stored }
            if (labels.isEmpty()) return@transaction
            gom.saveAll(labels.values.flatten().toSet().map { LabelNode(id = labelId(account, it), account = account, providerId = it) })
            exec(
                "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) SET m.labelIds = r.labels",
                mapOf("rows" to labels.map { (m, ls) -> mapOf("m" to m, "labels" to ls.sorted()) }),
            )
            exec(
                "UNWIND \$ids AS id MATCH (m:Message {id: id})-[e:LABELLED]->() DELETE e",
                mapOf("ids" to labels.keys.toList()),
            )
            relateLabels(account, labels.mapValues { it.value.toList() })
            refreshThreads(threadsOfMessages(labels.keys))
            for (watch in labelWatches) watch += labels.keys
        }
    }

    /** Changed and read under the store's lock only. */
    private val labelWatches = mutableListOf<MutableSet<String>>()

    /**
     * Runs [block] with the messages whose labels [setLabels] or [saveFetched] has set since it began, kept up as it runs: for writing
     * what a server said a while ago, but not over something newer. To be read inside [alone].
     */
    fun <T> watchingLabels(block: (Set<String>) -> T): T {
        val set = HashSet<String>()
        lock.withLock { labelWatches += set }
        try {
            return block(set)
        } finally {
            // By identity: two that hold the same are still two.
            lock.withLock { labelWatches.removeIf { it === set } }
        }
    }

    /**
     * Asks a server something with [ask] (never inside [alone]), then gives its answer to [write] inside [alone], with
     * the messages whose labels another write (a sync's, or a change made here) set while it was asked: what the server said then isn't to be
     * written over those, which may be newer. Gives [ask]'s answer; nothing is written when it throws. [beside]: given the
     * answer and the writing, which it does once what that would wait for with the store's lock held is over.
     */
    fun <T> askThenWrite(ask: () -> T, beside: (answer: T, writing: () -> Unit) -> Unit = { _, writing -> writing() }, write: (answer: T, changedMeanwhile: Set<String>) -> Unit): T =
        watchingLabels { changed -> ask().also { answer -> beside(answer) { alone { write(answer, changed) } } } }

    /**
     * Messages moved on their server (IMAP: to another folder, with a new UID there): each one's provider id and labels
     * set (node id to the two), its own id and its thread's kept, so the conversation stays where the app has it.
     */
    fun moveMessages(account: String, moved: Map<String, Pair<String, Set<String>>>) {
        if (moved.isEmpty()) return
        transaction {
            exec(
                "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) SET m.providerId = r.p",
                mapOf("rows" to moved.map { (m, v) -> mapOf("m" to m, "p" to v.first) }),
            )
            setLabels(account, moved.mapValues { it.value.second })
        }
    }

    /**
     * Deletes messages (node ids) with their bodies, files' records and relationships; a thread left with none goes
     * too, and so do Message-IDs no message left holds or points at ([dropUnheldMessageIds]). Gives the paths of their
     * kept files (bodies' HTML, fetched files), for [ContentFiles] to delete, as [removeAccount] does; the caller also
     * takes them out of the search index ([org.liberationdata.mail.search.SearchIndex.removeMessages]). What a reply
     * says of each is noted first ([noteDeparted]).
     */
    fun deleteMessages(ids: Collection<String>): List<String> {
        if (ids.isEmpty()) return emptyList()
        return transaction {
            val list = ids.toList()
            val threads = threadsOfMessages(ids)
            noteDeparted(list)
            val paths = delete(list)
            // A split whose message is gone goes too: the rest of its part goes back where threading puts it. Not an IMAP
            // account's yet: moved by another app, its message comes back under another id ([settleSplits]).
            val splits = list.chunked(500).flatMap { ids("UNWIND \$ids AS id MATCH (s:Split {id: id}) RETURN s.id", it) }.filter { Ids.providerOf(it) != "imap" }
            val regrouped = splits.flatMap { forget(it).orEmpty() }.toSet()
            refreshThreads(threads - regrouped)
            paths
        }
    }

    /**
     * Messages [list] with their bodies, files' records, relationships and Message-IDs nothing else holds, for
     * [deleteMessages] and [removeMessages]: the paths of their kept files. Their threads are left. Call in a transaction.
     */
    private fun delete(list: List<String>): List<String> {
        val linked = messageIdsOf(list)
        val paths = list.chunked(500).flatMap { batch ->
            pm.query(
                QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (b:Body {id: id}) WHERE b.htmlFile IS NOT NULL RETURN b.htmlFile")
                    .bind(mapOf("ids" to batch)).transform(String::class.java),
            ) + pm.query(
                QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (f:Attachment {messageId: id}) WHERE f.localPath IS NOT NULL RETURN f.localPath")
                    .bind(mapOf("ids" to batch)).transform(String::class.java),
            ) + pm.query(
                QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (f:Attachment {messageId: id}) WHERE f.thumbPath IS NOT NULL RETURN f.thumbPath")
                    .bind(mapOf("ids" to batch)).transform(String::class.java),
            )
        }
        for (batch in list.chunked(500)) {
            exec("UNWIND \$ids AS id MATCH (f:Attachment {messageId: id}) DETACH DELETE f", mapOf("ids" to batch))
            exec("UNWIND \$ids AS id MATCH (b:Body {id: id}) DETACH DELETE b", mapOf("ids" to batch))
            exec("UNWIND \$ids AS id MATCH (m:Message {id: id}) DETACH DELETE m", mapOf("ids" to batch))
        }
        dropUnheldMessageIds(linked)
        return paths
    }

    // A note on the reads here: on SQLite, Drivine finds `MATCH (n:L {key: x})` by the key's index, but up to drivine4j
    // 12.1 compiled `WHERE n.key IN $list` to a scan of every node of the label. So a lookup by many keys is an UNWIND. An OR of two
    // keys (`WHERE n.a = x OR n.b = y`) is a scan too: two lookups, one by each key's index, instead ([joinConversations]).

    private fun threadsOfMessages(ids: Collection<String>): Set<String> = pm.query(
        QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (m:Message {id: id}) RETURN m.threadId")
            .bind(mapOf("ids" to ids.toList())).transform(String::class.java),
    ).toSet()

    /** Works the summaries of [threadIds] out again from their fetched messages; a thread with none is deleted. */
    fun refreshThreads(threadIds: Set<String>, kind: Changes.Kind = Changes.Kind.MAIL) = transaction {
        refresh(threadIds)
        changed(kind, threadIds)
    }

    /**
     * Moves what is in Spam of [threadIds]' provider threads to their junk part ([Splits.junk]), where something else of
     * the thread it would be in isn't, and back from there where all of it is, or it is out of Spam (#856).
     * What goes from there to the Trash, or is in both, has a part of its own there ([Splits.binned]) until it leaves the
     * Trash, even with nothing else of the thread left: that alone says it was junk, should more of the thread come.
     * Gives [threadIds] with those it moved messages to and from. Call in a transaction.
     */
    private fun settleJunk(threadIds: Set<String>): Set<String> {
        // Those with a junk part too: what it was apart from may be what left.
        val junks = threadIds.flatMap { listOf(Splits.junk(it), Splits.binned(it)) }.distinct().chunked(500).flatMap { ids("UNWIND \$ids AS id MATCH (t:Thread {id: id}) RETURN t.id", it) }
        val concerned = (junks + threadIds.chunked(500).flatMap { ids(WITH_SPAM, it) }).toSet()
        if (concerned.isEmpty()) return threadIds
        val home = place(messagesOf(withParts(concerned).values.flatten().toSet()))
        fun MessageNode.isJunk() = Gmail.SPAM in labelIds.orEmpty() && Gmail.TRASH !in labelIds.orEmpty()
        val others = home.filterNot { it.isJunk() }.mapTo(HashSet()) { it.threadId }
        val good = home.filterNot { Gmail.SPAM in it.labelIds.orEmpty() }.mapTo(HashSet()) { it.threadId }
        val settled = home.map {
            when {
                it.isJunk() && it.threadId in others -> it.copy(threadId = Splits.junk(it.threadId))
                Gmail.SPAM in it.labelIds.orEmpty() && it.threadId in good -> it.copy(threadId = Splits.binned(it.threadId))
                else -> it
            }
        }
        val stored = storedThreads(settled.map { it.id })
        val moved = settled.filter { stored[it.id] != it.threadId }
        return threadIds + rehome(moved) + moved.map { it.threadId }
    }

    /**
     * Puts the junk in conversations that aren't in Junk apart ([settleJunk]), for a store from before that (#856). At each
     * start, as an older Mail doesn't know it: nor does it put back what left Spam from a junk part, which it takes for a
     * split's, and marks so as it works it out again. Gives how many conversations had some.
     */
    fun keepJunkApart(batch: Int = PASS): Int {
        val accounts = accounts().map { it.id }
        val mixed = (accounts.flatMap { ids(SPAM_AMONG_MAIL, listOf(labelId(it, Gmail.SPAM))) } + ids(JUNK_AS_SPLIT, accounts.flatMap(Splits::junkAsSplit))).distinct()
        mixed.chunked(batch).forEach { refreshThreads(it.toSet()) }
        return mixed.size
    }

    /** For tests: [message] in [thread] as a Mail from before [settleJunk] had it. */
    internal fun asBeforeJunkApart(message: String, thread: String) = transaction {
        val junk = rehome(messages(listOf(message)).map { it.copy(threadId = thread) })
        exec("UNWIND \$ids AS id MATCH (t:Thread {id: id}) DETACH DELETE t", mapOf("ids" to junk.toList()))
        relist(junk.associateWith { null })
    }

    /** Works [given] out again; gives those and any their junk moved to or from ([settleJunk]). */
    private fun refresh(given: Set<String>): Set<String> {
        if (given.isEmpty()) return given
        val threadIds = settleJunk(given)
        // Listed elsewhere now, whatever the caller tells of those given (or doesn't: [saveContent]).
        (threadIds - given).let { if (it.isNotEmpty()) changed(Changes.Kind.MAIL, it) }
        val byThread = messagesOf(threadIds).groupBy { it.threadId }
        val rules = quietRules()
        val empty = threadIds.filter { byThread[it].isNullOrEmpty() && !hasStubs(it) }
        // Saved with NullPolicy.CLEAR, so what isn't worked out from the messages is carried over.
        val conversations = byThread.keys.chunked(500).flatMap { batch ->
            pairs("UNWIND \$ids AS id MATCH (t:Thread {id: id}) WHERE t.conversation IS NOT NULL RETURN {a: t.id, b: t.conversation}", batch)
        }.toMap()
        val summaries = byThread.mapNotNull { (tid, ms) ->
            val s = summarise(ms.map { it.facts() }, rules) ?: return@mapNotNull null
            val first = ms.first()
            ThreadNode(
                id = tid,
                account = first.account,
                providerId = Splits.providerThread(tid),
                subject = s.subject,
                mailbox = s.mailbox,
                inSent = s.inSent,
                inDrafts = s.inDrafts,
                quiet = s.quiet,
                keptBy = s.keptBy,
                unread = s.unread,
                flagged = s.flagged,
                hasAttachments = s.hasAttachments,
                messageCount = s.messageCount.toLong(),
                lastAt = s.lastAt,
                latestMessageId = s.latest.id,
                latestFromEmail = s.latest.fromEmail,
                latestFromName = s.latest.fromName,
                latestToEmails = s.latest.toEmails,
                latestSnippet = s.latest.snippet,
                conversation = conversations[tid],
                split = Splits.sideOf(tid),
                inConversation = true.takeIf { conversations[tid] != null },
            )
        }
        if (summaries.isNotEmpty()) gom.saveAll(summaries, nullPolicy = NullPolicy.CLEAR)
        if (empty.isNotEmpty()) exec("UNWIND \$ids AS id MATCH (t:Thread {id: id}) DETACH DELETE t", mapOf("ids" to empty))
        relist(summaries.associateBy { it.id } + empty.associateWith { null })
        keepPeopleOf(threadIds)
        keepReadsOf(threadIds)
        return threadIds
    }

    /**
     * Sorts the Inbox by [quietRules] as they are now: a conversation in Quiet one keeps comes out, and one kept by a rule
     * that no longer does goes back. After a change to them, and at each start, as an older Mail doesn't know them and
     * a change may have been cut short. Gives how many it moved, each told on [changes]. Those who had a rule in [was], the
     * rules before a change, or have one now, and not both, have their mail counted again for Compose's suggestions
     * ([keepPeopleOf]); at a start, [checkPeople] finds any left wrong.
     */
    fun applyQuietRules(was: List<QuietRule> = quietRules(), batch: Int = PASS): Int {
        // A write under way may have sorted by the rules before, and isn't seen here until it is done: it is waited for.
        alone { }
        var moved = 0
        val (before, now) = sendersOf(was) to sendersKept()
        val counted = (before + now) - (before intersect now)
        for (a in accounts()) {
            countAgain(a.id, counted, batch)
            val held = rows(SORTED_BY_QUIET, mapOf("a" to a.id)).associate { it["id"] as String to (it["q"] as String? to it["k"] as String?) }
            val rules = quietRules()
            if (held.isEmpty() || (rules.isEmpty() && held.values.all { it.second == null })) continue
            val off = held.keys.sorted().chunked(batch).flatMap { some ->
                factsToSort(some).filter { (t, ms) -> summarise(ms, rules)?.let { it.quiet to it.keptBy } != held[t] }.keys
            }
            // Few of those looked at move: together, not some with each batch read.
            off.chunked(batch).forEach { refreshThreads(it.toSet()) }
            moved += off.size
        }
        return moved
    }

    /** What says whether [threadIds] are in Quiet, of their messages. */
    private fun factsToSort(threadIds: Collection<String>): Map<String, List<MessageFacts>> =
        rows(MESSAGES_TO_SORT, mapOf("ids" to threadIds.toList())).groupBy({ it["t"] as String }) { m ->
            MessageFacts(
                id = m["id"] as String, at = (m["at"] as Number?)?.toLong() ?: 0, labelIds = (m["l"] as List<*>?).orEmpty().mapTo(HashSet()) { it as String },
                subject = m["s"] as String?, fromEmail = m["e"] as String?, fromName = null, toEmails = emptyList(), snippet = null, hasAttachments = false,
            )
        }

    /** The conversations of [account] in its Inbox that a provider's category would put in Quiet, whether or not a rule keeps them out. */
    fun sortedByQuiet(account: String): List<String> = rows(SORTED_BY_QUIET, mapOf("a" to account)).map { it["id"] as String }

    /** The conversations of [account] a rule keeps in the Inbox though its category would put them in Quiet, each with the rule's id. */
    fun keptIn(account: String): Map<String, String> = rows(KEPT_BY_RULES, mapOf("a" to account)).associate { it["id"] as String to it["k"] as String }

    /** The message of each of [threadIds] that says whether it is in Quiet ([sortedBy]); none for one no longer in the Inbox. */
    fun filedBy(threadIds: Collection<String>): Map<String, MessageFacts> = threadIds.chunked(PASS).flatMap { some ->
        factsToSort(some).mapNotNull { (t, ms) -> sortedBy(ms)?.let { t to it } }
    }.toMap()

    /** Which conversation each of [threadIds] is shown in: its own, where it is joined to none. */
    fun conversationsOf(threadIds: Collection<String>): Map<String, String> =
        threadIds.associateWith { it } + threadIds.chunked(500).flatMap { pairs("UNWIND \$ids AS id MATCH (t:Thread {id: id}) WHERE t.conversation IS NOT NULL RETURN {a: t.id, b: t.conversation}", it) }

    /** Those of [threadIds] shown in the Inbox, not in Quiet. */
    fun inInbox(threadIds: Collection<String>): Set<String> = threadIds.chunked(500).flatMap { rows(IN_INBOX, mapOf("ids" to it)) }.mapTo(HashSet()) { it["id"] as String }

    // ---- who the mail is from and to (#360) -------------------------------------------------------------------------
    //
    // Compose's suggestions count who each account's mail is from and to (MailContacts). Read from the messages, that is
    // every message of every account and every To and Cc relationship of the sent ones: 9 s at 300,000 messages. So
    // each thread keeps what its mail adds (ThreadPeople), as its summary is saved, and each address of an account the
    // sum (Correspondent), changed by the difference in the same transaction. The first suggestion reads those.

    /** Makes [threadIds]' people what their messages say, and their correspondents' counts by the difference. Call in a transaction. */
    private fun keepPeopleOf(threadIds: Collection<String>) {
        if (threadIds.isEmpty() || peopleUnkeptForTest) return
        val ids = threadIds.toList()
        val old = peopleOf(ids)
        val messages = ids.chunked(500).flatMap { rows(MESSAGES_FOR_PEOPLE, mapOf("ids" to it)) }.map(::peopleMessage)
        val now = People.ofThreads(messages, sentTo(messages), sendersKept())
        val change = People.change(old, now)
        for (batch in change.gone.chunked(500)) exec("UNWIND \$ids AS id MATCH (p:ThreadPeople {id: id}) DETACH DELETE p", mapOf("ids" to batch))
        if (change.saved.isNotEmpty()) gom.saveAll(change.saved, nullPolicy = NullPolicy.CLEAR)
        if (change.deltas.isEmpty()) return
        val stored = change.deltas.keys.chunked(500).flatMap { batch ->
            pm.query(QuerySpecification.withStatement(CORRESPONDENTS_BY_ID).bind(mapOf("ids" to batch)).transform(CorrespondentNode::class.java))
        }.associateBy { it.id }
        val saved = ArrayList<CorrespondentNode>()
        val gone = ArrayList<String>()
        for ((id, v) in change.deltas) {
            val (email, delta) = v
            val account = id.substringBefore('|')
            val c = try {
                People.apply(stored[id], id, account, email, delta)
            } catch (_: People.Recount) {
                recount(account, email)
            }
            if (c == null) { if (id in stored) gone += id } else if (c != stored[id]) saved += c
        }
        if (saved.isNotEmpty()) gom.saveAll(saved, nullPolicy = NullPolicy.CLEAR)
        for (batch in gone.chunked(500)) exec("UNWIND \$ids AS id MATCH (c:Correspondent {id: id}) DETACH DELETE c", mapOf("ids" to batch))
    }

    /** The people kept of [threadIds], those that have any. */
    private fun peopleOf(threadIds: Collection<String>): List<ThreadPeopleNode> = threadIds.chunked(500).flatMap { batch ->
        pm.query(QuerySpecification.withStatement(PEOPLE_OF_THREADS).bind(mapOf("ids" to batch)).transform(ThreadPeopleNode::class.java))
    }

    private fun peopleMessage(r: Map<*, *>) = People.Message(
        id = r["id"] as String, thread = r["t"] as String, account = r["a"] as String, fromEmail = r["e"] as String?, fromName = r["n"] as String?,
        labels = (r["l"] as List<*>?).orEmpty().map { it as String }, at = (r["at"] as Number?)?.toLong(),
    )

    /** The To and Cc relationships of those of [messages] that were sent, by message: the addresses, once for each. */
    private fun sentTo(messages: List<People.Message>): Map<String, List<String>> =
        messages.filter { isSent(it.labels) }.map { it.id }.chunked(500).flatMap { rows(SENT_TO, mapOf("ids" to it)) }
            .groupBy({ it["m"] as String }, { it["e"] as String })

    /**
     * [account]'s correspondent [email] as the sum of its threads' people, found by the index on account and sender and by
     * the address's own relationships. Not from the mail itself: while [quietRules] change, some threads' people are still
     * by the rules before, and each will change the sum by its own difference ([countAgain]); and till [keepPeople] has
     * kept every thread's, not all have any. The threads it was counted from are added to [threads].
     */
    private fun recount(account: String, email: String, threads: MutableSet<String>? = null): CorrespondentNode? {
        val of = listOf(HEARD_OF, WRITTEN_OF).flatMapTo(LinkedHashSet()) { q -> rows(q, mapOf("a" to account, "e" to email)).map { it["t"] as String } }
        val kept = peopleOf(of)
        threads?.addAll(kept.map { it.id })
        return People.whole(People.idOf(account, email), account, email, kept.flatMap { People.decode(it.heard) }, kept.flatMap { People.decode(it.written) })
    }

    /** [keepPeopleOf] [ids] as they are stored, in a transaction of their own. */
    private fun keepPeopleStored(ids: List<String>) = transaction { keepPeopleOf(ids) }

    /**
     * Keeps every thread's people ([keepPeopleOf]), [batch] at a time, each batch in its own transaction: once, for a
     * store from before them (or from before the rules [People.KEPT] names), in the background at start. Until it has
     * finished, Compose's suggestions read every message, as before. Gives how many threads were looked at; ends between
     * batches once [stop] says so, the rest left for the next start (what is kept already is found unchanged then).
     * Once they are kept, it checks them instead ([checkPeople]), and gives how many threads it kept again.
     */
    fun keepPeople(batch: Int = PASS, stop: () -> Boolean = { false }): Int {
        if (peopleKept) return checkPeople(batch, stop)
        val ids = (passIds("MATCH (t:Thread) RETURN t.id") + passIds("MATCH (p:ThreadPeople) RETURN p.id")).distinct().sorted()
        val (n, all) = inBatches(ids, batch, stop, ::keepPeopleStored)
        if (all) {
            transaction { gom.save(PeopleKeptNode(People.KEPT)) }
            peopleKept = true
        }
        return n
    }

    /**
     * Once they are kept, at each start ([keepPeople]): each thread's people checked against its mail, an account at a
     * time. A Mail from before them, run on this store meanwhile, changes threads' mail and leaves their people as
     * they were; a thread whose mail says otherwise is kept again, in a transaction, from what it reads there, and told
     * on [changes] as mail changed (Compose's suggestions read again on it). Then each correspondent is checked against
     * the sum of its threads' people, and one that differs counted again, its threads told as changed too. Read outside the writer lock, so a write
     * meanwhile may look like a difference. This reads every message, as the suggestions did before, but in the
     * background and once a start. Gives how many threads were kept again.
     */
    private fun checkPeople(batch: Int, stop: () -> Boolean): Int {
        var n = 0
        for (a in accounts().map { it.id }) {
            if (stop()) return n
            val messages = rows(MESSAGES_OF_ACCOUNT, mapOf("a" to a)).map(::peopleMessage)
            val wanted = People.ofThreads(messages, sentTo(messages), sendersKept()).associateBy { it.id }
            fun heldOf() = rows(PEOPLE_OF_ACCOUNT, mapOf("a" to a)).associate { it["id"] as String to ThreadPeopleNode(it["id"] as String, a, it["h"] as String, it["w"] as String) }
            val held = heldOf()
            val off = (wanted.keys + held.keys).filterTo(HashSet()) { wanted[it] != held[it] }
            for (some in off.sorted().chunked(batch)) {
                transaction { keepPeopleStored(some); changed(Changes.Kind.MAIL, some) }
                n += some.size
            }
            if (stop()) return n
            // The sums, from the threads' people as they are now.
            val sums = HashMap<String, People.Delta>()
            for (p in (if (off.isEmpty()) held else heldOf()).values) {
                for (e in People.decode(p.heard)) sums.getOrPut(e.email) { People.Delta() }.heardNow += e
                for (e in People.decode(p.written)) sums.getOrPut(e.email) { People.Delta() }.writtenNow += e
            }
            val summed = sums.mapNotNull { (email, d) -> People.whole(People.idOf(a, email), a, email, d.heardNow, d.writtenNow) }.associateBy { it.id }
            val stored = pm.query(QuerySpecification.withStatement(CORRESPONDENTS).bind(mapOf("a" to a)).transform(CorrespondentNode::class.java)).associateBy { it.id }
            val wrong = (summed.keys + stored.keys).filter { summed[it] != stored[it] }
            if (wrong.isEmpty()) continue
            transaction {
                // Each counted again in the transaction, from its threads' people as they are there. Told as
                // those threads' mail changed: Compose's suggestions, read before the check, hold the count it put right.
                val now = wrong.chunked(500).flatMap { batch ->
                    pm.query(QuerySpecification.withStatement(CORRESPONDENTS_BY_ID).bind(mapOf("ids" to batch)).transform(CorrespondentNode::class.java))
                }.associateBy { it.id }
                val threads = HashSet<String>()
                for (id in wrong) {
                    val mine = HashSet<String>()
                    val c = recount(a, id.substringAfter('|'), mine)
                    if (c == null) now[id]?.let { exec("MATCH (c:Correspondent {id: \$id}) DETACH DELETE c", mapOf("id" to it.id)); threads += mine }
                    else if (c != now[id]) { gom.save(c, nullPolicy = NullPolicy.CLEAR); threads += mine }
                }
                if (threads.isNotEmpty()) changed(Changes.Kind.MAIL, threads)
            }
        }
        return n
    }

    /**
     * Who [account]'s mail is from and to, for Compose's suggestions: [heardFrom] and [writtenTo], read from the
     * correspondents kept (mail heard from that MailContacts leaves out isn't among them, and the labels aren't
     * given), or before they are, from every message. Each in the order of its address and name. Mail from an address a
     * rule keeps in the Inbox ([quietRules]) counts though it is filed for Quiet.
     */
    fun correspondents(account: String): Pair<List<Heard>, List<WrittenTo>> {
        if (!peopleKept) {
            val senders = sendersKept()
            return heardFrom(account).map { it.copy(labels = People.labelsHeard(it.email, it.labels, senders)) }.sortedWith(HEARD_ORDER) to writtenTo(account).sortedBy { it.email }
        }
        // Read as plain rows, which is several times quicker than as nodes.
        val kept = rows(CORRESPONDENT_ROWS, mapOf("a" to account))
        val heard = kept.flatMap { c -> People.decodeNamed(c["h"] as String).map { Heard(c["e"] as String, it.name, emptyList(), it.count.toInt(), it.last ?: 0) } }
        val to = kept.filter { (it["w"] as Number).toLong() > 0 }
        val names = to.map { it["e"] as String }.chunked(500).flatMap { rows(PERSON_NAMES, mapOf("ids" to it)) }.associate { it["e"] as String to it["n"] as String? }
        val written = to.map { WrittenTo(it["e"] as String, names[it["e"]], (it["w"] as Number).toInt(), (it["l"] as Number?)?.toLong() ?: 0) }
        return heard.sortedWith(HEARD_ORDER) to written.sortedBy { it.email }
    }

    /** The addresses a rule keeps in the Inbox ([quietRules]), not those of a domain: heard from though filed for Quiet. */
    fun sendersKept(): Set<String> = sendersOf(quietRules())

    private fun sendersOf(rules: List<QuietRule>): Set<String> = rules.map { it.from.lowercase() }.filterTo(HashSet()) { !it.startsWith("@") }

    /**
     * Counts [account]'s mail from [senders] that is filed for Quiet again, wherever it is kept, as [sendersKept] now says.
     * Told as [Changes.Kind.PEOPLE], not as mail: a sender may have thousands archived, which a window would then load.
     */
    private fun countAgain(account: String, senders: Set<String>, batch: Int) {
        val filed = senders.flatMap { rows(HEARD_OF, mapOf("a" to account, "e" to it)) }.map(::peopleMessage).filter { quietOf(it.labels.toSet()) != null }
        for (some in filed.map { it.thread }.distinct().sorted().chunked(batch)) transaction { keepPeopleOf(some); changed(Changes.Kind.PEOPLE, some) }
    }

    /** For tests: the store changed as a Mail from before kept people changes it, its threads' people left as they were. */
    @Volatile internal var peopleUnkeptForTest = false

    /** Whether the correspondents are kept ([keepPeople]): for tests. */
    internal val peopleAreKept get() = peopleKept

    // ---- the sync's own reads (#362) --------------------------------------------------------------------------------
    //
    // Each sync round and each start asked of an account's mail: what the content fetch takes next (fetched, no body,
    // newest first), how many messages wait for their threading headers, the domains its mail passed DMARC for, and how
    // its threads from headers differ from Gmail's. Each read every message of the account by the account index and
    // filtered or sorted the rows (Drivine's SQL on SQLite looked rows up by an index for an equality only, up to drivine4j 12.1): 0.3 to 1.4 s
    // each at 300,000 messages. So what they find is kept as the mail is stored ([Reads]): two flags on each message,
    // and each thread's part of the account's sums, changed by the difference, all in the transaction that changes the
    // mail. Each read is then an equality, and costs what it finds.

    /** For tests: the store changed as a Mail from before kept reads changes it, its reads left as they were. */
    @Volatile internal var readsUnkeptForTest = false

    /** Whether the reads are kept ([keepReads]): for tests. */
    internal val readsAreKept get() = readsKept

    private fun readsMessage(r: Map<*, *>) = Reads.Message(
        id = r["id"] as String, thread = r["t"] as String, account = r["a"] as String, fetched = r["f"] as Boolean?, bodyFetched = r["b"] as Boolean?,
        at = (r["at"] as Number?)?.toLong(), labels = (r["l"] as List<*>?)?.map { it as String }, idsRead = r["r"] as Boolean?,
        messageId = r["i"] as String?, inReplyTo = r["irt"] as String?, references = (r["refs"] as List<*>?)?.filterIsInstance<String>(),
        answersId = r["ans"] as String?, dmarcDomain = r["d"] as String?, unbodiedSpan = (r["us"] as Number?)?.toLong(), threadingUnread = r["tu"] as Boolean?,
    )

    private fun readsOfThreads(ids: List<String>): List<ThreadReadsNode> = ids.chunked(500).flatMap { batch ->
        pm.query(QuerySpecification.withStatement(THREAD_READS_BY_ID).bind(mapOf("ids" to batch)).transform(ThreadReadsNode::class.java))
    }

    /**
     * Makes the reads of [threadIds] and of all their messages what the mail says ([Reads]): each message's flags, each
     * thread's [ThreadReadsNode], and its account's sums by the difference. Call in a transaction, after the mail is written.
     */
    private fun keepReadsOf(threadIds: Collection<String>) {
        if (threadIds.isEmpty() || readsUnkeptForTest) return
        val ids = threadIds.distinct()
        val messages = ids.chunked(500).flatMap { rows(MESSAGES_FOR_READS, mapOf("ids" to it)) }.map(::readsMessage)
        keepFlags(messages)
        val old = readsOfThreads(ids).associateBy { it.id }
        val now = messages.groupBy { it.thread }.mapNotNull { (t, ms) -> Reads.of(t, ms.first().account, ms) }.associateBy { it.id }
        val gone = old.keys.filter { it !in now }
        for (batch in gone.chunked(500)) exec("UNWIND \$ids AS id MATCH (r:ThreadReads {id: id}) DETACH DELETE r", mapOf("ids" to batch))
        val saved = now.values.filter { old[it.id] != it }
        if (saved.isNotEmpty()) gom.saveAll(saved, nullPolicy = NullPolicy.CLEAR)
        for ((account, d) in Reads.deltas(old, now)) addToSums(account, d)
    }

    /** Sets the flags of those of [messages] (as stored) that the mail doesn't say, and notes the spans they wait in. Call in a transaction. */
    private fun keepFlags(messages: Collection<Reads.Message>) {
        val off = messages.filter { Reads.unbodiedSpan(it) != it.unbodiedSpan }
        // Each a statement of its own, and a flag taken away by a null written in it, as [messageSets] does and why (half a
        // minute for a round at 300,000 messages).
        val (spanned, unspanned) = off.partition { Reads.unbodiedSpan(it) != null }
        for (batch in spanned.chunked(500)) exec(
            "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) SET m.unbodiedSpan = r.s",
            mapOf("rows" to batch.map { mapOf("m" to it.id, "s" to Reads.unbodiedSpan(it)) }),
        )
        for (batch in unspanned.chunked(500)) exec("UNWIND \$ids AS id MATCH (m:Message {id: id}) SET m.unbodiedSpan = null", mapOf("ids" to batch.map { it.id }))
        val (unread, read) = messages.filter { Reads.threadingUnread(it) != it.threadingUnread }.partition { Reads.threadingUnread(it) == true }
        for (batch in unread.chunked(500)) exec("UNWIND \$ids AS id MATCH (m:Message {id: id}) SET m.threadingUnread = true", mapOf("ids" to batch.map { it.id }))
        for (batch in read.chunked(500)) exec("UNWIND \$ids AS id MATCH (m:Message {id: id}) SET m.threadingUnread = null", mapOf("ids" to batch.map { it.id }))
        // A span is noted whenever a message is flagged in it, even if it was before: one dropped as empty by the start's
        // check, read outside the writer lock, is made again. Saving one that is there writes the same.
        val spans = off.mapNotNull { m -> Reads.unbodiedSpan(m)?.let { UnbodiedSpanNode(Reads.spanId(m.account, it), m.account, it) } }.distinct()
        if (spans.isNotEmpty()) gom.saveAll(spans)
    }

    /** Adds [d] to [account]'s sums ([AccountReadsNode], [DmarcDomainNode]); a domain counted down to none goes. Call in a transaction. */
    private fun addToSums(account: String, d: Reads.Delta) {
        if (d.threads != 0L || d.unlinked != 0L) {
            val was = accountReads(account)
            // Sums change only here, with the threads' reads, so one below none never comes; were one to, it is counted again.
            val threads = ((was?.threads ?: 0) + d.threads).takeIf { it >= 0 } ?: count(READ_THREADS_OF_ACCOUNT, mapOf("a" to account))
            val unlinked = ((was?.unlinked ?: 0) + d.unlinked).takeIf { it >= 0 } ?: count(UNLINKED_THREADS_OF_ACCOUNT, mapOf("a" to account))
            gom.save(AccountReadsNode(account, account, threads, unlinked), nullPolicy = NullPolicy.CLEAR)
        }
        val changed = d.domains.filterValues { it != 0L }
        if (changed.isEmpty()) return
        val was = changed.keys.map { Reads.domainId(account, it) }.chunked(500).flatMap { batch ->
            pm.query(QuerySpecification.withStatement(DMARC_DOMAINS_BY_ID).bind(mapOf("ids" to batch)).transform(DmarcDomainNode::class.java))
        }.associate { it.domain to it.n }
        val saved = ArrayList<DmarcDomainNode>()
        val gone = ArrayList<String>()
        for ((domain, by) in changed) {
            val n = ((was[domain] ?: 0) + by).takeIf { it >= 0 } ?: threadsPassing(account, domain).size.toLong()
            if (n > 0) saved += DmarcDomainNode(Reads.domainId(account, domain), account, domain, n) else if (domain in was) gone += Reads.domainId(account, domain)
        }
        if (saved.isNotEmpty()) gom.saveAll(saved, nullPolicy = NullPolicy.CLEAR)
        for (batch in gone.chunked(500)) exec("UNWIND \$ids AS id MATCH (d:DmarcDomain {id: id}) DETACH DELETE d", mapOf("ids" to batch))
    }

    private fun accountReads(account: String): AccountReadsNode? = pm.query(
        QuerySpecification.withStatement("MATCH (r:AccountReads {id: \$id}) RETURN properties(r)").bind(mapOf("id" to account)).transform(AccountReadsNode::class.java),
    ).firstOrNull()

    /** [keepReadsOf] [ids], and their threads' [ThreadNode.inConversation], as they are stored, in a transaction of their own. */
    private fun keepReadsStored(ids: List<String>) = transaction {
        keepReadsOf(ids)
        markConversations(ids)
    }

    /** Sets [ThreadNode.inConversation] on those of [threadIds] whose [ThreadNode.conversation] says otherwise. Call in a transaction. */
    private fun markConversations(threadIds: List<String>): List<String> {
        val off = threadIds.chunked(500).flatMap { rows(CONVERSATIONS_OF_THREADS, mapOf("ids" to it)) }.filter { (it["c"] != null) != (it["k"] == true) }
        // As in [keepFlags]: a null written in the statement, never from a row.
        val (joined, alone) = off.partition { it["c"] != null }
        for (batch in joined.chunked(500)) exec("UNWIND \$ids AS id MATCH (t:Thread {id: id}) SET t.inConversation = true", mapOf("ids" to batch.map { it["id"] }))
        for (batch in alone.chunked(500)) exec("UNWIND \$ids AS id MATCH (t:Thread {id: id}) SET t.inConversation = null", mapOf("ids" to batch.map { it["id"] }))
        return off.map { it["id"] as String }
    }

    /**
     * Keeps every message's and thread's reads ([keepReadsOf]), [batch] threads at a time, each batch in its own
     * transaction: once, for a store from before them (or from before the rules [Reads.KEPT] names), in the background
     * at start. Threads summarised before a summary had `inSent` are summarised again on the way ([resummarise]). Until
     * it has finished, the reads read every message, as before. Gives how many threads were looked at; ends between
     * batches once [stop] says so, the rest left for the next start (what is kept already is found unchanged then).
     * Once they are kept, it checks them instead ([checkReads]), and gives how many threads it kept again.
     */
    fun keepReads(batch: Int = PASS, stop: () -> Boolean = { false }): Int {
        if (readsKept) return checkReads(batch, stop)
        val ids = (passIds("MATCH (t:Thread) RETURN t.id") + passIds("MATCH (r:ThreadReads) RETURN r.id")).distinct().sorted()
        val (n, all) = inBatches(ids, batch, stop) { some ->
            keepReadsStored(some)
            resummariseOld(threadsById(some))
        }
        if (all) {
            transaction { gom.save(ReadsKeptNode(Reads.KEPT)) }
            readsKept = true
        }
        return n
    }

    /** Those of [threads] summarised before a summary had `inSent` (milestone 1's), summarised again. */
    private fun resummariseOld(threads: Collection<ThreadNode>): Int {
        val old = threads.filter { it.mailbox != null && it.inSent == null }.map { it.id }
        if (old.isNotEmpty()) refreshThreads(old.toSet())
        return old.size
    }

    /**
     * Once they are kept, at each start ([keepReads]): the reads checked against the mail, an account at a time. A Mail
     * from before them, run on this store meanwhile, changes mail and leaves its reads as they were; a message or thread
     * whose mail says otherwise is kept again, in a transaction, from what it reads there, and told on [changes] as mail
     * changed (the content fetch is woken by that). Then the account's sums are made the sum of its threads' reads, the
     * spans with nothing waiting dropped, and threads summarised before `inSent` summarised again ([resummarise]). Read
     * outside the writer lock, so a write meanwhile may look like a difference. This reads every message, as each round
     * did before, but in the background and once a start. Gives how many threads were kept again.
     */
    private fun checkReads(batch: Int, stop: () -> Boolean): Int {
        var n = 0
        for (a in accounts().map { it.id }) {
            if (stop()) return n
            val messages = rows(MESSAGES_OF_ACCOUNT_FOR_READS, mapOf("a" to a)).map(::readsMessage)
            val off = HashSet<String>()
            messages.filter { Reads.unbodiedSpan(it) != it.unbodiedSpan || Reads.threadingUnread(it) != it.threadingUnread }.mapTo(off) { it.thread }
            val wanted = messages.groupBy { it.thread }.mapNotNull { (t, ms) -> Reads.of(t, a, ms) }.associateBy { it.id }
            val held = rows(THREAD_READS_OF_ACCOUNT, mapOf("a" to a)).map { r ->
                ThreadReadsNode(r["id"] as String, a, r["h"] as Boolean?, r["u"] as Boolean?, (r["d"] as List<*>?)?.map { it as String })
            }.associateBy { it.id }
            (wanted.keys + held.keys).filterTo(off) { wanted[it] != held[it] }
            for (some in off.sorted().chunked(batch)) {
                if (stop()) return n
                transaction { keepReadsOf(some); changed(Changes.Kind.MAIL, some) }
                n += some.size
            }
            val threads = rows(THREADS_FOR_READS, mapOf("a" to a))
            val unmarked = threads.filter { (it["c"] != null) != (it["k"] == true) }.map { it["id"] as String }
            if (unmarked.isNotEmpty()) transaction { markConversations(unmarked) }
            val old = threads.filter { it["m"] != null && it["s"] == null }.map { it["id"] as String }
            if (old.isNotEmpty()) n += resummariseOld(threadsById(old))
            if (stop()) return n
            resum(a, messages.mapNotNullTo(HashSet()) { Reads.unbodiedSpan(it) })
        }
        return n
    }

    /**
     * Makes [account]'s sums the sum of its threads' reads as they are stored, drops its spans that hold none, and notes
     * those of [waiting] (the spans its unbodied messages were in, as read before) not noted; nothing once it is signed
     * out of. In a transaction.
     */
    private fun resum(account: String, waiting: Set<Long>): Unit = transaction {
        if (account(account) == null) return@transaction
        val reads = rows(THREAD_READS_OF_ACCOUNT, mapOf("a" to account))
        val threads = reads.count { it["h"] == true }.toLong()
        val unlinked = reads.count { it["u"] == true }.toLong()
        val was = accountReads(account)
        if ((was?.threads ?: 0) != threads || (was?.unlinked ?: 0) != unlinked) {
            if (threads == 0L && unlinked == 0L) exec("MATCH (r:AccountReads {id: \$id}) DETACH DELETE r", mapOf("id" to account))
            else gom.save(AccountReadsNode(account, account, threads, unlinked), nullPolicy = NullPolicy.CLEAR)
        }
        val domains = reads.flatMap { (it["d"] as List<*>?).orEmpty().map { d -> d as String } }.groupingBy { it }.eachCount()
        val heldDomains = rows(DMARC_DOMAINS_OF_ACCOUNT, mapOf("a" to account)).associate { it["d"] as String to (it["n"] as Number).toLong() }
        val wrong = domains.filter { (d, c) -> heldDomains[d] != c.toLong() }.map { (d, c) -> DmarcDomainNode(Reads.domainId(account, d), account, d, c.toLong()) }
        if (wrong.isNotEmpty()) gom.saveAll(wrong, nullPolicy = NullPolicy.CLEAR)
        val goneDomains = heldDomains.keys.filter { it !in domains }.map { Reads.domainId(account, it) }
        for (b in goneDomains.chunked(500)) exec("UNWIND \$ids AS id MATCH (d:DmarcDomain {id: id}) DETACH DELETE d", mapOf("ids" to b))
        val spans = unbodiedSpans(account)
        val empty = spans.filter { s -> count(UNBODIED_IN_SPAN, mapOf("a" to account, "s" to s)) == 0L }
        for (b in empty.map { Reads.spanId(account, it) }.chunked(500)) exec("UNWIND \$ids AS id MATCH (s:UnbodiedSpan {id: id}) DETACH DELETE s", mapOf("ids" to b))
        val missing = waiting.filter { it !in spans }.map { UnbodiedSpanNode(Reads.spanId(account, it), account, it) }
        if (missing.isNotEmpty()) gom.saveAll(missing)
    }

    /** The spans [account]'s messages wait for their bodies in, newest first (some may hold none by now). */
    private fun unbodiedSpans(account: String): List<Long> = pm.query(
        QuerySpecification.withStatement(UNBODIED_SPANS).bind(mapOf("a" to account)).transform(Long::class.javaObjectType),
    ).sortedDescending()

    // ---- list pages (#359) ------------------------------------------------------------------------------------------
    //
    // On SQLite, Drivine's SQL looked rows up by an index for an equality only (up to drivine4j 12.1): a range (`t.lastAt < $at`) and an ORDER BY
    // use none, so a page read as one query of the Thread nodes read and sorted every thread of the place in the account
    // (about a second a page at 300,000 messages). Each place a thread is listed in has a Listing node instead, kept as
    // the summary is saved, with the span of time it is in; a page reads its place's listings by account, place and span
    // (an equality the index answers), a span at a time from the newest, and then those threads by id. The spans that
    // list any, and how many, are kept too (ListingSpan), so a page skips empty ones, and a place's count is a sum of a
    // few rows. A thread's listings are only ever written here, from the summary just saved, and all in the same
    // transaction, so they say what the summaries say.

    /** Makes [threads]' listings what their summaries say: a null for a thread gone. Call in a transaction. */
    private fun relist(threads: Map<String, ThreadNode?>) {
        if (threads.isEmpty()) return
        val old = threads.keys.chunked(500).flatMap { batch ->
            pm.query(
                QuerySpecification.withStatement(LISTINGS_OF_THREADS).bind(mapOf("ids" to batch)).transform(ListingNode::class.java),
            )
        }
        val change = Listings.change(old, threads.values.filterNotNull().flatMap(Listings::of))
        for (batch in change.gone.chunked(500)) exec("UNWIND \$ids AS id MATCH (l:Listing {id: id}) DETACH DELETE l", mapOf("ids" to batch))
        if (change.saved.isNotEmpty()) gom.saveAll(change.saved, nullPolicy = NullPolicy.CLEAR)
        if (change.counts.isEmpty()) return
        val was = change.counts.keys.map { it.id }.chunked(500).flatMap { batch ->
            pm.query(
                QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (s:ListingSpan {id: id}) RETURN properties(s)")
                    .bind(mapOf("ids" to batch)).transform(ListingSpanNode::class.java),
            )
        }.associate { it.id to it.n }
        // Counts and listings change only together, here, so a count below none never comes; were one to, it is counted again.
        val now = change.counts.map { (k, by) ->
            val n = ((was[k.id] ?: 0) + by).takeIf { it >= 0 } ?: count(LISTED_IN_SPAN, mapOf("a" to k.account, "p" to k.place, "s" to k.span))
            ListingSpanNode(k.id, k.account, k.place, k.span, n)
        }
        val (kept, emptied) = now.partition { it.n > 0 }
        if (kept.isNotEmpty()) gom.saveAll(kept, nullPolicy = NullPolicy.CLEAR)
        for (batch in emptied.map { it.id }.chunked(500)) exec("UNWIND \$ids AS id MATCH (s:ListingSpan {id: id}) DETACH DELETE s", mapOf("ids" to batch))
    }

    /**
     * Lists every thread ([relist]), [batch] at a time, each batch in its own transaction: once, for a store from before
     * listings (or from before the rules [Listings.KEPT] names), in the background at start. Until it has finished, list
     * pages read the threads themselves, as before. Gives how many threads were looked at; ends between batches once
     * [stop] says so, the rest left for the next start (what is listed already is found unchanged then, and not written).
     * Once they are kept, it checks them instead ([checkListings]), and gives how many threads it listed again.
     */
    fun keepListings(batch: Int = PASS, stop: () -> Boolean = { false }): Int {
        if (listingsKept) return checkListings(batch, stop)
        // Those listed already too: a thread gone that a store from other rules lists.
        val ids = (passIds("MATCH (t:Thread) RETURN t.id") + passIds("MATCH (l:Listing) RETURN DISTINCT l.thread")).distinct().sorted()
        val (n, all) = inBatches(ids, batch, stop, ::relistStored)
        if (all) {
            transaction { gom.save(ListingsKeptNode(Listings.KEPT)) }
            listingsKept = true
        }
        return n
    }

    /**
     * Once they are kept, at each start ([keepListings]): the listings checked against the threads, an account and a
     * place at a time, and what differs listed again. A Mail from before listings, run on this store meanwhile, changes
     * threads and leaves their listings and counts as they were, as it knows none (#359); a span counted wrong is
     * counted again. Read outside the writer lock, so a write meanwhile may look like a difference: each is put right
     * in a transaction, from what it reads there, and told on [changes] as mail changed. Gives how many threads were listed again.
     */
    private fun checkListings(batch: Int, stop: () -> Boolean): Int {
        var n = 0
        for (a in accounts().map { it.id }) {
            if (stop()) return n
            // Read as plain rows, which is several times quicker than as nodes, and only what the listings are made from.
            val listings = rows(THREADS_TO_LIST, mapOf("a" to a)).flatMap { t ->
                Listings.of(ThreadNode(
                    id = t["id"] as String, account = a, providerId = "", mailbox = t["mailbox"] as String?, quiet = t["quiet"] as String?,
                    flagged = t["flagged"] as Boolean?, inSent = t["inSent"] as Boolean?, inDrafts = t["inDrafts"] as Boolean?,
                    hasAttachments = t["hasAttachments"] as Boolean?, lastAt = (t["lastAt"] as Number?)?.toLong(),
                ))
            }.groupBy { it.place }
            for (p in Place.entries) {
                val wanted = listings[p.id].orEmpty().associateBy { it.id }
                val held = rows(LISTINGS_OF_PLACE, mapOf("a" to a, "p" to p.id)).map { l ->
                    ListingNode(l["id"] as String, a, p.id, (l["span"] as Number).toLong(), (l["lastAt"] as Number).toLong(), l["thread"] as String)
                }
                val off = HashSet<String>()
                for (l in held) if (wanted[l.id] != l) off += l.thread
                held.mapTo(HashSet()) { it.id }.let { ids -> wanted.values.filter { it.id !in ids }.mapTo(off) { it.thread } }
                // Told as changed mail, which they are: the window's lists were read before the check, from listings that
                // may leave them out, and read again on the news.
                for (some in off.sorted().chunked(batch)) {
                    transaction { relistStored(some); changed(Changes.Kind.MAIL, some) }
                    n += some.size
                }
                val counted = held.groupingBy { it.span }.eachCount()
                if (off.isEmpty() && spans(a, p).let { s -> s.size == counted.size && s.all { counted[it.span]?.toLong() == it.n } }) continue
                transaction {
                    val now = rows(LISTINGS_OF_PLACE, mapOf("a" to a, "p" to p.id)).groupingBy { (it["span"] as Number).toLong() }.eachCount()
                    val was = spans(a, p).associateBy { it.span }
                    val wrong = now.filter { (s, c) -> was[s]?.n != c.toLong() }.map { (s, c) -> Listings.SpanKey(a, p.id, s).let { ListingSpanNode(it.id, a, p.id, s, c.toLong()) } }
                    if (wrong.isNotEmpty()) gom.saveAll(wrong, nullPolicy = NullPolicy.CLEAR)
                    for (s in was.values.filter { it.span !in now }) exec("MATCH (s:ListingSpan {id: \$id}) DETACH DELETE s", mapOf("id" to s.id))
                }
            }
        }
        return n
    }

    /** [relist]s [ids] as they are stored: the threads read in the transaction, so no summary saved meanwhile is listed as it was. */
    private fun relistStored(ids: List<String>) = transaction { relist(ids.associateWith { null as ThreadNode? } + threadsById(ids).associateBy { it.id }) }

    private fun rows(cypher: String, params: Map<String, Any?>): List<Map<*, *>> =
        pm.query(QuerySpecification.withStatement(cypher).bind(params).transform(Map::class.java))

    /** The spans [place] lists any of [account]'s threads from, newest first, with how many. */
    private fun spans(account: String, place: Place): List<ListingSpanNode> = pm.query(
        QuerySpecification.withStatement(LISTING_SPANS).bind(mapOf("a" to account, "p" to place.id)).transform(ListingSpanNode::class.java),
    ).sortedByDescending { it.span }

    private fun listingsIn(account: String, place: Place, spans: List<Long>): List<ListingNode> = pm.query(
        QuerySpecification.withStatement(LISTINGS_IN).bind(mapOf("a" to account, "p" to place.id, "spans" to spans)).transform(ListingNode::class.java),
    )

    /** [threads] from the listings: whole spans read, newest first, till they hold the page. */
    private fun listed(account: String, place: Place, limit: Int, after: PageCursor?): List<ThreadNode> {
        val out = ArrayList<ThreadNode>()
        if (limit <= 0) return out
        val spans = spans(account, place).let { all -> if (after == null) all else all.filter { it.span <= Listings.spanOf(after.at) } }
        var i = 0
        while (out.size < limit && i < spans.size) {
            val need = limit - out.size
            val pick = ArrayList<Long>()
            var held = 0L
            while (i < spans.size && held < need) { pick += spans[i].span; held += spans[i].n; i++ }
            val rows = listingsIn(account, place, pick).filter { Listings.after(it, after) }.sortedWith(Listings.NEWEST_FIRST)
            for (some in rows.chunked(minOf(need, 500))) {
                val byId = threadsById(some.map { it.thread }).associateBy { it.id }
                // Read apart from its listing, a thread may have changed since (outside a transaction, as every read is):
                // only one the listing still describes is listed, and the page is filled from the next.
                for (l in some) {
                    val t = byId[l.thread] ?: continue
                    if (Listings.of(t).none { it == l }) continue
                    out += t
                    if (out.size == limit) return out
                }
            }
        }
        return out
    }

    private fun hasStubs(threadId: String): Boolean = count("MATCH (m:Message) WHERE m.threadId = \$t RETURN count(m)", mapOf("t" to threadId)) > 0

    // ---- reads for the API ----------------------------------------------------------------------------------------

    /** The threads a place lists, newest first and of one time by id ([PageCursor.NEWEST_FIRST]), after [after] when given. */
    fun threads(account: String, place: Place, limit: Int, after: PageCursor?): List<ThreadNode> =
        if (listingsKept) listed(account, place, limit, after) else threadsScanned(account, place, limit, after)

    /** [threads] from the Thread nodes alone, every one of the place read and sorted: before the listings are kept, and for tests to compare with. */
    internal fun threadsScanned(account: String, place: Place, limit: Int, after: PageCursor?): List<ThreadNode> {
        // No bound on the first page: it is checked against every row, and ordering by id as well costs about as much.
        val from = if (after == null) "t.lastAt IS NOT NULL" else "(t.lastAt < \$at OR (t.lastAt = \$at AND t.id < \$id))"
        return pm.query(
            QuerySpecification.withStatement(
                """
                MATCH (t:Thread) WHERE t.account = ${'$'}account AND ${placeWhere(place)} AND $from
                RETURN properties(t) ORDER BY t.lastAt DESC, t.id DESC LIMIT ${'$'}limit
                """.trimIndent(),
            ).bind(mapOf("account" to account, "at" to after?.at, "id" to after?.id, "limit" to limit)).transform(ThreadNode::class.java),
        )
    }

    fun thread(id: String): ThreadNode? = pm.query(
        QuerySpecification.withStatement("MATCH (t:Thread {id: \$id}) RETURN properties(t)")
            .bind(mapOf("id" to id)).transform(ThreadNode::class.java),
    ).firstOrNull()

    /** Threads by id, those that exist, in no order. */
    fun threadsById(ids: Collection<String>): List<ThreadNode> {
        if (ids.isEmpty()) return emptyList()
        return pm.query(
            QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (t:Thread {id: id}) RETURN properties(t)")
                .bind(mapOf("ids" to ids.toList())).transform(ThreadNode::class.java),
        )
    }

    /** The fetched messages of [threadIds], oldest first. */
    fun messagesOf(threadIds: Collection<String>): List<MessageNode> {
        if (threadIds.isEmpty()) return emptyList()
        return pm.query(
            QuerySpecification.withStatement(
                "UNWIND \$ids AS tid MATCH (m:Message {threadId: tid}) WHERE m.fetched = true RETURN properties(m) ORDER BY m.at",
            ).bind(mapOf("ids" to threadIds.toList())).transform(MessageNode::class.java),
        )
    }

    /**
     * How many messages [email] sent to [account] that arrived before [before] (epoch millis), Spam's aside: none makes
     * a first-time sender, whose name the app checks more closely (the app's senderCheck.ts). Mail the sender got into
     * Spam is no acquaintance, or one harmless-looking message there would vouch for the next.
     */
    fun sentBefore(account: String, email: String, before: Long): Long = count(SENT_BEFORE, mapOf("a" to account, "e" to email.lowercase(), "b" to before))

    /**
     * The ids of [accounts]' newest messages, each with its thread's, by time and then id: those from [from] (addresses;
     * none: anyone's), from [since] and before [until] ([org.liberationdata.mail.search.MailSearch]).
     */
    fun newestMessageIds(accounts: Collection<String>, from: Collection<String>, since: Long?, until: Long?, limit: Int): List<Pair<String, String>> =
        pairs(newestMessageIdsCypher(from.isNotEmpty()), within(accounts, since, until) + mapOf("from" to from.toList(), "n" to limit))

    /**
     * [newestMessageIds] of anyone's, read as they are asked for: a few [TimeSpans] at a time, each found by index. Mail
     * that comes meanwhile, in a span read already, isn't among them.
     */
    fun messageIdsBySpan(accounts: Collection<String>, since: Long?, until: Long?, limit: Int, now: Long = System.currentTimeMillis()): Sequence<Pair<String, String>> =
        if (!timeSpansKept) sequence { yieldAll(newestMessageIds(accounts, emptyList(), since, until, limit)) }
        else TimeSpans.newestFirst(since, until, now).flatMap { pairs(MESSAGES_IN_SPANS, within(accounts, since, until) + ("spans" to it)) }.take(limit)

    /**
     * [accounts]' newest listed files, as [messageIdsBySpan]: what names, dates and kinds each, and no more. With [before],
     * in place of [until], those that come after that one in the order: a page's last file, for the next page.
     */
    fun filesBySpan(accounts: Collection<String>, since: Long?, until: Long?, limit: Int, now: Long = System.currentTimeMillis(), before: PageCursor? = null): Sequence<AttachmentNode> {
        val end = before?.at ?: until
        val within = within(accounts, since, end) + ("before" to before?.id.orEmpty())
        return if (!timeSpansKept) sequence { yieldAll(newestFiles(within, limit)) }
        else TimeSpans.newestFirst(since, end, now).flatMap { filesInSpans(within, it) }.take(limit)
    }

    // Apart by name, so the log says which of the two a slow page of Media took ([ReadTimes]).
    private fun newestFiles(within: Map<String, Any?>, limit: Int) = files(NEWEST_FILES, within + ("n" to limit))
    private fun filesInSpans(within: Map<String, Any?>, spans: List<Long>) = files(FILES_IN_SPANS, within + ("spans" to spans))

    private fun files(cypher: String, params: Map<String, Any?>): List<AttachmentNode> =
        // Made here: thousands read as nodes by Drivine take several times as long.
        rows(cypher, params)
            .map { AttachmentNode(id = it["id"] as String, messageId = it["m"] as String, threadId = it["t"] as String?, at = (it["at"] as Number?)?.toLong(), name = it["name"] as String?, mimeType = it["type"] as String?, listed = true) }

    private fun within(accounts: Collection<String>, since: Long?, until: Long?): Map<String, Any?> =
        mapOf("accounts" to accounts.toList(), "since" to (since ?: Long.MIN_VALUE), "until" to (until ?: Long.MAX_VALUE))

    /**
     * Gives every message and file the span its time is in ([TimeSpans]), where it has none or another: at each start, in
     * the background, [batch] at a time, each in its own transaction. The first time, for a store from before them; until
     * it has finished, a search with no words, and Media, read all of an account's, as before. After that, for what a Mail from
     * before them stored meanwhile. Gives how many it changed; ends between batches once [stop] says so, the rest left for the next start.
     */
    fun keepTimeSpans(batch: Int = PASS, stop: () -> Boolean = { false }): Int {
        var n = 0
        for (a in accounts().map { it.id }) for ((all, some, set) in listOf(MESSAGE_SPANS, FILE_SPANS)) {
            if (stop()) return n
            fun off(cypher: String, params: Map<String, Any?>) = rows(cypher, params).mapNotNull { r ->
                val span = TimeSpans.of((r["at"] as Number).toLong())
                if ((r["s"] as Number?)?.toLong() == span) null else mapOf("id" to r["id"] as String, "s" to span)
            }
            val (done, ended) = inBatches(off(all, mapOf("a" to a)).map { it.getValue("id") as String }, batch, stop) { ids ->
                // Read again in the transaction: one stored meanwhile may be of another time.
                transaction { off(some, mapOf("ids" to ids)).let { if (it.isNotEmpty()) exec(set, mapOf("rows" to it)) } }
            }
            n += done
            if (!ended) return n
        }
        if (!timeSpansKept) {
            transaction { gom.save(TimeSpansKeptNode(TimeSpans.KEPT)) }
            timeSpansKept = true
        }
        return n
    }

    /** The ids of [accounts]' threads that are [unread], [flagged] or both, outside Spam and the Trash (unless [trash]), newest first; with [junk], those in Spam alone, all of them where neither is asked. */
    fun markedThreadIds(accounts: Collection<String>, unread: Boolean, flagged: Boolean, trash: Boolean = false, junk: Boolean = false): List<String> = pm.query(
        QuerySpecification.withStatement(markedThreadsCypher(unread, flagged, trash, junk)).bind(mapOf("accounts" to accounts.toList())).transform(String::class.java),
    )

    /** The ids of the messages now in these threads, whichever they came in (a split moves some). */
    fun messageIdsIn(threadIds: Collection<String>): Set<String> = if (threadIds.isEmpty()) emptySet() else pm.query(
        QuerySpecification.withStatement(MESSAGE_IDS_IN).bind(mapOf("ids" to threadIds.toList())).transform(String::class.java),
    ).toHashSet()

    /** Messages from [email], as [name], with [labels]: how many, and when the last came. */
    data class Heard(val email: String, val name: String?, val labels: List<String>, val count: Int, val last: Long)

    /** Messages sent to [email], whose name was last seen as [name]: how many, and when the last went. */
    data class WrittenTo(val email: String, val name: String?, val count: Int, val last: Long, /** What the mail sent to it calls it ([namesGiven]). */ val given: String? = null)

    /** Who [account]'s mail is from, the user's own sent mail among it, counted by address, name and labels in one read. */
    fun heardFrom(account: String): List<Heard> = pm.query(
        QuerySpecification.withStatement(HEARD_FROM).bind(mapOf("a" to account)).transform(Map::class.java),
    ).map { Heard(it["e"] as String, it["n"] as String?, (it["l"] as List<*>?).orEmpty().map { l -> l as String }, (it["c"] as Number).toInt(), (it["t"] as Number?)?.toLong() ?: 0) }

    /** Who [account]'s sent mail went to (To and Cc), counted by address. */
    fun writtenTo(account: String): List<WrittenTo> = pm.query(
        QuerySpecification.withStatement(WRITTEN_TO).bind(mapOf("a" to account)).transform(Map::class.java),
    ).map { WrittenTo(it["e"] as String, it["n"] as String?, (it["c"] as Number).toInt(), (it["t"] as Number?)?.toLong() ?: 0) }

    /**
     * What [account]'s own sent mail calls each of [emails] in its To and Cc (#161): the newest name each was given
     * there, by address. None for one it only ever gave by address, or stored before Mail kept the names.
     */
    fun namesGiven(account: String, emails: Collection<String>): Map<String, String> {
        // Whom each message went to, then each message's names once: one to hundreds of people is not read for each of them.
        val sent = emails.distinct().chunked(500).flatMap { rows(SENT_TO_PEOPLE, mapOf("a" to account, "ids" to it)) }
            .groupBy({ it["m"] as String }, { it["e"] as String })
        val given = HashMap<String, Pair<Long, String>>()
        for (batch in sent.keys.chunked(500)) for (r in rows(NAMES_IN_MESSAGES, mapOf("ids" to batch))) {
            fun list(k: String) = (r[k] as? Collection<*>).orEmpty().map { it.toString() }
            val at = (r["at"] as Number?)?.toLong() ?: 0
            val names = givenNames(list("t"), list("tn"), list("c"), list("cn"))
            for (e in sent.getValue(r["m"] as String)) names[e]?.let { n -> if (given[e].let { it == null || at > it.first }) given[e] = at to n }
        }
        return given.mapValues { it.value.second }
    }

    fun people(emails: Collection<String>): Map<String, PersonNode> {
        if (emails.isEmpty()) return emptyMap()
        return pm.query(
            QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (p:Person {id: id}) RETURN properties(p)")
                .bind(mapOf("ids" to emails.toList())).transform(PersonNode::class.java),
        ).associateBy { it.id }
    }

    /**
     * Threads summarised before a summary had `inSent` (milestone 1's) are summarised again, [batch] at a time:
     * returns how many. Safe to run at every start: once done it finds none. Once the reads are kept, it has nothing to
     * do: their one-time pass summarised those threads again, and each start's check does ([keepReads]), in the background.
     */
    fun resummarise(account: String, batch: Int = PASS): Int = if (readsKept) 0 else resummariseScanned(account, batch)

    /** [resummarise] from every thread of the account: before the reads are kept, and for tests. */
    internal fun resummariseScanned(account: String, batch: Int = PASS): Int {
        // Found once, not before each batch: that reads every thread of the account.
        val ids = passIds("MATCH (t:Thread) WHERE t.account = \$a AND t.mailbox IS NOT NULL AND t.inSent IS NULL RETURN t.id", mapOf("a" to account))
        for (some in ids.chunked(batch)) refreshThreads(some.toSet())
        return ids.size
    }

    // ---- bodies and attachments ------------------------------------------------------------------------------------

    /** A message's content as fetched: its body (null when it has none), its attachments, and whether any is listed. */
    data class Content(
        val messageId: String,
        val threadId: String,
        val body: BodyNode?,
        val attachments: List<AttachmentNode>,
        /** A snippet made from the body, for a message that came without one (IMAP's): null leaves it as it is. */
        val snippet: String? = null,
    )

    /**
     * Fetched messages whose bodies are not, newest first: what the background fetch takes next. By their flag
     * ([Reads.unbodiedSpan]), a few spans at a time, newest first, till they hold [limit]: an equality on account and
     * span each, read and ordered as before (a message with no time first, then by time; of one time, as stored).
     */
    fun unbodied(account: String, limit: Int): List<MessageNode> {
        if (!readsKept) return unbodiedScanned(account, limit)
        val out = ArrayList<MessageNode>()
        if (limit <= 0) return out
        for (some in unbodiedSpans(account).chunked(UNBODIED_SPANS_A_READ)) {
            out += pm.query(
                QuerySpecification.withStatement(UNBODIED_IN).bind(mapOf("a" to account, "spans" to some, "limit" to limit - out.size)).transform(MessageNode::class.java),
            )
            if (out.size >= limit) break
        }
        return out
    }

    /** [unbodied] from every message of the account: before the reads are kept, and for tests to compare with. */
    internal fun unbodiedScanned(account: String, limit: Int): List<MessageNode> = pm.query(
        QuerySpecification.withStatement(
            """
            MATCH (m:Message) WHERE m.account = ${'$'}account AND m.fetched = true AND m.bodyFetched IS NULL
            RETURN properties(m) ORDER BY m.at DESC LIMIT ${'$'}limit
            """.trimIndent(),
        ).bind(mapOf("account" to account, "limit" to limit)).transform(MessageNode::class.java),
    )

    /**
     * Messages by id with only what narrows a search ([org.liberationdata.mail.search.Narrow]): their thread, time, sender
     * and labels. Read as plain rows, as thousands are looked through, and whole nodes take several times as long.
     */
    fun messagesToNarrow(ids: Collection<String>): List<MessageNode> = if (ids.isEmpty()) emptyList() else rows(MESSAGES_TO_NARROW, mapOf("ids" to ids.toList())).map { m ->
        MessageNode(
            id = m["id"] as String, account = m["a"] as String, providerId = "", threadId = m["t"] as String,
            at = (m["at"] as Number?)?.toLong(), fromEmail = m["e"] as String?, labelIds = (m["l"] as List<*>?)?.map { it as String },
        )
    }

    fun messages(ids: Collection<String>): List<MessageNode> {
        if (ids.isEmpty()) return emptyList()
        return pm.query(
            QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (m:Message {id: id}) RETURN properties(m)")
                .bind(mapOf("ids" to ids.toList())).transform(MessageNode::class.java),
        )
    }

    /**
     * Bodies and attachments of messages, with HAS_BODY and HAS_ATTACHMENT, in one transaction: each message is then
     * `bodyFetched`, its `hasAttachments` is what its MIME tree holds, and its thread is summarised again. An
     * attachment saved again keeps the file already fetched for it. With [tell] false the caller publishes their threads
     * ([Changes.Kind.CONTENT]), a batch's together.
     */
    fun saveContent(read: List<Content>, tell: Boolean = true): List<Content> {
        if (read.isEmpty()) return read
        return transaction {
            val contents = withKeptFiles(read)
            val bodies = contents.mapNotNull { it.body }
            if (bodies.isNotEmpty()) gom.saveAll(bodies)
            val files = contents.flatMap { it.attachments }
            if (files.isNotEmpty()) gom.saveAll(files)
            if (bodies.isNotEmpty()) exec(
                "UNWIND \$ids AS id MATCH (m:Message {id: id}) MATCH (b:Body {id: id}) MERGE (m)-[:HAS_BODY]->(b)",
                mapOf("ids" to bodies.map { it.id }),
            )
            if (files.isNotEmpty()) exec(
                "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) MATCH (a:Attachment {id: r.a}) MERGE (m)-[:HAS_ATTACHMENT]->(a)",
                mapOf("rows" to files.map { mapOf("m" to it.messageId, "a" to it.id) }),
            )
            exec(
                "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) SET m.bodyFetched = true, m.hasAttachments = r.files",
                mapOf("rows" to contents.map { c -> mapOf("m" to c.messageId, "files" to c.attachments.any { it.listed == true }) }),
            )
            val snippets = contents.filter { it.snippet != null }
            if (snippets.isNotEmpty()) exec(
                "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) SET m.snippet = r.s",
                mapOf("rows" to snippets.map { mapOf("m" to it.messageId, "s" to it.snippet) }),
            )
            val threads = contents.map { it.threadId }.toSet()
            if (tell) refreshThreads(threads, Changes.Kind.CONTENT) else refresh(threads)
            contents
        }
    }

    /**
     * [read], each file of a Microsoft message read again under the id it has: Outlook can remove or add one, the message's
     * id staying, and those after it move to other parts (#600). A new one has an id no file had, since all that is kept of a
     * file, here and in the window, is by its id: at the first reading too, as the message may have been here before, or had
     * files that all went. One no longer in the message goes. No other provider's messages change.
     */
    private fun withKeptFiles(read: List<Content>): List<Content> {
        val theirs = read.map { it.messageId }.filterTo(HashSet()) { Ids.accountOf(it)?.let(Ids::providerOf) == "microsoft" }
        if (theirs.isEmpty()) return read
        val held = attachmentsOf(theirs)
        val again = mutableListOf<String>()
        val kept = read.map { c ->
            if (c.messageId !in theirs) return@map c
            val had = held[c.messageId].orEmpty()
            val were = had.groupBy(::known)
            val now = c.attachments.groupBy(::known)
            // Those just alike by their order, while there are as many: with one gone, which it was can't be told.
            val ids = now.flatMap { (k, files) -> files.zip(were[k].orEmpty().takeIf { it.size == files.size }.orEmpty()) { f, was -> f.id to was } }.toMap()
            c.copy(attachments = c.attachments.map { f ->
                val was = ids[f.id]
                // Not to be had where it was: tried again where it is.
                if (was?.failed == true && was.partId != f.partId) again += was.id
                // One new only as it is written differently each time isn't fetched ahead, found gone and read again for ever.
                val failed = if (was == null && had.any { it.failed == true && it.name == f.name && it.mimeType == f.mimeType }) true else null
                f.copy(id = was?.id ?: "${f.id}~${UUID.randomUUID()}", failed = failed)
            })
        }
        if (again.isNotEmpty()) exec("UNWIND \$ids AS id MATCH (a:Attachment {id: id}) SET a.failed = null", mapOf("ids" to again))
        val here = kept.flatMap { it.attachments }.mapTo(HashSet()) { it.id }
        val gone = held.values.flatten().map { it.id }.filter { it !in here }
        if (gone.isNotEmpty()) exec("UNWIND \$ids AS id MATCH (a:Attachment {id: id}) DETACH DELETE a", mapOf("ids" to gone))
        return kept
    }

    /** What a file of a message is known by when the message is read again. */
    private fun known(a: AttachmentNode): List<Any?> = listOf(a.name, a.mimeType, a.size, a.contentId)

    /** This message has changed at its provider: read again, what is stored of it kept until then. */
    fun readAgain(id: String): Unit = transaction {
        exec("MATCH (m:Message {id: \$id}) WHERE m.bodyFetched = true SET m.bodyFetched = null", mapOf("id" to id))
        keepReadsOf(threadsOfMessages(listOf(id)))
    }

    /** Messages Gmail gives no body for (deleted since, or refused): not asked for again in the background. */
    /**
     * An account's messages marked bodyless made waiting again, so they are fetched once more: for IMAP, where one was
     * marked when a folder kept open hadn't heard of it yet. One truly gone is marked again, and the sync drops it.
     */
    fun retryBodyless(account: String): Long = transaction {
        val n = count("MATCH (m:Message) WHERE m.account = \$a AND m.bodyFetched = false RETURN count(m)", mapOf("a" to account))
        if (n > 0) {
            val ids = passIds("MATCH (m:Message) WHERE m.account = \$a AND m.bodyFetched = false RETURN m.id", mapOf("a" to account))
            for (batch in ids.chunked(500)) exec("UNWIND \$ids AS id MATCH (m:Message {id: id}) SET m.bodyFetched = null", mapOf("ids" to batch))
            keepReadsOf(ids.chunked(500).flatMap { threadsOfMessages(it) })
        }
        n
    }

    fun markBodyless(ids: Collection<String>) {
        if (ids.isNotEmpty()) transaction {
            exec("UNWIND \$ids AS id MATCH (m:Message {id: id}) SET m.bodyFetched = false", mapOf("ids" to ids.toList()))
            keepReadsOf(threadsOfMessages(ids))
        }
    }

    fun bodies(messageIds: Collection<String>): Map<String, BodyNode> {
        if (messageIds.isEmpty()) return emptyMap()
        return pm.query(
            QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (b:Body {id: id}) RETURN properties(b)")
                .bind(mapOf("ids" to messageIds.toList())).transform(BodyNode::class.java),
        ).associateBy { it.id }
    }

    /** Where the HTML of each of [messageIds] that has some is, by message. */
    fun htmlFiles(messageIds: Collection<String>): Map<String, String> {
        if (messageIds.isEmpty()) return emptyMap()
        return pm.query(
            QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (b:Body {id: id}) WHERE b.htmlFile IS NOT NULL RETURN {id: b.id, file: b.htmlFile}")
                .bind(mapOf("ids" to messageIds.toList())).transform(Map::class.java),
        ).associate { it["id"] as String to it["file"] as String }
    }

    /** The HTML of these messages is gone from the disk: their bodies are fetched again, their words kept meanwhile. */
    fun forgetHtml(ids: Collection<String>) {
        if (ids.isNotEmpty()) transaction {
            exec("UNWIND \$ids AS id MATCH (b:Body {id: id}) SET b.htmlFile = null", mapOf("ids" to ids.toList()))
            exec("UNWIND \$ids AS id MATCH (m:Message {id: id}) SET m.bodyFetched = null", mapOf("ids" to ids.toList()))
            keepReadsOf(threadsOfMessages(ids))
        }
    }

    /** Every body's id, in order: for building the search index again, a batch at a time by [bodies] ([passIds]). */
    fun bodyIds(): List<String> = passIds("MATCH (b:Body) RETURN b.id")

    /** The id of each listed file's message, in order: beside [bodyIds], as a message that is only a file has no body. */
    fun idsWithFiles(): List<String> = passIds("MATCH (a:Attachment) WHERE a.listed = true RETURN a.messageId")

    /** The ids of the messages whose snippet holds a `<`, or a `&` and a `;` (an entity, #644), in order: see [SnippetRepair]. */
    fun snippetIdsWithBracket(): List<String> = passIds("MATCH (m:Message) WHERE m.snippet CONTAINS '<' OR (m.snippet CONTAINS '&' AND m.snippet CONTAINS ';') RETURN m.id")

    /**
     * The ids of the bodies kept from a text/plain part with a `<` near its start (one that may be HTML, after spaces or
     * a blank line), in order: see [SnippetRepair].
     */
    fun plainBodyIdsStartingWithBracket(): List<String> =
        passIds("MATCH (b:Body) WHERE b.plain = true AND left(b.text, 64) CONTAINS '<' RETURN b.id")

    /** Bodies saved again as they are given (their messages and threads unchanged): see [SnippetRepair]. */
    fun saveBodies(bodies: List<BodyNode>) {
        if (bodies.isNotEmpty()) transaction { gom.saveAll(bodies) }
    }

    /** Messages' snippets set (message id to snippet, null for none), and their threads summarised again. */
    fun setSnippets(snippets: Map<String, String?>) {
        if (snippets.isEmpty()) return
        transaction {
            setOnMessages(snippets.mapValues { (_, s) -> mapOf("snippet" to s) })
            refreshThreads(messages(snippets.keys).map { it.threadId }.toSet(), Changes.Kind.CONTENT)
        }
    }

    /** The attachments of [messageIds], by message, in MIME order. */
    fun attachmentsOf(messageIds: Collection<String>): Map<String, List<AttachmentNode>> {
        if (messageIds.isEmpty()) return emptyMap()
        return pm.query(
            QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (a:Attachment {messageId: id}) RETURN properties(a)")
                .bind(mapOf("ids" to messageIds.toList())).transform(AttachmentNode::class.java),
        ).groupBy { it.messageId }.mapValues { (_, v) -> v.sortedWith(compareBy(PART_ORDER) { it.partId ?: "" }) }
    }

    fun attachment(id: String): AttachmentNode? = pm.query(
        QuerySpecification.withStatement("MATCH (a:Attachment {id: \$id}) RETURN properties(a)")
            .bind(mapOf("id" to id)).transform(AttachmentNode::class.java),
    ).firstOrNull()

    /** The file of an attachment is on disk at [path] (relative to the data directory). */
    fun setFile(id: String, path: String, at: Long = System.currentTimeMillis()) = transaction {
        exec("MATCH (a:Attachment {id: \$id}) SET a.localPath = \$p, a.fetchedAt = \$at, a.failed = null", mapOf("id" to id, "p" to path, "at" to at))
    }

    /** The file of an attachment is gone from the disk, and its thumbnail: as if neither had come. */
    fun forgetFile(id: String) = transaction {
        exec("MATCH (a:Attachment {id: \$id}) SET a.localPath = null, a.thumbPath = null", mapOf("id" to id))
    }

    fun markFileFailed(id: String) = transaction {
        exec("MATCH (a:Attachment {id: \$id}) SET a.failed = true", mapOf("id" to id))
    }

    /** An attachment's thumbnail is on disk at [path] (relative to the data directory). */
    fun setThumb(id: String, path: String) = transaction {
        exec("MATCH (a:Attachment {id: \$id}) SET a.thumbPath = \$p, a.noThumb = null", mapOf("id" to id, "p" to path))
    }

    /** No thumbnail can be made for this attachment (any more, its own gone from the disk): not tried again. */
    fun markNoThumb(id: String) = transaction {
        exec("MATCH (a:Attachment {id: \$id}) SET a.noThumb = true, a.thumbPath = null", mapOf("id" to id))
    }

    /**
     * The ids of the files on disk with no thumbnail tried yet, newest first: the thumbnail backlog ([Thumbs.backlog]),
     * for files kept before thumbnails were made. Every kind of file, so the backlog passes those that can have none too.
     */
    fun thumbsToMake(): List<String> = pm.query(
        QuerySpecification.withStatement(
            "MATCH (a:Attachment) WHERE a.localPath IS NOT NULL AND a.thumbPath IS NULL AND a.noThumb IS NULL RETURN {a: a.id, b: a.at}",
        ).transform(Map::class.java),
    // Ordered here, as [passIds]: read once, not a batch at a time (#298).
    ).sortedWith(compareByDescending<Map<*, *>> { (it["b"] as Number?)?.toLong() ?: Long.MIN_VALUE }.thenBy { it["a"] as String }).map { it["a"] as String }

    /** The attachments of these ids that are still there, in no order. */
    fun attachments(ids: Collection<String>): List<AttachmentNode> = if (ids.isEmpty()) emptyList() else pm.query(
        QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (a:Attachment {id: id}) RETURN properties(a)")
            .bind(mapOf("ids" to ids.toList())).transform(AttachmentNode::class.java),
    )

    /** Attachments of messages since [since] (epoch millis) with no file yet, newest first: what to fetch ahead. */
    fun filesToPreload(account: String, since: Long, limit: Int): List<AttachmentNode> = pm.query(
        QuerySpecification.withStatement(
            """
            MATCH (a:Attachment) WHERE a.account = ${'$'}a AND a.at >= ${'$'}since AND a.localPath IS NULL AND a.failed IS NULL
            RETURN properties(a) ORDER BY a.at DESC LIMIT ${'$'}n
            """.trimIndent(),
        ).bind(mapOf("a" to account, "since" to since, "n" to limit)).transform(AttachmentNode::class.java),
    )

    data class Counts(val messages: Long, val fetched: Long, val unfetchable: Long, val threads: Long, val people: Long, val labels: Long)
    data class ContentCounts(val bodies: Long, val bodyless: Long, val waiting: Long, val attachments: Long, val listed: Long, val files: Long)
    /**
     * What every account shares: people, counted once however many accounts are shown. Not the relationships: nothing
     * shows how many, and counting them read every one of the store's, with both its ends (4.1 million at 300,000 messages, #360).
     */
    data class SharedCounts(val people: Long)
    /** One account's counts for GET /api/sync/status: what is stored, how many threads each place lists, the content. */
    data class StoredCounts(val counts: Counts, val places: Map<String, Long>, val content: ContentCounts)

    // GET /api/sync/status asks for these, and on a mailbox of 20,000 threads a count a query (21 an account, two of
    // them the same for every account) took seconds. Now an account's messages, and its files, are each read in one
    // pass, grouped by the values counted: a sum(CASE …) for each count reads them once too, but took longer on SQLite
    // than a pass each. Each finds the account's nodes by an index on `account`, matched inline (`{account: $a}`).

    fun sharedCounts(): SharedCounts = SharedCounts(
        people = count("MATCH (p:Person) RETURN count(p)", emptyMap()),
    )

    /** Every count of [account] the status shows, with [shared] counted once for every account. */
    fun stored(account: String, shared: SharedCounts = sharedCounts()): StoredCounts {
        val m = messageGroups(account)
        val places = placeCounts(account)
        return StoredCounts(counts(account, m, shared), places, contentCounts(account, m))
    }

    fun counts(account: String): Counts = counts(account, messageGroups(account), sharedCounts())

    private fun counts(account: String, m: List<Map<*, *>>, shared: SharedCounts) = Counts(
        messages = m.total(),
        fetched = m.total { it["f"] == true },
        unfetchable = m.total { it["f"] == false },
        threads = count(THREAD_COUNT, mapOf("a" to account)),
        people = shared.people,
        labels = count(LABEL_COUNT, mapOf("a" to account)),
    )

    fun contentCounts(account: String): ContentCounts = contentCounts(account, messageGroups(account))

    private fun contentCounts(account: String, m: List<Map<*, *>>): ContentCounts {
        val a = groups(ATTACHMENT_GROUPS, account)
        return ContentCounts(
            bodies = m.total { it["b"] == true },
            bodyless = m.total { it["b"] == false },
            waiting = m.total { it["f"] == true && it["b"] == null },
            attachments = a.total(),
            listed = a.total { it["l"] == true },
            files = a.total { it["p"] == true },
        )
    }

    /** How many threads each place lists: a count each, by the index on account and mailbox. */
    fun placeCounts(account: String): Map<String, Long> = Place.entries.associate { p -> p.id to placeCount(account, p) }

    fun placeCount(account: String, place: Place): Long =
        if (listingsKept) spans(account, place).sumOf { it.n } else placeCountScanned(account, place)

    /** [placeCount] from the Thread nodes, every one of the account read: before the listings are kept, and for tests. */
    internal fun placeCountScanned(account: String, place: Place): Long = count(placeCountCypher(place), mapOf("a" to account))

    /** [placeCount], and how many of those are from [at] (epoch millis) or later: the spans after [at]'s, and those of its span counted. */
    fun placeCountTo(account: String, place: Place, at: Long): Pair<Long, Long> {
        if (!listingsKept) return placeCountToScanned(account, place, at)
        val spans = spans(account, place)
        val s = Listings.spanOf(at)
        val within = if (spans.none { it.span == s }) 0 else count(LISTED_FROM, mapOf("a" to account, "p" to place.id, "s" to s, "at" to at))
        return spans.sumOf { it.n } to spans.filter { it.span > s }.sumOf { it.n } + within
    }

    /** [placeCountTo] in one pass of the account's threads: before the listings are kept, and for tests. */
    internal fun placeCountToScanned(account: String, place: Place, at: Long): Pair<Long, Long> {
        val m: List<Map<*, *>> = pm.query(
            QuerySpecification.withStatement("MATCH (t:Thread {account: \$a}) WHERE ${placeWhere(place)} WITH t.lastAt >= \$at AS to, count(t) AS n RETURN {to: to, n: n}")
                .bind(mapOf("a" to account, "at" to at)).transform(Map::class.java),
        )
        return m.total() to m.total { it["to"] == true }
    }

    /** The time [place] lists the first of [ids] at (the newest of them it lists, in any of [accounts]); null: it lists none. */
    fun timeIn(accounts: Collection<String>, place: Place, ids: Collection<String>): Long? = pm.query(
        QuerySpecification.withStatement("UNWIND \$ids AS id MATCH (t:Thread {id: id}) WHERE t.account IN \$a AND ${placeWhere(place)} AND t.lastAt IS NOT NULL RETURN t.lastAt")
            .bind(mapOf("ids" to ids.toList(), "a" to accounts.toList())).transform(Long::class.javaObjectType),
    ).maxOrNull()

    private fun messageGroups(account: String) = groups(MESSAGE_GROUPS, account)

    /** The rows of a grouped count ([MESSAGE_GROUPS], [ATTACHMENT_GROUPS]): the values grouped by, and `n`. */
    private fun groups(cypher: String, account: String): List<Map<*, *>> = pm.query(
        QuerySpecification.withStatement(cypher).bind(mapOf("a" to account)).transform(Map::class.java),
    )

    private fun List<Map<*, *>>.total(where: (Map<*, *>) -> Boolean = { true }): Long =
        filter(where).sumOf { (it["n"] as Number).toLong() }

    internal fun count(cypher: String, params: Map<String, Any?>): Long =
        pm.query(QuerySpecification.withStatement(cypher).bind(params).transform(Long::class.javaObjectType)).firstOrNull() ?: 0

    /** Sets each message's properties, all of them the same ones, by its id ([messageSets]). Call in a transaction. */
    private fun setOnMessages(sets: Map<String, Map<String, Any?>>) = messageSets(sets).forEach { (cypher, params) -> exec(cypher, params) }

    private fun exec(cypher: String, params: Map<String, Any?>) =
        writeTimes.write(params.values.maxOfOrNull { (it as? Collection<*>)?.size ?: 1 } ?: 1) { pm.execute(QuerySpecification.withStatement(cypher.trimIndent()).bind(params)) }

    companion object {
        /**
         * The kinds of node of one account's, each naming it (`account`), that go as it is signed out of ([removeAccount],
         * [eraseLeftovers]). Its tombstones go apart: a sent draft's stays ([forgetTombstonesOf]).
         */
        private val ACCOUNT_NODES = listOf(
            "Message", "Thread", "Label", "Body", "Attachment", "ImapFolder", "Picture", "WebPicture", "Split", "Draft", "DraftCopy", "DraftVersion", "Send",
            "InviteAnswer", "OrganisedEvent", "EventTry", "Listing", "ListingSpan", "ThreadPeople", "Correspondent", "ThreadReads", "AccountReads", "DmarcDomain", "UnbodiedSpan",
        )

        /** Beside the store: the search index and the AI's passages, which keep an account's words too. */
        private val BESIDE = listOf("search.db", Passages.FILE)

        /** [LeftoversErasedNode]'s id. */
        private const val LEFTOVERS = "leftovers-1"

        const val DB = "mail"

        /**
         * The statements that set [sets], properties by message id: one for each group of messages with the same ones null,
         * those nulls written in it. A null anywhere in an UNWIND's rows has Drivine's SQL on SQLite read every node of the
         * label for each row, not find it by its id (drivine-cypher-spec#923): seconds for 100 rows at 20,000 messages (#405).
         */
        internal fun messageSets(sets: Map<String, Map<String, Any?>>): List<Pair<String, Map<String, Any?>>> =
            sets.entries.groupBy { (_, set) -> set.mapValues { it.value == null } }.map { (nulls, some) ->
                val setting = nulls.entries.joinToString { (p, isNull) -> "m.$p = ${if (isNull) "null" else "r.$p"}" }
                // Under "m", which is no property's name.
                "UNWIND \$rows AS r MATCH (m:Message {id: r.m}) SET $setting" to mapOf("rows" to some.map { (id, set) -> set.filterValues { it != null } + ("m" to id) })
            }
        /** The types a calendar part is stored as ([calendarFilesSince], [repliesUnread]). */
        private val CALENDAR_TYPES = listOf("text/calendar", "application/ics", "application/x-ics")

        private const val DEPARTED_KEPT = 5_000

        /** How many spans one read of [unbodied] asks for: a few, as most hold none once the bodies are in. */
        private const val UNBODIED_SPANS_A_READ = 12

        /** The passes over an account's stored mail ([passIds]): messages with a Message-ID ([joinStoredConversations]). */
        internal const val STORED_WITH_MESSAGE_ID = "MATCH (m:Message) WHERE m.account = \$a AND m.messageId IS NOT NULL RETURN m.id"
        /** Messages with a subject, to key ([joinStoredSubjects]). */
        internal const val STORED_WITH_SUBJECT = "MATCH (m:Message) WHERE m.account = \$a AND m.subject IS NOT NULL RETURN m.id"
        /** Keyed messages with their threading headers read and no In-Reply-To: those a subject may join ([joinStoredSubjects]). */
        internal const val STORED_UNTHREADED =
            "MATCH (m:Message) WHERE m.account = \$a AND m.subjectKey IS NOT NULL AND m.idsRead = true AND m.inReplyTo IS NULL RETURN m.id"

        /** Fetched messages with no names kept for their To and Cc, newest first ([unnamed]). */
        internal const val UNNAMED =
            "MATCH (m:Message) WHERE m.account = \$a AND m.fetched = true AND m.toNames IS NULL " +
                "RETURN {id: m.id, p: m.providerId, t: m.toEmails, c: m.ccEmails} ORDER BY m.at DESC LIMIT \$limit"

        /** [threadsPassing], every account's: with the account in it, all its mail would be gone through. */
        internal const val THREADS_PASSING = "UNWIND \$ds AS d MATCH (m:Message {dmarcDomain: d}) RETURN {t: m.threadId, a: m.account}"

        /** [sendersToRead]. */
        internal const val SENDERS_TO_READ = "MATCH (m:Message) WHERE m.account = \$a AND m.dmarcDomain IS NOT NULL AND m.senderRead IS NULL AND m.at >= \$since RETURN properties(m) ORDER BY m.at DESC LIMIT \$limit"

        /** The threads of each conversation in `$ids` that another thread names: `{a: conversation, b: thread}`. */
        internal const val MEMBERS_BY_CONVERSATION = "UNWIND \$ids AS id MATCH (t:Thread {conversation: id}) RETURN {a: id, b: t.id}"
        /** Messages by subject key, each `$rows` row's key within its times: `{k, lo, hi}` ([joinBySubject]). */
        internal const val BY_SUBJECT = "UNWIND \$rows AS r MATCH (m:Message {subjectKey: r.k}) WHERE m.at >= r.lo AND m.at <= r.hi RETURN properties(m)"
        /** The thread whose id each conversation in `$ids` is, when it names none (a conversation by its own id). */
        internal const val MEMBERS_BY_ID = "UNWIND \$ids AS id MATCH (t:Thread {id: id}) WHERE t.conversation IS NULL RETURN {a: id, b: t.id}"

        /** Those of the threads `$ids` with a message not yet fetched ([threadsToCome]). */
        internal const val THREADS_TO_COME = "UNWIND \$ids AS tid MATCH (m:Message {threadId: tid}) WHERE m.fetched IS NULL RETURN DISTINCT m.threadId"

        /** The fetched messages carrying each Message-ID in `$ids`, in any account ([answeredBy]). */
        internal const val BY_MESSAGE_ID = "UNWIND \$ids AS id MATCH (m:Message {messageId: id}) WHERE m.fetched = true RETURN properties(m)"

        /** What a [Held] is made from, of message `m`. */
        private const val HELD = "{id: m.id, p: m.providerId, l: m.labelIds, r: m.inReplyTo, a: m.answersId, f: m.fetched}"

        /** The messages stored under each provider id in `$ids`, in any account ([held]). */
        internal const val HELD_AS = "UNWIND \$ids AS id MATCH (m:Message {providerId: id}) RETURN $HELD"

        /**
         * Whether `m`'s threading headers haven't been read: stored before Mail kept them, or a draft that answers
         * something stored before Mail kept what ([MessageNode.answersId]).
         */
        private const val THREADING_UNREAD = "(m.idsRead IS NULL OR (m.answersId IS NULL AND m.inReplyTo IS NOT NULL AND 'DRAFT' IN m.labelIds))"

        /**
         * [newestMessageIds], [bySender] or anyone's. Each account is its own row (here and in the reads below): an equality
         * goes by the index on account, which `IN` a list doesn't. By sender, each account and sender is its own row, found by the index
         * on both: an `IN` a list goes by none, and read every message of the account (#298).
         */
        internal fun newestMessageIdsCypher(bySender: Boolean) =
            (if (bySender) "UNWIND \$accounts AS account UNWIND \$from AS sender MATCH (m:Message {account: account, fromEmail: sender})"
            else "UNWIND \$accounts AS account MATCH (m:Message {account: account})") +
                " WHERE m.at >= \$since AND m.at < \$until RETURN {a: m.id, b: m.threadId} ORDER BY m.at DESC, m.id DESC LIMIT \$n"

        /** [sentBefore]: by the index on account and sender. */
        internal const val SENT_BEFORE =
            "MATCH (m:Message {account: \$a, fromEmail: \$e}) WHERE m.at < \$b AND NOT 'SPAM' IN coalesce(m.labelIds, []) RETURN count(m)"

        /** [messageIdsBySpan], of some [TimeSpans]: each account and span is its own row, found by the index on both. */
        internal const val MESSAGES_IN_SPANS =
            "UNWIND \$accounts AS account UNWIND \$spans AS span MATCH (m:Message {account: account, timeSpan: span}) " +
                "WHERE m.at >= \$since AND m.at < \$until RETURN {a: m.id, b: m.threadId} ORDER BY m.at DESC, m.id DESC"

        /** [sendersProven]. */
        internal const val SENDERS_PROVEN_IN_SPANS =
            "UNWIND \$spans AS span MATCH (m:Message {account: \$a, timeSpan: span}) " +
                "WHERE m.at >= \$since AND m.senderRead = '${MessageNode.SENDER_STRICTLY}' AND m.dmarcDomain IS NOT NULL AND m.fromEmail IS NOT NULL AND NOT 'SPAM' IN coalesce(m.labelIds, []) RETURN {e: m.fromEmail, d: m.dmarcDomain, at: m.at}"

        private const val WHICH_SENT = "WHERE m.at >= \$since AND m.at < \$until AND 'SENT' IN m.labelIds " +
            "RETURN {id: m.id, subject: m.subject, to: m.toEmails, cc: m.ccEmails, labels: m.labelIds} ORDER BY m.at DESC, m.id DESC"

        private const val TEXTS = "WHERE m.at >= \$since AND m.fetched = true " +
            "RETURN {id: m.id, s: m.subject, f: m.fromEmail, fn: m.fromName, t: m.toEmails, tn: m.toNames, c: m.ccEmails, cn: m.ccNames, r: m.replyToEmails}"

        /** Those of [TEXTS] that are addresses, not names or a subject. */
        private val ADDRESSES_OF_TEXTS = setOf("f", "t", "c", "r")

        /** [misread]'s, of recent mail. */
        internal const val TEXTS_IN_SPANS = "UNWIND \$spans AS span MATCH (m:Message {account: \$a, timeSpan: span}) $TEXTS"

        /** [misread]'s, in a store whose spans aren't kept yet. */
        internal const val TEXTS_SINCE = "MATCH (m:Message {account: \$a}) $TEXTS"

        /** [sentBetween]. */
        internal const val SENT_IN_SPANS = "UNWIND \$accounts AS account UNWIND \$spans AS span MATCH (m:Message {account: account, timeSpan: span}) $WHICH_SENT"

        /** [sentBetween], in a store whose spans aren't kept yet. */
        internal const val SENT_WITHIN = "UNWIND \$accounts AS account MATCH (m:Message {account: account}) $WHICH_SENT"

        private const val WHICH_FILES = "WHERE a.listed = true AND a.at >= \$since AND (a.at < \$until OR (a.at = \$until AND a.id < \$before)) " +
            "RETURN {id: a.id, at: a.at, m: a.messageId, t: a.threadId, name: a.name, type: a.mimeType} ORDER BY a.at DESC, a.id DESC"

        /** [filesBySpan], in a store whose spans aren't kept yet. */
        internal const val NEWEST_FILES = "UNWIND \$accounts AS account MATCH (a:Attachment {account: account}) $WHICH_FILES LIMIT \$n"

        /** [filesBySpan], of some [TimeSpans]. */
        internal const val FILES_IN_SPANS = "UNWIND \$accounts AS account UNWIND \$spans AS span MATCH (a:Attachment {account: account, timeSpan: span}) $WHICH_FILES"

        /** [keepTimeSpans]: an account's messages or files, those of some ids, and the setting of theirs. */
        private val MESSAGE_SPANS = spansOf("Message")
        private val FILE_SPANS = spansOf("Attachment")

        private fun spansOf(label: String): Triple<String, String, String> {
            val rows = "WHERE n.at IS NOT NULL RETURN {id: n.id, at: n.at, s: n.timeSpan}"
            return Triple("MATCH (n:$label {account: \$a}) $rows", "UNWIND \$ids AS id MATCH (n:$label {id: id}) $rows", "UNWIND \$rows AS r MATCH (n:$label {id: r.id}) SET n.timeSpan = r.s")
        }

        /** [messagesToNarrow]. */
        internal const val MESSAGES_TO_NARROW =
            "UNWIND \$ids AS id MATCH (m:Message {id: id}) RETURN {id: m.id, a: m.account, t: m.threadId, at: m.at, e: m.fromEmail, l: m.labelIds}"

        /** [markedThreadIds], by the index on account and the mark (for both, the flag: fewer have it); all those in Spam, by the one on account and mailbox. */
        internal fun markedThreadsCypher(unread: Boolean, flagged: Boolean, trash: Boolean = false, junk: Boolean = false): String {
            val where = listOfNotNull(
                "t.mailbox <> 'spam'".takeIf { !junk },
                "t.mailbox <> 'trash'".takeIf { !junk && !trash },
                "t.flagged = true".takeIf { junk && flagged },
                "t.unread = true".takeIf { unread && (junk || flagged) },
            )
            val by = if (junk) "mailbox: 'spam'" else if (flagged) "flagged: true" else "unread: true"
            return "UNWIND \$accounts AS account MATCH (t:Thread {account: account, $by})${if (where.isEmpty()) "" else where.joinToString(" AND ", " WHERE ")} RETURN t.id ORDER BY t.lastAt DESC, t.id DESC"
        }

        /** Those of some threads with a fetched message in Spam ([settleJunk]). */
        internal const val WITH_SPAM = "UNWIND \$ids AS id MATCH (m:Message {threadId: id}) WHERE m.fetched = true AND 'SPAM' IN coalesce(m.labelIds, []) RETURN m.threadId"

        /** The threads listed elsewhere than Junk that hold something in Spam, by the account's Spam label ([keepJunkApart]). */
        internal const val SPAM_AMONG_MAIL = "UNWIND \$ids AS l MATCH (m:Message)-[:LABELLED]->(:Label {id: l}) MATCH (t:Thread {id: m.threadId}) WHERE t.mailbox <> 'spam' AND NOT 'TRASH' IN m.labelIds RETURN t.id"

        /** The junk parts an older Mail worked out again, by the split it took each for ([keepJunkApart]). */
        internal const val JUNK_AS_SPLIT = "UNWIND \$ids AS s MATCH (t:Thread {split: s}) RETURN t.id"

        /** An account's threads that rules over Quiet may move, by the index on account and mailbox ([applyQuietRules]). */
        internal const val SORTED_BY_QUIET = "MATCH (t:Thread {account: \$a, mailbox: 'inbox'}) WHERE t.quiet IS NOT NULL OR t.keptBy IS NOT NULL RETURN {id: t.id, q: t.quiet, k: t.keptBy}"
        /** What says whether the threads `$ids` are in Quiet, as [messagesOf] reads them. */
        internal const val MESSAGES_TO_SORT = "UNWIND \$ids AS tid MATCH (m:Message {threadId: tid}) WHERE m.fetched = true RETURN {id: m.id, t: m.threadId, at: m.at, l: m.labelIds, e: m.fromEmail, s: m.subject}"
        /** [keptIn]. */
        internal const val KEPT_BY_RULES = "MATCH (t:Thread {account: \$a, mailbox: 'inbox'}) WHERE t.keptBy IS NOT NULL RETURN {id: t.id, k: t.keptBy}"
        /** [inInbox]. */
        internal const val IN_INBOX = "UNWIND \$ids AS id MATCH (t:Thread {id: id}) WHERE t.mailbox = 'inbox' AND t.quiet IS NULL RETURN {id: t.id}"

        /** [messageIdsIn]. */
        internal const val MESSAGE_IDS_IN = "UNWIND \$ids AS tid MATCH (m:Message {threadId: tid}) RETURN m.id"

        /** [heardFrom]. */
        internal const val HEARD_FROM =
            "MATCH (m:Message {account: \$a}) WHERE m.fromEmail IS NOT NULL " +
                "WITH m.fromEmail AS e, m.fromName AS n, m.labelIds AS l, count(m) AS c, max(m.at) AS t RETURN {e: e, n: n, l: l, c: c, t: t}"

        /** Whether a message with [labels] is one the user sent; [WRITTEN_TO] says the same in Cypher. */
        fun isSent(labels: Collection<String>) = Gmail.SENT in labels && Gmail.DRAFT !in labels && Gmail.SPAM !in labels

        /** [writtenTo]. */
        internal const val WRITTEN_TO =
            "MATCH (m:Message {account: \$a})-[:TO|CC]->(p:Person) WHERE 'SENT' IN coalesce(m.labelIds, []) " +
                "AND NOT 'DRAFT' IN coalesce(m.labelIds, []) AND NOT 'SPAM' IN coalesce(m.labelIds, []) " +
                "WITH p.email AS e, p.name AS n, count(m) AS c, max(m.at) AS t RETURN {e: e, n: n, c: c, t: t}"

        /** What a message calls those it went to, by address ([MessageNode.toNames] beside `toEmails`, then Cc's): one it gives by address alone is left out, and a list whose names aren't one for each address, which could give someone another's. */
        fun givenNames(to: List<String>, toNames: List<String>, cc: List<String>, ccNames: List<String>): Map<String, String> =
            listOf(cc to ccNames, to to toNames).filter { (emails, names) -> emails.size == names.size }.flatMap { (emails, names) -> emails.zip(names) }.filter { (e, n) -> n.isNotBlank() && !n.trim().equals(e, ignoreCase = true) }.toMap()

        /** An account's sent messages to each of the people `$ids` ([namesGiven]), by the relationships' index on their end; what is sent is as [WRITTEN_TO] says. */
        internal const val SENT_TO_PEOPLE =
            "UNWIND \$ids AS id MATCH (p:Person {id: id})<-[:TO|CC]-(m:Message) WHERE m.account = \$a AND 'SENT' IN coalesce(m.labelIds, []) " +
                "AND NOT 'DRAFT' IN coalesce(m.labelIds, []) AND NOT 'SPAM' IN coalesce(m.labelIds, []) RETURN {m: m.id, e: p.id}"
        /** What the messages `$ids` call those they went to. */
        internal const val NAMES_IN_MESSAGES = "UNWIND \$ids AS id MATCH (m:Message {id: id}) RETURN {m: m.id, at: m.at, t: m.toEmails, tn: m.toNames, c: m.ccEmails, cn: m.ccNames}"

        /** The people of the threads `$ids` ([keepPeopleOf]). */
        internal const val PEOPLE_OF_THREADS = "UNWIND \$ids AS id MATCH (p:ThreadPeople {id: id}) RETURN properties(p)"
        /** What [keepPeopleOf] reads of the messages of the threads `$ids`, by the index on thread: every one, fetched or not, as [heardFrom] does. */
        internal const val MESSAGES_FOR_PEOPLE =
            "UNWIND \$ids AS tid MATCH (m:Message {threadId: tid}) RETURN {id: m.id, t: m.threadId, a: m.account, e: m.fromEmail, n: m.fromName, l: m.labelIds, at: m.at}"
        /** The addresses of each message `$ids`'s To and Cc relationships, one row each, as [WRITTEN_TO] counts them. */
        internal const val SENT_TO = "UNWIND \$ids AS id MATCH (m:Message {id: id})-[:TO|CC]->(p:Person) RETURN {m: m.id, e: p.email}"
        /** An account's mail from one sender, by the index on account and sender ([recount]). */
        internal const val HEARD_OF =
            "MATCH (m:Message {account: \$a, fromEmail: \$e}) RETURN {id: m.id, t: m.threadId, a: m.account, e: m.fromEmail, n: m.fromName, l: m.labelIds, at: m.at}"
        /** An account's mail to one address, one row for each To and Cc relationship: from the person, by the relationships' index on their end. */
        internal const val WRITTEN_OF =
            "MATCH (p:Person {id: \$e})<-[:TO|CC]-(m:Message) WHERE m.account = \$a RETURN {id: m.id, t: m.threadId, a: m.account, e: m.fromEmail, n: m.fromName, l: m.labelIds, at: m.at}"
        internal const val CORRESPONDENTS_BY_ID = "UNWIND \$ids AS id MATCH (c:Correspondent {id: id}) RETURN properties(c)"
        /** An account's correspondents, by the index on account ([checkPeople]). */
        internal const val CORRESPONDENTS = "MATCH (c:Correspondent {account: \$a}) RETURN properties(c)"
        /** [CORRESPONDENTS] as rows: what Compose's suggestions read ([correspondents]). */
        internal const val CORRESPONDENT_ROWS = "MATCH (c:Correspondent {account: \$a}) RETURN {e: c.email, h: c.heard, w: c.written, l: c.writtenLast}"
        /** Of people, those with a name. */
        internal const val PERSON_NAMED = "UNWIND \$ids AS id MATCH (p:Person {id: id}) WHERE p.name IS NOT NULL RETURN p.id"
        /** What each message naming one person calls whom: [renamePeople]. */
        internal const val PERSON_IN = "MATCH (p:Person {id: \$id})-[e]-(m:Message) WHERE type(e) IN ['SENT', 'TO', 'CC'] " +
            "RETURN {at: m.at, f: m.fromEmail, fn: m.fromName, te: m.toEmails, tn: m.toNames, ce: m.ccEmails, cn: m.ccNames}"
        /** The names of the people `$ids`. */
        internal const val PERSON_NAMES = "UNWIND \$ids AS id MATCH (p:Person {id: id}) RETURN {e: p.id, n: p.name}"
        /** An account's threads' people, by the index on account ([checkPeople]). */
        internal const val PEOPLE_OF_ACCOUNT = "MATCH (p:ThreadPeople {account: \$a}) RETURN {id: p.id, h: p.heard, w: p.written}"
        /** What a [Reads.Message] is made from, of message `m`. */
        private const val READS_MESSAGE = "{id: m.id, t: m.threadId, a: m.account, f: m.fetched, b: m.bodyFetched, at: m.at, l: m.labelIds, r: m.idsRead, " +
            "i: m.messageId, irt: m.inReplyTo, refs: m.references, ans: m.answersId, d: m.dmarcDomain, us: m.unbodiedSpan, tu: m.threadingUnread}"
        /** Every message of each thread `$ids`, by the index on thread, for its reads ([keepReadsOf]). */
        internal const val MESSAGES_FOR_READS = "UNWIND \$ids AS tid MATCH (m:Message {threadId: tid}) RETURN $READS_MESSAGE"
        /** What [checkReads] reads of an account's messages, by the index on account: what [MESSAGES_FOR_READS] reads of a thread's. */
        internal const val MESSAGES_OF_ACCOUNT_FOR_READS = "MATCH (m:Message {account: \$a}) RETURN $READS_MESSAGE"
        internal const val THREAD_READS_BY_ID = "UNWIND \$ids AS id MATCH (r:ThreadReads {id: id}) RETURN properties(r)"
        internal const val THREAD_READS_OF_ACCOUNT = "MATCH (r:ThreadReads {account: \$a}) RETURN {id: r.id, h: r.headersRead, u: r.unlinked, d: r.dmarcDomains}"
        internal const val READ_THREADS_OF_ACCOUNT = "MATCH (r:ThreadReads {account: \$a}) WHERE r.headersRead = true RETURN count(r)"
        internal const val UNLINKED_THREADS_OF_ACCOUNT = "MATCH (r:ThreadReads {account: \$a}) WHERE r.unlinked = true RETURN count(r)"
        internal const val DMARC_DOMAINS_BY_ID = "UNWIND \$ids AS id MATCH (d:DmarcDomain {id: id}) RETURN properties(d)"
        /** An account's DMARC domains ([dmarcDomains]), by the index on account. */
        internal const val DMARC_DOMAINS_OF_ACCOUNT = "MATCH (d:DmarcDomain {account: \$a}) RETURN {d: d.domain, n: d.n}"
        internal const val CONVERSATIONS_OF_THREADS = "UNWIND \$ids AS id MATCH (t:Thread {id: id}) RETURN {id: t.id, c: t.conversation, k: t.inConversation}"
        /** What [checkReads] reads of an account's threads, by the index on account. */
        internal const val THREADS_FOR_READS = "MATCH (t:Thread {account: \$a}) RETURN {id: t.id, c: t.conversation, k: t.inConversation, m: t.mailbox, s: t.inSent}"
        /** An account's threads in a conversation with others ([threadingComparison]), by the index on account and [ThreadNode.inConversation]. */
        internal const val IN_CONVERSATION = "MATCH (t:Thread {account: \$a, inConversation: true}) RETURN {a: t.id, b: t.conversation}"
        internal const val UNBODIED_SPANS = "MATCH (s:UnbodiedSpan {account: \$a}) RETURN s.span"
        internal const val UNBODIED_IN_SPAN = "MATCH (m:Message {account: \$a, unbodiedSpan: \$s}) RETURN count(m)"
        /**
         * The unbodied messages of an account in each span of `$spans`, newest first ([unbodied]): each span an equality on
         * account and span. A flag a Mail from before them left on a message whose body is in is skipped, till the start's
         * check: the content fetch, which skips it unstored, would be given it again and again.
         */
        internal const val UNBODIED_IN = "UNWIND \$spans AS s MATCH (m:Message {account: \$a, unbodiedSpan: s}) WHERE m.fetched = true AND m.bodyFetched IS NULL " +
            "RETURN properties(m) ORDER BY m.at DESC LIMIT \$limit"
        /**
         * An account's messages waiting for their threading headers ([threadingUnread]), by the index on account and flag. A
         * flag a Mail from before them left on a message whose headers it read is skipped, till the start's check: read from
         * the server again, and counted as left, it would keep the comparison of threads waiting ([Reads]).
         */
        internal const val THREADING_UNREAD_KEPT = "MATCH (m:Message {account: \$a, threadingUnread: true}) WHERE m.fetched = true AND $THREADING_UNREAD " +
            "RETURN properties(m) ORDER BY m.listOrder LIMIT \$limit"
        internal const val THREADING_UNREAD_COUNT = "MATCH (m:Message {account: \$a, threadingUnread: true}) WHERE m.fetched = true AND $THREADING_UNREAD RETURN count(m)"
        /** What [checkPeople] reads of an account's messages, by the index on account: what [MESSAGES_FOR_PEOPLE] reads of a thread's. */
        internal const val MESSAGES_OF_ACCOUNT =
            "MATCH (m:Message {account: \$a}) RETURN {id: m.id, t: m.threadId, a: m.account, e: m.fromEmail, n: m.fromName, l: m.labelIds, at: m.at}"
        /** [Heard] in the order of address, then name (none first). */
        private val HEARD_ORDER = compareBy<Heard> { it.email }.thenBy(nullsFirst()) { it.name }

        /** An account's threads in the mailbox, and its labels: each by the index on account. */
        internal const val THREAD_COUNT = "MATCH (t:Thread {account: \$a}) WHERE t.mailbox IS NOT NULL RETURN count(t)"
        internal const val LABEL_COUNT = "MATCH (l:Label {account: \$a}) RETURN count(l)"

        /** The listings of the threads `$ids` ([relist]), by the index on thread. */
        internal const val LISTINGS_OF_THREADS = "UNWIND \$ids AS id MATCH (l:Listing {thread: id}) RETURN properties(l)"
        /** An account's place's spans ([ListingSpanNode]), by the index on account and place. */
        internal const val LISTING_SPANS = "MATCH (s:ListingSpan {account: \$a, place: \$p}) RETURN properties(s)"
        /** The listings of an account's place in each span of `$spans`: each span its own row, an equality on all three. */
        internal const val LISTINGS_IN = "UNWIND \$spans AS s MATCH (l:Listing {account: \$a, place: \$p, span: s}) RETURN properties(l)"
        /** Every listing of an account's place, by the index on account, place and span ([checkListings]). */
        internal const val LISTINGS_OF_PLACE = "MATCH (l:Listing {account: \$a, place: \$p}) RETURN {id: l.id, thread: l.thread, span: l.span, lastAt: l.lastAt}"
        /** What an account's summarised threads' listings are made from ([Listings.of]), for [checkListings]: by the index on account. */
        internal const val THREADS_TO_LIST = "MATCH (t:Thread {account: \$a}) WHERE t.mailbox IS NOT NULL " +
            "RETURN {id: t.id, mailbox: t.mailbox, quiet: t.quiet, flagged: t.flagged, " +
            "inSent: t.inSent, inDrafts: t.inDrafts, hasAttachments: t.hasAttachments, lastAt: t.lastAt}"
        /** How many listings one span holds. */
        internal const val LISTED_IN_SPAN = "MATCH (l:Listing {account: \$a, place: \$p, span: \$s}) RETURN count(l)"
        /** How many listings of one span are from `$at` on. */
        internal const val LISTED_FROM = "MATCH (l:Listing {account: \$a, place: \$p, span: \$s}) WHERE l.lastAt >= \$at RETURN count(l)"

        /** How many of an account's threads [place] lists. */
        internal fun placeCountCypher(place: Place) = "MATCH (t:Thread {account: \$a}) WHERE ${placeWhere(place)} RETURN count(t)"

        /** An account's messages, counted by whether each is fetched (`f`) and has its body (`b`), in one pass. */
        internal const val MESSAGE_GROUPS =
            "MATCH (m:Message {account: \$a}) WITH m.fetched AS f, m.bodyFetched AS b, count(m) AS n RETURN {f: f, b: b, n: n}"
        /**
         * An account's files, counted by whether each is listed (`l`) and on disk (`p`), in one pass. Files saved
         * before attachments named their account are not counted.
         */
        internal const val ATTACHMENT_GROUPS =
            "MATCH (a:Attachment {account: \$a}) WITH a.listed AS l, a.localPath IS NOT NULL AS p, count(a) AS n RETURN {l: l, p: p, n: n}"

        /** MIME part ids (`0`, `0.1`, `0.10`) in tree order, not as strings sort. */
        val PART_ORDER: Comparator<String> = Comparator { a, b ->
            val x = a.split('.').map { it.toIntOrNull() ?: 0 }
            val y = b.split('.').map { it.toIntOrNull() ?: 0 }
            for (i in 0 until minOf(x.size, y.size)) if (x[i] != y[i]) return@Comparator x[i].compareTo(y[i])
            x.size.compareTo(y.size)
        }
        fun labelId(account: String, providerId: String) = "$account:l:$providerId"
    }
}

fun MessageNode.facts() = MessageFacts(
    id = id,
    at = at ?: 0,
    labelIds = labelIds.orEmpty().toSet(),
    subject = subject,
    fromEmail = fromEmail,
    fromName = fromName,
    toEmails = toEmails.orEmpty(),
    snippet = snippet,
    hasAttachments = hasAttachments == true,
)

/** How threads from headers differ from Gmail's threads in one account: see [MailStore.threadingComparison]. */
data class ThreadingComparison(val threads: Int, val joined: Int, val unlinked: Int)

/** A Message-ID as compared, from the server or the store ([Headers.utf8]): without its angle brackets and spaces, in lower case. */
fun bareMessageId(id: String): String = Headers.utf8(id).trim().removePrefix("<").removeSuffix(">").trim().lowercase()
