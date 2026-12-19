package org.liberationdata.mail.gmail

import org.liberationdata.mail.drafts.ServerDraftLocks
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.sync.SyncProblem

/** What Compose sends: the fields as typed, the body as the editor gives both forms. */
data class SendRequest(
    val to: String,
    val cc: String? = null,
    val subject: String,
    val text: String,
    val html: String,
    /** For a reply: the store id of the message it answers (`<account>:m:<id>`). */
    val inReplyTo: String? = null,
    /**
     * Made by Compose when Send is first pressed, the same on every retry of that message: [OnceOutbox] sends a
     * message once however often it is asked, and the message carries a Message-ID made from it.
     */
    val sendId: String? = null,
    /**
     * Compose has asked for this message before: when this service has no outcome for it (restarted since, or a
     * day has passed), [OnceOutbox] looks for it in Gmail before sending, so an earlier try that went isn't sent again.
     */
    val retry: Boolean = false,
    /** The address to send from, one of the accounts signed in; none: a reply's own account, else the first. */
    val account: String? = null,
    /** The draft it was written in (#42): forgotten once the message has been sent, and kept if it wasn't. */
    val draft: String? = null,
)

/** A request that can't be sent as it is: the message says what to fix, for the person. */
class SendRefusedException(message: String) : IllegalArgumentException(message)

/**
 * A send that surely didn't go (the server couldn't be reached, or turned the message down before taking it): the
 * message says so in words for the person, never in the server's own (which can quote what was sent).
 */
class NotSentException(message: String) : java.io.IOException(message)

/** Who a message goes to: the To and Cc fields as typed, read ([SendRequest.recipients]). */
data class Recipients(val to: List<Address>, val cc: List<Address>)

/**
 * The To and Cc of [this], each address checked, with someone to send to: refused in words naming the field and the
 * entry that isn't an address. Every outbox reads them here, before anything else is asked of its provider.
 */
fun SendRequest.recipients(): Recipients {
    fun read(field: String, which: String): List<Address> = try {
        Addresses.parse(field)
    } catch (e: IllegalArgumentException) {
        throw SendRefusedException("$which has something that isn't an email address: ${e.message?.substringAfter(": ")}")
    }
    val to = read(to, "To")
    val cc = cc?.let { read(it, "Cc") }.orEmpty()
    if (to.isEmpty() && cc.isEmpty()) throw SendRefusedException("Add someone to send this to.")
    return Recipients(to, cc)
}

/**
 * The message [this] asks for, as every outbox sends it: from [from] (the address and the name it goes out under),
 * to [recipients], a reply carrying the answered message's Message-ID ([inReplyTo]) and its [references], and its
 * own Message-ID made from the send id ([Outgoing.messageIdFor]) unless [messageId] gives one.
 */
fun SendRequest.message(
    from: Address,
    recipients: Recipients,
    inReplyTo: String? = null,
    references: List<String> = emptyList(),
    messageId: String? = sendId?.let { Outgoing.messageIdFor(it, from.email) },
): OutgoingMessage = OutgoingMessage(
    from = from,
    to = recipients.to,
    cc = recipients.cc,
    subject = subject,
    text = text,
    html = html,
    inReplyTo = inReplyTo,
    references = references,
    messageId = messageId,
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
}

