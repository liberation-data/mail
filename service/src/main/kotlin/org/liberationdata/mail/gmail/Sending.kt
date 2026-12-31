package org.liberationdata.mail.gmail

import org.liberationdata.mail.drafts.ServerDraftLocks
import org.liberationdata.mail.store.DraftCopyNode
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.SendNode
import org.liberationdata.mail.sync.SyncProblem
import java.time.Duration

/** What Compose sends: the fields as typed, the body as the editor gives both forms. */
data class SendRequest(
    val to: String,
    val cc: String? = null,
    /**
     * Who it goes to unseen (#254): never in a header that anyone it goes to gets. How each provider is given them, and
     * which copy in Sent keeps them, is said at [OutgoingMessage.bcc].
     */
    val bcc: String? = null,
    val subject: String,
    val text: String,
    val html: String,
    /** For a reply: the store id of the message it answers (`<account>:m:<id>`). */
    val inReplyTo: String? = null,
    /**
     * Made by Compose when Send is first pressed, the same on every retry of that message: [OnceOutbox] sends a
     * message once however often it is asked, and the message carries a Message-ID made from it, and through Gmail, which
     * gives it another, the id itself ([Outgoing.SEND_ID]).
     */
    val sendId: String? = null,
    /**
     * Compose has asked for this message before: when this service knows nothing of it, [OnceOutbox] looks for it in
     * Sent before sending, so an earlier try that went isn't sent again.
     */
    val retry: Boolean = false,
    /**
     * The person was told that an earlier try may have gone and wasn't found ([SendUncertainException.looked]), and
     * asked for it to be sent all the same. Means nothing for a message in any other state.
     */
    val anyway: Boolean = false,
    /** The address to send from, one of the accounts signed in; none: a reply's own account, else the first. */
    val account: String? = null,
    /**
     * The address it says it is from, when that isn't its account's own (#275): an alias of the account's, or someone
     * else's it may send as ([org.liberationdata.mail.accounts.Accounts.sendsFrom]), lower case. The account is still what sends it.
     */
    val fromAddress: String? = null,
    /** The draft it was written in (#42): forgotten once the message has been sent, and kept if it wasn't. */
    val draft: String? = null,
    /** The files on it, in order, by the ids Mail keeps them under ([org.liberationdata.mail.store.OutgoingFiles]). */
    val attachments: List<String> = emptyList(),
    /** An answer to an invitation (#227): the service writes the message ([org.liberationdata.mail.invites.Invites.reply]). */
    val invite: org.liberationdata.mail.invites.InviteChoice? = null,
    /** The iTIP reply's or request's calendar part ([Outgoing]): made by the service for [invite] or [event], never taken from the page. */
    val calendar: String? = null,
    /** A new meeting to invite To to (#238): the service writes the message and its REQUEST ([org.liberationdata.mail.invites.Organised.plan]). */
    val event: org.liberationdata.mail.invites.NewEvent? = null,
    /** [event] changes this event sent from Mail (#241), as the page had it: the guests it had and To, now, are told. */
    val change: org.liberationdata.mail.invites.EventVersion? = null,
    /** Cancels this event sent from Mail (#241): the service writes the message, to its guests. */
    val cancel: org.liberationdata.mail.invites.EventVersion? = null,
    /** The calendar part's METHOD, as its Content-Type says it: REPLY, REQUEST or CANCEL. Made by the service, never the page's. */
    val calendarMethod: String? = null,
    /** The calendar part goes as invite.ics too, as Google's invitations carry it. Made by the service, never the page's. */
    val calendarFile: Boolean = false,
)

/** A request that can't be sent as it is: the message says what to fix, for the person. */
class SendRefusedException(message: String) : IllegalArgumentException(message)

/**
 * A send that surely didn't go (the server couldn't be reached, or turned the message down before taking it): the
 * message says so in words for the person, never in the server's own (which can quote what was sent). [turnedDown]: the
 * server was reached and wouldn't take this message; another may go.
 */
class NotSentException(message: String, val turnedDown: Boolean = false) : java.io.IOException(message)

/**
 * Whether [e] is about the one message that was tried, so another can be tried at once (#628): turned down, or looked for and not found.
 * Not when nothing goes just now (no connection, a sign-in that ended, a limit), where each would be waited for in turn.
 */
internal fun ofThisMessage(e: Throwable): Boolean = when (e) {
    // Sent again after a lost answer, and that failed: by why it did.
    is SendUncertainException -> e.looked && e.cause?.let(::ofThisMessage) ?: true
    is SendRefusedException -> true
    is NotSentException -> e.turnedDown
    is GmailException -> e.status in 400..499 && SyncProblem.of(e) == SyncProblem.FAILED
    else -> false
}

/**
 * Why a try didn't go, from what it threw ([e]), with no full stop, for when an earlier try may have: without "nothing
 * was sent", which is true of this try only, and would be read as of both.
 */
