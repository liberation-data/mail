package org.liberationdata.mail.drafts

import org.liberationdata.mail.gmail.ParsedMessage
import org.liberationdata.mail.gmail.WrittenMail
import org.liberationdata.mail.store.MessageNode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/*
 * A draft's copy in its account's own Drafts (#43): Gmail's drafts, or an IMAP server's Drafts folder. The store's
 * Draft is the source of truth; [DraftUploader] makes the copy follow it through the account's [DraftServer].
 */

/**
 * A copy in an account's Drafts, as Mail knows it: [id] is Gmail's draft id or the IMAP copy's provider id
 * (`drafts.<UIDVALIDITY>.<UID>`), null while it is being made; [message] Gmail's message id of the copy (none for
 * IMAP); [messageId] the Message-ID header the copy carries.
 */
data class CopyHandle(val id: String?, val message: String?, val messageId: String)

/**
 * What the server holds under a copy's handle now. Only [CHANGED] and [SENT] are evidence that the draft was finished
 * elsewhere (rule 3 may remove an unchanged draft here for them); [MISSING] never is.
 */
enum class CopyState {
    /** The copy as Mail last made it. */
    SAME,

    /** Another version is in its place: Gmail's draft has another message; IMAP's UID is gone (same UIDVALIDITY), and a message with its Message-ID is at a higher one. */
    CHANGED,

    /** Gone, and sent elsewhere: a message carrying its Message-ID is in Sent (Gmail: the draft is gone; IMAP: its UID, under the same UIDVALIDITY). */
    SENT,

    /**
     * Not where Mail left it, and nothing says why: deleted elsewhere, or (IMAP) the folder renamed, another chosen as
     * Drafts, the UIDVALIDITY changed. The draft here is kept.
     */
    MISSING,
}

/** A draft as its copy is written: the message, its files read from the disk as it goes, and for Gmail the thread of the conversation it answers. */
class CopyMessage(val mail: WrittenMail, val threadId: String?) {
    /** All of it at once (RFC 5322), for one without files. */
    val rfc5322: ByteArray get() = mail.bytes()
}

/** The account's sign-in was turned down (or withdrawn): nothing more is uploaded until it is signed in to again. */
class DraftSignInRefused(message: String) : Exception(message)

/** The server won't take a copy as large as this one, with its files: not tried again with the same files while Mail runs. */
class CopyTooLarge : Exception("too large")

/** The account has no Drafts folder Mail can find: its drafts stay on this computer only. */
class NoDraftsFolder : Exception("no Drafts folder")

/**
 * One account's Drafts. Calls go to the server and may throw: an IOException or a MessagingException (tried again
 * later; a ConnectException when nothing was sent, no connection made), [DraftSignInRefused], [NoDraftsFolder]. None of them is told what a draft says beyond the copy's bytes.
 */
interface DraftServer {
    /** What the person knows it as, for words shown: "Gmail". */
    val service: String get() = "the account"

    /** The most bytes of files a copy may carry; 0: none can (Microsoft, for now); null: the server doesn't say, and may refuse one ([CopyTooLarge]). */
    val filesLimit: Long? get() = 0

    /** Whether [h] (with an [CopyHandle.id]) is still the copy Mail made. */
    fun state(h: CopyHandle): CopyState

    /** The copy carrying [messageId], if the server has one: a copy whose making's answer was lost. */
    fun find(messageId: String): CopyHandle?

    /** Makes a copy of [m], which carries [messageId]. */
    fun create(m: CopyMessage, messageId: String): CopyHandle

    /** Puts [m] (carrying [h]'s Message-ID) in place of the copy [h]: the new copy's handle. */
    fun replace(h: CopyHandle, m: CopyMessage): CopyHandle

    /** Whether a new version is a message beside the copy until that is removed: each then says which it is, for [unanswered]. */
    val versionsApart: Boolean get() = false

    /**
     * Settles a [replace] of copy [h] with [version] whose answer was lost: the version is removed if it is there beside the copy, or
     * beside what another app made of it; alone there, it is the copy now, and its handle is given. Null: [h] is as it was before.
     */
    fun unanswered(h: CopyHandle, version: String): CopyHandle? = null

    /** Removes the copy [h]; one gone already is no error. IMAP removes it by its UID only. */
    fun remove(h: CopyHandle)

    /**
     * The handle of a draft made elsewhere, stored as [message]; null when the server no longer has it. Its Bcc isn't
     * stored, so [DraftUploader] asks [bcc] before it adopts one: Mail's copy keeps those people only if its draft does.
     */
    fun adopt(message: MessageNode): CopyHandle?

    /**
     * The Bcc of a draft made elsewhere, stored as [message], read from the server now (#254): the sync stores no
     * message's Bcc. Empty with none; null when the server no longer has it there.
     */
    fun bcc(message: MessageNode): List<org.liberationdata.mail.gmail.Address>?

    /** The provider id the sync stores the copy [h] under, if it is known. */
    fun storedAs(h: CopyHandle): String?

    /** Whether [h], found by its Message-ID, can have been made after the draft stored under provider id [than]. IMAP keeps an older version beside a newer one. */
    fun after(h: CopyHandle, than: String): Boolean = true

    /** The provider id the sync stores the draft under that is in copy [h]'s place now, changed elsewhere, if it can be told. */
    fun changedTo(h: CopyHandle): String? = find(h.messageId)?.let(::storedAs)

    /**
     * The message at copy [h]'s own id, for the store, if another app changed it since Mail made it: the server's own
     * draft, once [h] is let go. The sync passed it over as Mail's copy when the change came, and isn't given it again
     * (#340). Null where a changed copy has another id, which the sync stores itself: Gmail and IMAP.
     */
    fun changed(h: CopyHandle): ParsedMessage? = null
}

/**
 * Each account's draft lock: held by the uploader around each change to a copy and its handle, and by a send that
 * sends a draft's copy (Gmail's drafts.send), so the two never cross on one draft.
 */
object ServerDraftLocks {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    /** Fair, so that a send gets its turn between the copies of many drafts, looked at one after another. */
    fun of(account: String): ReentrantLock = locks.computeIfAbsent(account) { ReentrantLock(true) }
}