/** A message that went: its provider id; [already] when an earlier try sent it, not the request answered. */
data class Delivered(val id: String, val already: Boolean = false)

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
     * goes after Compose has said it may not have, where "check Sent" would find nothing and it would go twice.
     */
    private val within: java.time.Duration = java.time.Duration.ofSeconds(45),
    /** The name set in Mail for an address, if any: it comes before Gmail's own. */
    private val nameFor: (String) -> String? = { null },
) : Outbox {
    @Volatile private var name: Pair<String, String?>? = null

    override fun send(account: String, request: SendRequest): String {
        val deadline = System.nanoTime() + within.toNanos()
        val acct = store.account(account) ?: throw SendRefusedException("This account isn't set up yet.")
        val recipients = request.recipients()
        val reply = request.inReplyTo?.let { id ->
            val m = store.answered(account, id, request.draft?.let(store::draft))
                ?: throw SendRefusedException("The message this replies to isn't in this account.")
            m.providerId?.let { gmail.replyHeaders(it) }
                // Deleted for good: as it was here. Its thread only while it holds something else: Gmail refuses one that is gone.
                ?: m.messageId?.let { ReplyHeaders(it, m.references, m.thread?.takeIf { t -> store.holdsProviderThread(account, t, besides = id) }) }
                ?: throw SendRefusedException("The message this replies to is gone from Gmail.")
        }
        val message = request.message(
            from = Address(acct.email, nameFor(acct.email) ?: displayName(acct.email)),
            recipients = recipients,
            inReplyTo = reply?.messageId,
            references = reply?.references.orEmpty(),
        )
        val raw = Outgoing.raw(message)
        val id = request.draft?.let { sendCopy(account, it, raw, reply?.threadId, deadline) } ?: gmail.send(raw, reply?.threadId, deadline)
        sent()
        return id
    }

    /**
     * Sends draft [draft]'s copy in [account]'s Drafts (#43) with drafts.send, as [raw] (the message as sending builds
     * it), so Gmail removes the copy as it sends: it is unlinked, so there is nothing to remove after. Null, nothing sent, when it
     * has no copy there, the copy was changed elsewhere (it is the server's now: left alone and unlinked), the copy is
     * gone (404), or the uploader is busy with it past a few seconds: the caller sends with messages.send, and a copy
     * still linked is removed after, its draft gone. Under the account's draft lock, so no upload crosses it.
     */
    private fun sendCopy(account: String, draft: String, raw: String, threadId: String?, deadline: Long): String? {
        if (store.draftCopy(draft, account)?.serverId == null) return null
        val lock = ServerDraftLocks.of(account)
        if (!lock.tryLock(DRAFT_LOCK_WAIT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) return null
        try {
            val d = store.draft(draft) ?: return null
            val c = store.draftCopy(draft, account) ?: return null
            val copy = c.serverId ?: return null
            val unlink = { store.updateDraftCopy(c) { it.unlinked() } }
            val now = runCatching { gmail.draftMessage(copy) }.getOrElse { return null }
            if (now != c.serverMessage) {
                unlink()
                return null
            }
            val id = try {
                gmail.sendDraft(copy, raw, threadId, deadline)
            } catch (e: GmailException) {
                if (e.status != 404) throw e
                unlink()
                return null
            }
            // Gmail removed the copy as it sent it; what was sent needs no copy again.
            runCatching { store.updateDraftCopy(c) { it.unlinked(d.rev) } }
            return id
        } finally {
            lock.unlock()
        }
    }

    companion object {
        /** How long a send waits for the uploader to finish with its draft before it sends without the copy. */
        val DRAFT_LOCK_WAIT: java.time.Duration = java.time.Duration.ofSeconds(5)
    }

    /** The id of the message sent with [sendId] from [account], if Gmail has it (a search, a read); else null. */
    fun findSent(account: String, sendId: String): String? {
        val email = store.account(account)?.email ?: return null
        return gmail.findByMessageId(Outgoing.messageIdFor(sendId, email))
    }

    /** The name Gmail sends as for [email], read once; none if Gmail has none, and then the address alone shows. */
    private fun displayName(email: String): String? {
        name?.takeIf { it.first == email }?.let { return it.second }
        // A failed read isn't kept: the next send asks again.
        val found = runCatching { gmail.sendAsName(email) }.getOrElse { return null }
        name = email to found
        return found
    }
}

/**
 * Sends each message once, however often it is asked: the guard against sending twice, which timeouts alone can't
 * give, since the app, its proxy and Gmail each give up on their own clocks. A request is known by its account and
 * [SendRequest.sendId] (one without an id isn't guarded).
 *  - The first request for a message sends it.
 *  - A request while that send is still going waits for its outcome ([wait]), and doesn't send.
 *  - A request after it was sent gives the sent message's id again.
 *  - After a send that surely failed (refused, too slow, Gmail said no), it may be sent again.
 *  - After a send whose answer was lost ([SendUncertainException]), it is looked for by its Message-ID ([find]: in
 *    Gmail, or an IMAP account's Sent folder); found, it was sent; not found, Mail still can't know, and it stays
 *    uncertain: never sent blind.
 *  - A lookup that fails leaves it uncertain: it is never told as surely not sent. With the sign-in ended it asks to
 *    sign in again; only when every try is known here not to have gone ([notSent]) is the send left to say so itself.
 * Outcomes are kept for a day, in memory ([outcomes]): a restart of the service forgets them. A [SendRequest.retry] with no
 * outcome kept is looked for first ([find]), and sent only when it isn't found: a guard as good as that search by
 * Message-ID, which in Gmail may lag a just-sent message or miss one whose Message-ID Gmail replaced.
 */
class OnceOutbox(
    private val inner: Outbox,
    private val find: (account: String, sendId: String) -> String?,
    private val wait: java.time.Duration = java.time.Duration.ofSeconds(45),
    /**
     * How soon after it was asked for a send must start: waiting for an earlier try and a lookup in Gmail come
     * before the send's own 45 s ([GmailOutbox]), and together they must end inside the 60 s the app waits.
     */
    private val startWithin: java.time.Duration = java.time.Duration.ofSeconds(10),
    private val keep: java.time.Duration = java.time.Duration.ofDays(1),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Whom [find] asks, for the words when it can't be asked: Gmail, or the IMAP account's service. */
    private val service: String = "Gmail",
    /** Given by [org.liberationdata.mail.accounts.Accounts], so that signing in again (a new outbox) forgets no lost answer. */
    outcomes: Outcomes = Outcomes(),
) : Outbox {
    internal class Attempt(val outcome: java.util.concurrent.CompletableFuture<String>, val at: Long)

    /** How each message's tries went, by its account and send id. */
    class Outcomes {
        internal val attempts = java.util.concurrent.ConcurrentHashMap<String, Attempt>()

        /** The messages whose every try is known not to have gone: tried first here (or looked for first), and surely failed. */
        internal val notSent: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    }

    private val attempts = outcomes.attempts
    private val notSent = outcomes.notSent

    override fun send(account: String, request: SendRequest): String = deliver(account, request).id

    override fun deliver(account: String, request: SendRequest): Delivered = deliver(account, request, clock())

    private fun deliver(account: String, request: SendRequest, asked: Long): Delivered {
        val sendId = request.sendId ?: return inner.deliver(account, request)
        val key = "$account\u0000$sendId"
        val now = clock()
        attempts.entries.removeIf { now - it.value.at > keep.toMillis() }
        val mine = Attempt(java.util.concurrent.CompletableFuture(), now)
        val earlier = attempts.putIfAbsent(key, mine) ?: return first(key, mine, account, sendId, request, asked)
        val gone = earlier.outcome.isDone
        val id = try {
            earlier.outcome.get(wait.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            throw SendUncertainException("it is still being sent")
        } catch (e: java.util.concurrent.ExecutionException) {
            when (val cause = e.cause) {
                // The answer was lost: Gmail is the only one who knows.
                is SendUncertainException -> return look(account, sendId)?.let { Delivered(it, already = true) } ?: throw cause
                // It surely wasn't sent, and that outcome is gone: this request may send it.
                else -> return deliver(account, request, asked)
            }
        }
        return Delivered(id, already = gone)
    }

    private fun first(key: String, mine: Attempt, account: String, sendId: String, request: SendRequest, asked: Long): Delivered {
        var sending = false
        return try {
            val found = if (request.retry) look(account, sendId, knownNotSent = key in notSent) else null
            val id = found ?: run {
                // Too late to start: it could still be going after the app has stopped waiting. Nothing was sent.
                if (clock() - asked > startWithin.toMillis()) throw SendTooSlowException()
                sending = true
                inner.send(account, request)
            }
            notSent -= key
            mine.outcome.complete(id)
            Delivered(id, already = found != null)
        } catch (e: Exception) {
            // Only a send's lost answer is kept; anything else (a failed lookup included) sent nothing here, so a retry may.
            val lost = sending && e is SendUncertainException
            if (lost) notSent -= key else if (sending) notSent += key
            if (!lost) attempts.remove(key, mine)
            mine.outcome.completeExceptionally(e)
            throw e
        }
    }

    /** [find], with a failure to ask the provider told as uncertain: it says nothing about whether the message went. */
    private fun look(account: String, sendId: String, knownNotSent: Boolean = false): String? = try {
        find(account, sendId)
    } catch (e: Exception) {
        if (SyncProblem.of(e) != SyncProblem.SIGN_IN) throw SendUncertainException("$service couldn't be asked just now", e)
        if (!knownNotSent) throw SendUncertainException("to look for it, Mail needs you to sign in to ${Ids.emailOf(account)} again in Settings › Accounts", e)
        null
    }
}