internal fun whyNotSent(e: Exception, service: String): String = (e as? NotSentException ?: e as? SendRefusedException)?.message?.trimEnd('.')
    ?.removePrefix("Nothing was sent: ")?.replace(Regex("(, so|;) nothing was sent"), "") ?: "$service didn't take it"

/** Who a message goes to: the To, Cc and Bcc fields as typed, read ([SendRequest.recipients]). */
data class Recipients(val to: List<Address>, val cc: List<Address>, val bcc: List<Address> = emptyList()) {
    /** Everyone it goes to, each once: the envelope's recipients. */
    val everyone: List<Address> get() = (to + cc + bcc).distinctBy { it.email.lowercase() }
}

/**
 * The To, Cc and Bcc of [this], each address checked, with someone to send to in any of them (#248, #254): refused in
 * words naming the field and the entry that isn't an address. Every outbox reads them here, before anything else is
 * asked of its provider.
 */
fun SendRequest.recipients(): Recipients =
    addressed().also { if (it.to.isEmpty() && it.cc.isEmpty() && it.bcc.isEmpty()) throw SendRefusedException("Add someone to send this to, in To, Cc or Bcc.") }

/**
 * Refuses, in words, the first of [emails] that can't go into a header as it is ([Addresses.whole]): a control character
 * pasted raw (NUL, U+0085), or half of a letter (#776). After [recipients], so a misread one is said as misread.
 */
fun unsendable(emails: List<String>) {
    emails.firstOrNull { !Addresses.whole(it) }?.let {
        throw SendRefusedException("The address ${it.filterNot(Char::isISOControl)} has a character Mail can't send, so nothing was sent. Type it again.")
    }
}

/**
 * The To, Cc and Bcc of [this], each address checked as [recipients] checks them, perhaps no one: for an invitation,
 * whose guests are its To, and which says in its own words that it has no one to invite. [toNamed] is what the refusal
 * calls the To field: "Guests" for an invitation, which has no To (#245).
 */
fun SendRequest.addressed(toNamed: String = "To"): Recipients {
    fun misread(which: String, email: String): Nothing =
        throw SendRefusedException("$which has an address whose letters Mail read wrongly, so nothing was sent: ${email.filterNot(Char::isISOControl)}. Type it again, or open the message it is from and reply once more.")
    fun read(field: String, which: String): List<Address> = try {
        Addresses.parse(field)
    } catch (e: IllegalArgumentException) {
        val entry = e.message?.substringAfter(": ")
        // Misread letters may hold a mark that doesn't show (a soft hyphen, of the byte 0xAD), which makes it no address (#776): said as misread, as it is.
        entry?.let { Headers.mailbox(it, copied = true) }?.takeIf { Misread.looksSo(it.email) }?.let { misread(which, it.email) }
        entry?.let(Addresses::whyNot)?.let { throw SendRefusedException("$which has an address Mail can't send to, so nothing was sent: “$entry” $it") }
        throw SendRefusedException("$which has something that isn't an email address: $entry")
    }.onEach {
        // From mail stored before its letters were read right (#599), or a draft or suggestion made from it.
        if (Misread.looksSo(it.email)) misread(which, it.email)
    }
    return Recipients(read(to, toNamed), cc?.let { read(it, "Cc") }.orEmpty(), bcc?.let { read(it, "Bcc") }.orEmpty())
}

/**
 * The message [this] asks for, as every outbox sends it: from [from] (the address and the name it goes out under),
 * to [recipients], a reply carrying the answered message's Message-ID ([inReplyTo]) and its [references], and its
 * own Message-ID, [messageId]: made from the send id and the account's own address ([Outgoing.messageIdFor]), whatever
 * address it is from, as a look for it later has only those.
 */
fun SendRequest.message(
    from: Address,
    recipients: Recipients,
    inReplyTo: String? = null,
    references: List<String> = emptyList(),
    messageId: String?,
    files: List<OutgoingFile> = emptyList(),
): OutgoingMessage = OutgoingMessage(
    from = from,
    to = recipients.to,
    cc = recipients.cc,
    bcc = recipients.bcc,
    subject = subject,
    text = text,
    html = html,
    inReplyTo = inReplyTo,
    references = references,
    messageId = messageId,
    files = files,
    calendar = calendar,
    calendarMethod = calendarMethod ?: "REPLY",
    calendarFile = calendarFile,
)

/** The files [SendRequest.attachments] names, as they are kept; refused in words ([SendRefusedException]) when one isn't there as it was. */
typealias FilesOf = (ids: List<String>) -> List<OutgoingFile>

/** For an outbox given no files to send: a message that names some is refused, never sent without them. */
internal val NO_FILES: FilesOf = { ids -> if (ids.isEmpty()) emptyList() else throw SendRefusedException("This Mail service has no files to send, so nothing was sent.") }

/** How long a send may take beyond a text's, for its files. */
object SendTime {
    /** As slow as 1 Mbit a second up, a poor line's; four minutes at most, as the app waits five for a send with files (app-protocol.cjs). */
    fun forFiles(files: List<OutgoingFile>): Duration =
        forBytes(files.sumOf { WrittenMail.encodedSize(it.size) })

    /** [forFiles], of what they come to in the message. */
    fun forBytes(bytes: Long): Duration = Duration.ofMillis(minOf(bytes / 125, MOST.toMillis()))

    private val MOST: Duration = Duration.ofMinutes(4)
}

/** [bytes] in words: "25.0 MB". */
internal fun megabytes(bytes: Long): String = "%.1f MB".format(java.util.Locale.ROOT, bytes / 1024.0 / 1024.0)

/** A hash of what [this] hands over when sent from [account], its files included: a later try says whether the person has changed it since. */
fun SendRequest.digest(account: String): String = SendNode.digestOf(sendId.orEmpty(), account, to, cc.orEmpty(), subject, html, attachments, bcc.orEmpty(), fromAddress)

/** What [this] says, sent from [account], as a draft of its own: [id], never sent, in no window. [threadId]: the conversation it answers, if it is still here. */
fun SendRequest.asDraft(id: String, account: String, threadId: String? = null): DraftNode = DraftNode(
    id = id, rev = 1, account = account, kind = if (inReplyTo != null) "reply" else "new", route = if (inReplyTo != null) "reply:${threadId.orEmpty()}" else "new",
    threadId = threadId, inReplyTo = inReplyTo, to = to, cc = cc.orEmpty(), bcc = bcc.orEmpty(), subject = subject, html = html, attachments = attachments, open = false, modifiedAt = System.currentTimeMillis(),
    fromAddress = fromAddress,
)

/** Sends mail as an account. An interface so the API can be tested without Gmail. */
fun interface Outbox {
    /**
     * Gives the sent message's provider id. Throws [SendRefusedException], [SendUncertainException],
     * [SendTooSlowException], [NotSentException] or another IOException.
     */
    fun send(account: String, request: SendRequest): String

    /** [send], saying too whether the message had gone before this request: one that only finds an earlier try's. */
    fun deliver(account: String, request: SendRequest): Delivered = Delivered(send(account, request))

    /** The most bytes of files a message from [account] may have, before they are written as mail; null: not known, or no limit said. */
    fun filesLimit(account: String): Long? = null

    /** [account]'s own addresses, its aliases among them where the provider says: whose invitations it may answer (#227). */
    fun addresses(account: String): Set<String> = setOf(Ids.emailOf(account).lowercase())
}

/**
 * A message that went: its provider id; [already] when an earlier try sent it, not the request answered, and [edited] when
 * what that try sent isn't what the request says, or isn't known to be: these words haven't gone.
 */
data class Delivered(val id: String, val already: Boolean = false, val edited: Boolean = false)

/**
 * Sends through Gmail as [account]'s address, with its display name from Gmail's send-as settings (a read). A reply
 * goes in the answered message's Gmail thread, with In-Reply-To and References from its headers (as they were, if it has
 * been deleted for good), so it stays in the conversation in Gmail and in everyone else's mail app. [sent] is told
 * after each send (to sync sooner).
 */
class GmailOutbox(
    private val gmail: GmailClient,
    private val store: MailStore,
    private val sent: () -> Unit = {},
    /**
     * How long a send may take here, reads included: well inside the 60 s the desktop app waits for its answer
     * (app-protocol.cjs), so a send that is slow (Gmail backing off, a slow read of the answered message) never
     * goes after Compose has said it may not have, where "check Sent" would find nothing and it would go twice. One
     * with files has longer, by their size ([SendTime]), and the app waits for it.
     */
    private val within: Duration = Duration.ofSeconds(45),
    /** The name set in Mail for an address, if any: it comes before Gmail's own. */
    private val nameFor: (String) -> String? = { null },
    /** Told as a message is about to go. */
    private val outcomes: OnceOutbox.Outcomes = OnceOutbox.Outcomes(),
    private val filesOf: FilesOf = NO_FILES,
) : Outbox {
    @Volatile private var name: Pair<String, String?>? = null

    override fun filesLimit(account: String): Long = FILE_LIMIT

    @Volatile private var aliases: Pair<Long, Set<String>>? = null

    /** The account's address and its send-as aliases, read from Gmail at most every 10 minutes; its address alone if that read fails. */
    override fun addresses(account: String): Set<String> {
        val own = Ids.emailOf(account).lowercase()
        aliases?.takeIf { System.nanoTime() - it.first < Duration.ofMinutes(10).toNanos() }?.let { return it.second + own }
        val found = runCatching { gmail.sendAsEmails().toSet() }.getOrElse { return setOf(own) }
        aliases = System.nanoTime() to found
        return found + own
    }

    override fun send(account: String, request: SendRequest): String {
        val started = System.nanoTime()
        val acct = store.account(account) ?: throw SendRefusedException("This account isn't set up yet.")
        val recipients = request.recipients()
        unsendable(listOf(request.fromAddress ?: acct.email) + recipients.everyone.map { it.email })
        val files = filesOf(request.attachments)
        val total = files.sumOf { it.size }
        if (total > FILE_LIMIT) throw SendRefusedException("The files are ${megabytes(total)} together, and Gmail takes ${megabytes(FILE_LIMIT)} at most, so nothing was sent. Remove one, or send it another way.")
        val deadline = started + (within + SendTime.forFiles(files)).toNanos()
        val reply = request.inReplyTo?.let { id ->
            val m = store.answered(account, id, request.draft?.let(store::draft))
                ?: throw SendRefusedException("The message this replies to isn't in this account.")
            m.providerId?.let { gmail.replyHeaders(it, deadline) }
                // Deleted for good: as it was here. Its thread only while it holds something else: Gmail refuses one that is gone.
                ?: m.messageId?.let { ReplyHeaders(it, m.references, m.thread?.takeIf { t -> store.holdsProviderThread(account, t, besides = id) }) }
                ?: throw SendRefusedException("The message this replies to is gone from Gmail.")
        }
        // From an address with no name anywhere, Gmail puts the account's own.
        val from = request.fromAddress ?: acct.email
        val message = request.message(
            from = Address(from, nameFor(from) ?: displayName(from, deadline)),
            recipients = recipients,
            inReplyTo = reply?.messageId,
            references = reply?.references.orEmpty(),
            messageId = request.sendId?.let { Outgoing.messageIdFor(it, acct.email) },
            files = files,
        ).copy(sendId = request.sendId)
        // Kept first, whichever way it goes: from here it may have gone, and a restart must know (#102).
        outcomes.leaving(account, request)
        val mail = Outgoing.written(message)
        val id = sendCopy(account, request, mail, reply?.threadId, deadline) ?: gmail.send(mail, reply?.threadId, deadline)
        sent()
        return id
    }

    /**
     * Sends the copy of [request]'s draft in [account]'s Drafts (#43) with drafts.send, as [mail] (the message as sending builds
     * it), so Gmail removes the copy as it sends: it is unlinked, so there is nothing to remove after. Null, nothing sent, when it
     * has no copy there, the copy was changed elsewhere (it is the server's now: left alone and unlinked), the copy is
     * gone (404), or the uploader is busy with it past a few seconds: the caller sends with messages.send, and a copy
     * still linked is removed after, its draft gone. Under the account's draft lock, so no upload crosses it.
     */
    private fun sendCopy(account: String, request: SendRequest, mail: WrittenMail, threadId: String?, deadline: Long): String? {
        val draft = request.draft ?: return null
        if (store.draftCopy(draft, account)?.serverId == null) return null
        val lock = ServerDraftLocks.of(account)
        if (!lock.tryLock(DRAFT_LOCK_WAIT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) return null
        try {
            val d = store.draft(draft) ?: return null
            val c = store.draftCopy(draft, account) ?: return null
            val copy = c.serverId ?: return null
            // Not kept (the disk full, say), it goes as any draft's copy does, once the draft is gone.
            // One taken from another app is noted as changed or gone there: should this send fail, the next asks about it (#347).
            fun unlink(now: String?) = runCatching {
                store.transaction {
                    if (d.adopted == DraftNode.TAKEN) store.noteAdopted(draft, if (now != null) DraftNode.CHANGED else DraftNode.GONE, now)
                    store.updateDraftCopy(c) { it.unlinked() }
                }
            }
            val now = runCatching { gmail.draftMessage(copy, deadline) }.getOrElse { return null }
            if (now != c.serverMessage) {
                unlink(now)
                return null
            }
            val id = try {
                gmail.sendDraft(copy, mail, threadId, deadline)
            } catch (e: GmailException) {
                if (e.status != 404) throw e
                unlink(null)
                return null
            }
            // Gmail removed the copy as it sent it; what was sent needs no copy again, words changed meanwhile do.
            val changed = request.digest(account) != d.sendDigest(request.sendId.orEmpty(), account)
            runCatching { store.updateDraftCopy(c) { it.unlinked(if (changed) DraftCopyNode.NONE else d.rev) } }
            return id
        } finally {
            lock.unlock()
        }
    }

    companion object {
        /** The most Gmail takes of files on one message, as its help says (25 MB in all); within its API's 35 MB for a whole message once they are base64. */
        const val FILE_LIMIT = 25L * 1024 * 1024

        /** How long a send waits for the uploader to finish with its draft before it sends without the copy. */
        val DRAFT_LOCK_WAIT: java.time.Duration = java.time.Duration.ofSeconds(5)

        /** How long Sent is looked through for an earlier try: inside [OnceOutbox]'s 10 s, so that a send can still follow. */
        val LOOK_FOR: Duration = Duration.ofSeconds(8)

        /** How far a message's time may be from what this computer noted, beyond what [GmailClient.findSent] knows of the clocks. */
        val CLOCKS: Duration = Duration.ofHours(1)
    }

    /**
     * Looks for an earlier try of [request] from [account], made at [since] (epoch millis) or after, in Gmail's Sent
     * ([GmailClient.findSent]); not found there, whether its draft's copy has gone from Drafts, as drafts.send has it.
     */
    fun findSent(account: String, request: SendRequest, since: Long): Look {
        val email = store.account(account)?.email ?: return Look(whole = false)
        val sendId = request.sendId ?: return Look(whole = false)
        val deadline = System.nanoTime() + LOOK_FOR.toNanos()
        val look = gmail.findSent(sendId, Outgoing.messageIdFor(sendId, email), since - CLOCKS.toMillis(), deadline)
        val copy = request.draft?.takeIf { look.id == null }?.let { store.draftCopy(it, account) }?.serverId ?: return look
        // Not answered, it says nothing.
        return look.copy(copyGone = runCatching { gmail.draftMessage(copy, deadline) == null }.getOrDefault(false))
    }

    /** The name Gmail sends as for [email], read once; none if Gmail has none, and then the address alone shows. */
    private fun displayName(email: String, deadline: Long): String? {
        name?.takeIf { it.first == email }?.let { return it.second }
        // A failed read isn't kept: the next send asks again.
        val found = runCatching { gmail.sendAsName(email, deadline) }.getOrElse { return null }
        name = email to found
        return found
    }
}

/**
 * Sends each message once, however often it is asked: the guard against sending twice, which timeouts alone can't
 * give, since the app, its proxy and Gmail each give up on their own clocks. A request is known by its
 * [SendRequest.sendId], whichever account it goes from (one without an id isn't guarded). How far each got is kept in the store ([Outcomes],
 * [SendNode]), so a restart of the service, however sudden, changes none of this:
 *  - The first request for a message sends it.
 *  - A request while that send is still going waits for its outcome ([wait]), and doesn't send.
 *  - A request after it was sent gives the sent message's id again, and says if what went isn't what it says ([Delivered.edited]).
 *  - One that surely didn't go (refused, too slow, Gmail said no, or Mail stopped before handing it over) is sent.
 *  - One whose answer was lost ([SendUncertainException], or Mail stopped as it was handed over) is looked for in Sent
 *    ([find]); found, it was sent; not found, Mail still can't know (iCloud Mail files nothing in Sent itself, and Gmail's
 *    list may lag), and it stays uncertain: never sent blind, only when the person, told so, asks for it
 *    ([SendRequest.anyway]).
 *  - A lookup that fails leaves it uncertain: it is never told as surely not sent. With the sign-in ended it asks to
 *    sign in again.
 * A [SendRequest.retry] of which nothing is kept (it never reached the service, or is from before this was kept) is
 * looked for first ([find]), since Send was first pressed if that is known, else in the last [KEEP]. It is sent only when
 * it is known when Send was first pressed, as a try since then would be kept, and all of that was looked through and nothing
 * says it went ([Look.clear]). Otherwise it is one that may have gone, as above.
 */
class OnceOutbox(
    private val inner: Outbox,
    /** Looks in Sent for an earlier try of a message, made at `since` (epoch millis) or after. */
    private val find: (account: String, request: SendRequest, since: Long) -> Look,
    private val wait: java.time.Duration = java.time.Duration.ofSeconds(45),
    /**
     * How soon after it was asked for a send must start: waiting for an earlier try and a lookup in Gmail come
     * before the send's own 45 s ([GmailOutbox]), and together they must end inside the 60 s the app waits.
     */
    private val startWithin: java.time.Duration = java.time.Duration.ofSeconds(10),
    private val keep: java.time.Duration = KEEP,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Whom [find] asks, for the words when it can't be asked: Gmail, or the IMAP account's service. */
    private val service: String = "Gmail",
    /** Given by [org.liberationdata.mail.accounts.Accounts], and to [inner], which says when a message leaves. */
    private val outcomes: Outcomes = Outcomes(),
) : Outbox {
    companion object {
        /** How long how a send went is kept, its draft gone; and how far back a try is looked for when no time of it is known. */
        val KEEP: java.time.Duration = java.time.Duration.ofDays(30)
    }

    /** What went: its provider id, and a hash of what it said ([SendNode.digest]). */
    internal class Gone(val id: String, val digest: String?)

    internal class Attempt(val outcome: java.util.concurrent.CompletableFuture<Gone>, val at: Long)

    /**
     * How each message's send went, by its account and send id: in [store], written before the moment it matters, so it
     * outlives the service, and in memory, so it outlives signing out. [attempts] are this run's, going or gone, by send id.
     */
    class Outcomes(private val store: MailStore? = null, private val clock: () -> Long = System::currentTimeMillis) {
        internal val attempts = java.util.concurrent.ConcurrentHashMap<String, Attempt>()
        private val memory = java.util.concurrent.ConcurrentHashMap<String, SendNode>()

        /** The messages whose copy in Sent the outbox that sent them is making now. */
        private val filing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** The messages an outbox that makes their copies in Sent itself is sending now, not yet taken by the server (#574). */
        private val handing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** Sends [request] from [account] with [send], which makes its copy in Sent itself: it is [handing] until [taken]. */
        fun <T> handing(account: String, request: SendRequest, send: () -> T): T {
            val id = SendNode.idOf(account, request.sendId ?: return send())
            handing += id
            try {
                return send()
            } finally {
                handing -= id
            }
        }

        /** How many messages from [account] are being sent, not yet taken by the server: their copies in Sent aren't begun on. */
        fun handing(account: String): Int = handing.count { it.startsWith(SendNode.idOf(account, "")) }

        /**
         * What is kept of the message [sendId]; null: nothing. The furthest it got from any account, [account]'s first: From
         * can be changed in one that may have gone. Not read (the store failing), nothing may be taken from that.
         */
        internal fun known(account: String, sendId: String): SendNode? = try {
            (store?.sends(sendId).orEmpty() + memory.values.filter { it.sendId == sendId })
                .sortedBy { it.account != account }.maxByOrNull { if (it.went) 2 else if (it.state == SendNode.LEFT) 1 else 0 }
        } catch (e: Exception) {
            throw SendUncertainException("Mail couldn't read its store on this computer", e)
        }

        /**
         * Whether an earlier try of [request] may have gone, or did, so it can't be told as not sent, though it can't be
         * sent now from [account] (null: none is signed in to). One going now may go yet. A retry of which nothing is kept may have (signing out
         * forgets); a first try surely hasn't, which is kept.
         */
        fun mayHaveGone(account: String?, request: SendRequest): Boolean = attempts.containsKey(request.sendId.orEmpty()) || try {
            val known = known(account.orEmpty(), request.sendId.orEmpty())
            if (known == null && !request.retry && account != null) notGone(account, request)
            if (known == null) request.retry else known.state != SendNode.BEGUN
        } catch (_: Exception) {
            true
        }

        /** When Send was first pressed on [request], epoch millis: no try of it was made before, and any since is kept. Null: not known. */
        internal fun pressed(request: SendRequest): Long? =
            runCatching { request.draft?.let { store?.draft(it) } }.getOrNull()?.takeIf { it.sendId == request.sendId }?.pressedAt

        private fun keep(account: String, request: SendRequest, state: String, id: String? = null, digest: String? = request.digest(account), since: Long? = null, wentFrom: String? = null) {
            val sendId = request.sendId ?: return
            val node = SendNode(SendNode.idOf(account, sendId), account, sendId, state, request.draft, id, clock(), digest, request.attachments.takeIf { it.isNotEmpty() }, since, wentFrom,
                calendar = request.calendar.takeIf { state == SendNode.SENT }, calendarMethod = request.calendarMethod.takeIf { state == SendNode.SENT })
            val message = if (state == SendNode.SENT) request.asDraft(node.id, account) else null
            try {
                store?.saveSend(node, message)
            } catch (e: Exception) {
                // That it went is known to the store all the same, and written once it can be ([MailStore.writeUnwritten]).
                if (!node.went) throw e
            }
            // Not only in the store: that keeps nothing for an account signed out of meanwhile.
            memory[node.id] = node
        }

        /** [request] surely hasn't gone: it is about to be tried, or was turned down. */
        internal fun notGone(account: String, request: SendRequest) {
            // Not kept (the disk full, say), [leaving] stops it, or the message is asked about once too often: never sent twice.
            runCatching { keep(account, request, SendNode.BEGUN) }
        }

        /**
         * [request] is about to be handed over: from now on it may have gone. Told by the outbox that sends it, just
         * before. Throws [NotSentException] when that can't be kept: sent all the same, a restart could send it again.
         */
        fun leaving(account: String, request: SendRequest) {
            try {
                val kept = known(account, request.sendId.orEmpty())
                // Its own earlier try, or one kept in its name, or in another's since it was signed out of ([forget]).
                val before = kept?.takeIf { (it.account == account || it.wentFrom == account) && it.state == SendNode.LEFT }
                // Nothing kept of an earlier try, which may have gone too: looked for as far back as that one.
                val first = if (kept == null && request.retry) pressed(request) ?: (clock() - KEEP.toMillis()) else clock()
                val digest = request.digest(account)
                keep(account, request, SendNode.LEFT, digest = if (before == null || before.digest == digest) digest else SendNode.SEVERAL, since = before?.since ?: before?.at ?: first, wentFrom = before?.wentFrom?.takeIf { it != account })
            } catch (e: Exception) {
                throw NotSentException("Nothing was sent: Mail couldn't write to its store on this computer. Check that its disk has room, then try again.")
            }
            store?.flushToDisk()
        }

        /**
         * The server took [request], as [id] if that is known; [filed] when nothing is left to do, else the outbox makes
         * its copy in Sent now, and says [stoppedFiling] after. Never throws: it went, whatever can be kept of that
         * (not written, [leaving]'s state stays in the store until it can be: [MailStore.writeUnwritten]). [digest]: of what went, when that was an earlier try.
         */
        fun taken(account: String, request: SendRequest, id: String? = null, filed: Boolean = true, digest: String? = request.digest(account)) {
            if (!filed) request.sendId?.let { filing += SendNode.idOf(account, it) }
            runCatching { keep(account, request, if (filed) SendNode.FILED else SendNode.SENT, id, digest) }
            // Only now: at every moment it is one or the other.
            request.sendId?.let { handing -= SendNode.idOf(account, it) }
        }

        /** [request]'s outbox has made its copy in Sent, or given up: one not made is left to [toFile]. */
        fun stoppedFiling(account: String, request: SendRequest) {
            request.sendId?.let { filing -= SendNode.idOf(account, it) }
        }

        /** The copy in Sent of [sent], one of [toFile], is made now, and [stoppedFiling] said after; false: another is making it. */
        fun startFiling(sent: SendNode): Boolean = filing.add(sent.id)

        fun stoppedFiling(sent: SendNode) {
            filing -= sent.id
        }

        /** Whether a copy in Sent of a message from [account] is being made. */
        fun isFiling(account: String): Boolean = filing.any { it.startsWith(SendNode.idOf(account, "")) }

        /** [request]'s outbox has sent it, as [id]: kept, unless it said more of it itself. Never throws. */
        internal fun sent(account: String, request: SendRequest, id: String) {
            if (runCatching { known(account, request.sendId!!)?.went }.getOrNull() != true) taken(account, request, id)
        }

        /** The messages from [account] that went and whose copy in Sent isn't made, nor being made. */
        fun toFile(account: String): List<SendNode> = notFiled(account).filter { it.id !in filing }

        /** The messages from [account] that went and whose copy isn't in Sent yet, one being made counted. */
        fun notFiled(account: String): List<SendNode> {
            store?.writeUnwritten()
            return (store?.sendsToFile() ?: memory.values.filter { it.state == SendNode.SENT }).filter { it.account == account }
        }

        internal fun prune(before: Long) {
            attempts.entries.removeIf { it.value.at < before }
            memory.values.removeIf { it.at < before }
            store?.writeUnwritten()
            runCatching { store?.pruneSends(before) }
        }

        /**
         * Signed out of [account]: nothing of its sends stays in the store ([MailStore.removeAccount]). The window's Outbox
         * can still hold one, for when it is signed in to again, so how far each got is remembered until Mail stops. One that
         * may have gone, and whose draft goes from another account now (From changed in Edit), is kept as that one's: its
         * draft stays, and sent from there it is asked about still. So it is in the name of any other account a try of it was
         * only turned down from (an invitation has no draft): what is kept of that says it surely hasn't gone (#516).
         */
        fun forget(account: String) {
            val store = store ?: return
            for (s in runCatching { store.sendsOf(account) }.getOrDefault(emptyList())) runCatching {
                memory.putIfAbsent(s.id, s)
                if (s.state == SendNode.BEGUN) return@runCatching
                val kept = store.sends(s.sendId).associateBy { it.account }
                for (other in kept.keys + setOfNotNull(s.draft?.let(store::draft)?.account) - account) {
                    if ((kept[other]?.state ?: SendNode.BEGUN) != SendNode.BEGUN) continue
                    store.saveSend(s.copy(id = SendNode.idOf(other, s.sendId), account = other, state = if (s.went) SendNode.FILED else SendNode.LEFT, wentFrom = s.wentFrom ?: account, calendar = null, calendarMethod = null))
                }
            }
        }
    }

    private val attempts = outcomes.attempts

    /** [Outcomes.mayHaveGone]. */
    fun mayHaveGone(account: String?, request: SendRequest): Boolean = outcomes.mayHaveGone(account, request)

    override fun filesLimit(account: String): Long? = inner.filesLimit(account)
    override fun addresses(account: String): Set<String> = inner.addresses(account)

    override fun send(account: String, request: SendRequest): String = deliver(account, request).id

    override fun deliver(account: String, request: SendRequest): Delivered = deliver(account, request, clock())

    private fun deliver(account: String, request: SendRequest, asked: Long): Delivered {
        val sendId = request.sendId ?: return inner.deliver(account, request)
        val now = clock()
        outcomes.prune(now - keep.toMillis())
        val mine = Attempt(java.util.concurrent.CompletableFuture(), now)
        val earlier = attempts.putIfAbsent(sendId, mine) ?: return first(mine, account, sendId, request, asked)
        val done = earlier.outcome.isDone
        val gone = try {
            earlier.outcome.get(wait.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            throw SendUncertainException("it is still being sent")
        } catch (_: java.util.concurrent.ExecutionException) {
            // That try is over, and what it left is kept: this request goes by it. Being sent anyway was asked of that try.
            return deliver(account, request.copy(anyway = false), asked)
        }
        // Changed while that try was going, these words didn't go with it.
        val edited = gone.digest != request.digest(account)
        return Delivered(gone.id, already = done || edited, edited = edited)
    }

    private fun first(mine: Attempt, account: String, sendId: String, request: SendRequest, asked: Long): Delivered {
        var sending = false
        // An earlier try may have gone: it was handed over, or nothing is kept of it and looking for it didn't settle that.
        var lost = false
        var from = account
        var look = Look()
        var why = "The connection was lost, or Mail stopped, as it was being sent"
        return try {
            val known = outcomes.known(account, sendId)
            from = known?.wentFrom ?: known?.account ?: account
            lost = known?.state == SendNode.LEFT
            if (lost || (known == null && request.retry)) {
                look = lookFor(account, request, known?.let { it.since ?: it.at } ?: outcomes.pressed(request) ?: (clock() - keep.toMillis()))
                look.id?.let { outcomes.taken(account, request, it, digest = known?.digest) }
                // Not there isn't enough by itself: the list of Sent may lag, and iCloud Mail files nothing there. A draft whose
                // Send was first pressed in this store is, as a try of it would be kept.
                if (known == null && look.id == null && !(look.clear && outcomes.pressed(request) != null)) {
                    lost = true
                    why = "Mail keeps nothing of an earlier try, which may have gone"
                }
            }
            val found = if (known?.went == true) known.providerId ?: Outgoing.messageIdFor(sendId, Ids.emailOf(from)) else look.id
            val id = found ?: run {
                if (lost && !request.anyway) throw SendUncertainException("$why. ${notFound(account, from, look)}", looked = true)
                // Too late to start: it could still be going after the app has stopped waiting. Nothing was sent.
                if (clock() - asked > startWithin.toMillis()) throw SendTooSlowException()
                // One that may have gone already stays so, whatever becomes of this try.
                if (!lost) outcomes.notGone(account, request)
                sending = true
                inner.send(account, request)
            }
            if (sending) outcomes.sent(account, request, id)
            val digest = request.digest(account)
            val went = if (found != null) known?.digest else digest
            mine.outcome.complete(Gone(id, went))
            Delivered(id, already = found != null, edited = went != digest)
        } catch (e: Exception) {
            // A failed lookup says nothing new; a send that surely failed may be tried again.
            if (sending && !lost) if (e is SendUncertainException) runCatching { outcomes.leaving(account, request) } else outcomes.notGone(account, request)
            val told = if (lost && e !is SendUncertainException) stillLost(e, notFound(account, from, look)) else e
            attempts.remove(sendId, mine)
            mine.outcome.completeExceptionally(told)
            throw told
        }
    }

    /** This try surely didn't go, for [e], but an earlier one may have: never told as not sent. */
    private fun stillLost(e: Exception, notFound: String): SendUncertainException {
        val why = whyNotSent(e, service)
        return SendUncertainException("The first try's answer was lost, and sending it again didn't work. $why. $notFound", e, looked = true)
    }

    /** What looking for a try made [from] an account says: only [account]'s own Sent was looked in. */
    private fun notFound(account: String, from: String, look: Look) =
        if (from != account) "It may have gone from ${Ids.emailOf(from)}: look in that account's Sent"
        else (if (look.whole) "Mail didn't find it in Sent, which doesn't prove it didn't go: look there first" else "It wasn't found, but Mail couldn't look through all of Sent: look there first") +
            if (look.copyGone) ". Its copy has gone from Drafts, as happens when a message is sent, so it probably went" else ""

    /** [find], with a failure to ask the provider told as uncertain: it says nothing about whether the message went. */
    private fun lookFor(account: String, request: SendRequest, since: Long): Look = try {
        find(account, request, since)
    } catch (e: Exception) {
        if (SyncProblem.of(e) != SyncProblem.SIGN_IN) throw SendUncertainException("$service couldn't be asked just now", e)
        throw SendUncertainException("to look for it, Mail needs you to sign in to ${Ids.emailOf(account)} again in Settings › Accounts", e)
    }
}
