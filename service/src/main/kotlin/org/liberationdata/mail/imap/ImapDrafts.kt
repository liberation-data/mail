package org.liberationdata.mail.imap

import org.liberationdata.mail.store.FolderRole
import jakarta.mail.FetchProfile
import jakarta.mail.Flags
import jakarta.mail.Folder
import jakarta.mail.FolderClosedException
import jakarta.mail.MessagingException
import jakarta.mail.Session
import jakarta.mail.search.FlagTerm
import org.eclipse.angus.mail.iap.CommandFailedException
import org.eclipse.angus.mail.imap.IMAPFolder
import org.liberationdata.mail.drafts.CopyHandle
import org.liberationdata.mail.drafts.CopyMessage
import org.liberationdata.mail.drafts.CopyState
import org.liberationdata.mail.drafts.CopyTooLarge
import org.liberationdata.mail.drafts.DraftServer
import org.liberationdata.mail.drafts.DraftSignInRefused
import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.Headers
import org.liberationdata.mail.drafts.NoDraftsFolder
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.bareMessageId
import java.util.Properties
import kotlin.concurrent.withLock

/**
 * An IMAP account's Drafts folder (#43): the sync's (`\Drafts` SPECIAL-USE, else the usual names). A copy is APPENDed
 * with \Draft and \Seen, its UID from APPENDUID (UIDPLUS) or found by its Message-ID. It is replaced by APPENDing the
 * new version, then removing the old one by its UID only: STORE +FLAGS (\Deleted), then UID EXPUNGE of it where the
 * server offers UIDPLUS; without UIDPLUS, EXPUNGE only when nothing else in Drafts is marked \Deleted (another app's to
 * expunge), otherwise it is left marked, which Mail and the sync take as gone. Changes, but for the APPEND of one with
 * files ([append]), hold [ImapConnection.changing], as [ImapChanges] do, so the sync never compares Drafts with the store halfway through one.
 *
 * A copy is still the one Mail made when its UID is in Drafts under the same UIDVALIDITY, not \Deleted. Under the
 * same UIDVALIDITY with that UID gone, it was changed elsewhere when a message with its Message-ID is at a higher UID,
 * and sent elsewhere when one is in Sent. Anything else (another UIDVALIDITY: the folder renamed, another one chosen as
 * Drafts, the server's UIDs reset; or the UID gone and its Message-ID found nowhere) is [CopyState.MISSING]: nothing
 * says why, so the draft here is kept.
 */
class ImapDrafts(
    private val connection: ImapConnection,
    private val store: MailStore,
    private val account: String,
    private val log: (String) -> Unit = ::println,
    /** Extensions Mail acts as if the server lacked (UIDPLUS): for tests of the paths taken without them. */
    private val lacking: Set<String> = emptySet(),
) : DraftServer {
    override val service get() = Presets.label(connection.settings)

    /** Not said by most servers: one that turns a copy down for its size is told by its answer ([tooLarge]). */
    override val filesLimit: Long? get() = null

    override fun state(h: CopyHandle): CopyState = call {
        val (_, validity, uid) = h.id?.let(ImapFolders::parse) ?: return@call CopyState.MISSING
        val inDrafts = connection.folder(folder()) { f ->
            // Another UIDVALIDITY: these aren't the UIDs Mail knew, so nothing here says what became of the copy.
            if (f.uidValidity != validity) return@folder CopyState.MISSING
            when {
                f.getMessageByUID(uid)?.takeIf { live(f, it) && carries(it, h) } != null -> CopyState.SAME
                // A version made since has a higher UID. A lower one was beside the copy already (an older one of Mail's, left there): it says nothing.
                h.messageId.isNotBlank() && find(f, h.messageId)?.let { it > uid } == true -> CopyState.CHANGED
                else -> null
            }
        }
        inDrafts ?: if (h.messageId.isNotBlank() && sentHas(h.messageId)) CopyState.SENT else CopyState.MISSING
    }

    /** Whether the account's Sent holds a message carrying [messageId]; no Sent folder: no. */
    private fun sentHas(messageId: String): Boolean {
        val name = ImapFolders.named(connection, store, account, FolderRole.SENT) ?: return false
        return connection.folder(name) { f -> find(f, messageId) != null }
    }

    override fun find(messageId: String): CopyHandle? = call {
        if (messageId.isBlank()) return@call null
        connection.folder(folder()) { f -> find(f, messageId)?.let { CopyHandle(ImapFolders.providerId(FolderRole.DRAFTS, f.uidValidity, it), null, messageId) } }
    }

    override fun create(m: CopyMessage, messageId: String): CopyHandle = call {
        val name = folder()
        if (m.mail.hasFiles) connection.upload(name) { f -> append(f, m, messageId) }.also { changing {} }
        else changing { connection.folder(name) { f -> append(f, m, messageId) } }
    }

    override val versionsApart get() = true

    /**
     * The new version first: a failure between the two leaves both, never neither, and [unanswered] settles it. Both in one
     * folder opened, on one connection: signed out of meanwhile, that is let finish, and one draft is left there, not two.
     */
    override fun replace(h: CopyHandle, m: CopyMessage): CopyHandle = call {
        val name = folder()
        fun put(f: IMAPFolder) = append(f, m, h.messageId).also { changing { removeUid(f, h) } }
        if (m.mail.hasFiles) connection.upload(name, Folder.READ_WRITE, ::put)
        // On the account's own connection the folder is held for both, as signing out closes it between two commands otherwise.
        else changing {
            connection.writable(name) { f ->
                synchronized(f) {
                    // Closed before its turn: Angus would APPEND over a connection made anew, and then not remove the older one.
                    if (!f.isOpen) throw FolderClosedException(f, "closed before its turn")
                    put(f)
                }
            }
        }
    }

    override fun unanswered(h: CopyHandle, version: String): CopyHandle? = call {
        val name = folder()
        val (made, alone) = connection.folder(name) { f ->
            val (ours, others) = carrying(f, h.messageId).partition { it.getHeader(Outgoing.DRAFT_VERSION)?.any { v -> v.trim() == version } == true }
            val made = ours.maxOfOrNull { f.getUID(it) } ?: return@folder null
            // One adopted may have no Message-ID.
            val (_, validity, uid) = h.id?.let(ImapFolders::parse) ?: Triple(null, 0L, 0L)
            val before = f.uidValidity == validity && uid != made && f.getMessageByUID(uid)?.let { live(f, it) && carries(it, h) } == true
            h.copy(id = ImapFolders.providerId(FolderRole.DRAFTS, f.uidValidity, made)) to (others.isEmpty() && !before)
        } ?: return@call null
        // Sent by another app, the copy is gone from here as well.
        if (alone && !sentHas(h.messageId)) {
            // The older copy may have been marked \Deleted and no more: left so, without UIDPLUS none after it could be expunged.
            changing { removeUid(name, h) }
            return@call made
        }
        changing { removeUid(name, made) }
        null
    }

    override fun remove(h: CopyHandle) = call {
        changing {
            val name = folder()
            when {
                h.id != null -> removeUid(name, h)
                // A copy whose making's answer was lost: found by its Message-ID (Mail's own, made for it alone).
                h.messageId.isNotBlank() -> connection.folder(name) { f -> find(f, h.messageId)?.let { ImapFolders.providerId(FolderRole.DRAFTS, f.uidValidity, it) } }
                    ?.let { removeUid(name, h.copy(id = it)) }
            }
        }
    }

    override fun adopt(message: MessageNode): CopyHandle? = call {
        val (role, validity, uid) = ImapFolders.parse(message.providerId) ?: return@call null
        if (role != FolderRole.DRAFTS) return@call null
        val h = CopyHandle(message.providerId, null, message.messageId?.let { "<${bareOf(it)}>" } ?: Outgoing.draftMessageId(Ids.emailOf(account)))
        connection.folder(folder()) { f ->
            // Gone since the sync, or another message there: there is nothing to adopt.
            if (f.uidValidity != validity) return@folder null
            f.getMessageByUID(uid)?.takeIf { live(f, it) && carries(it, h) }?.let { h }
        }
    }

    override fun bcc(message: MessageNode): List<Address>? = call {
        val (role, validity, uid) = ImapFolders.parse(message.providerId) ?: return@call null
        if (role != FolderRole.DRAFTS) return@call null
        val h = CopyHandle(message.providerId, null, message.messageId?.let { "<${bareOf(it)}>" } ?: "")
        connection.folder(folder()) { f ->
            if (f.uidValidity != validity) return@folder null
            val m = f.getMessageByUID(uid)?.takeIf { live(f, it) && carries(it, h) } ?: return@folder null
            m.getHeader("Bcc").orEmpty().flatMap { Headers.addresses(Headers.utf8(it)) }
        }
    }

    override fun storedAs(h: CopyHandle): String? = h.id

    /** By their UIDs, as [state] tells a newer version (#611); in another folder, or under another UIDVALIDITY, they say nothing. */
    override fun after(h: CopyHandle, than: String): Boolean {
        val (role, validity, uid) = h.id?.let(ImapFolders::parse) ?: return true
        val (was, before, old) = ImapFolders.parse(than) ?: return true
        return role != was || validity != before || uid > old
    }

    /** The Drafts folder: as the sync found it, else as the server lists it now. */
    private fun folder(): String = ImapFolders.named(connection, store, account, FolderRole.DRAFTS) ?: throw NoDraftsFolder()

    /**
     * APPENDs [m] to [f] (open), \Draft and \Seen: its handle, the UID from APPENDUID, else found by its Message-ID. One with
     * files can take minutes: never under the changes' lock, and on a connection of its own ([ImapConnection.upload]), so the
     * account's sync and changes never wait for it. A sync that sees it first may store it as another app's; the uploader
     * takes that away once the copy's id is kept.
     */
    private fun append(f: IMAPFolder, m: CopyMessage, messageId: String): CopyHandle {
        val mime = mime(m)
        val made = try {
            if (offers(f, "UIDPLUS")) f.appendUIDMessages(arrayOf(mime))?.firstOrNull()?.takeIf { it.uid > 0 }?.let { it.uidvalidity to it.uid }
            else {
                f.appendMessages(arrayOf(mime))
                null
            }
        } catch (e: MessagingException) {
            m.mail.failure?.let { throw it }
            if (m.mail.hasFiles && tooLarge(e)) throw CopyTooLarge()
            throw e
        } ?: made(f, messageId) ?: throw java.io.IOException("the copy wasn't found after APPEND")
        return CopyHandle(ImapFolders.providerId(FolderRole.DRAFTS, made.first, made.second), null, messageId)
    }

    /**
     * The UIDVALIDITY and UID of the message just APPENDed to [f], by its Message-ID: looked for on the same connection, as the
     * account may be signed out of by now, after a NOOP, for the server to say it is there.
     */
    private fun made(f: IMAPFolder, messageId: String): Pair<Long, Long>? {
        f.doCommand { it.noop() }
        return find(f, messageId)?.let { f.uidValidity to it }
    }

    private fun mime(m: CopyMessage) = FilesMime.of(Session.getInstance(Properties()), m.mail).apply { setFlags(Flags().apply { add(Flags.Flag.DRAFT); add(Flags.Flag.SEEN) }, true) }

    /** Whether the server turned a message down for its size: RFC 7889's TOOBIG, or its own words for it. A full mailbox isn't that: it may have room later. */
    private fun tooLarge(e: MessagingException): Boolean {
        val said = generateSequence(e as Throwable) { it.cause }.firstOrNull { it is CommandFailedException }?.message ?: return false
        return saysTooLarge(said)
    }

    /**
     * Removes the copy [h] by its UID only: \Deleted, then UID EXPUNGE of it (UIDPLUS); without UIDPLUS, EXPUNGE only
     * if nothing else in the folder is marked \Deleted. Gone already (another UIDVALIDITY, no such UID, another message
     * there): nothing to do.
     */
    private fun removeUid(f: IMAPFolder, h: CopyHandle) {
        val (_, validity, uid) = h.id?.let(ImapFolders::parse) ?: return
        if (f.uidValidity != validity) return
        val m = f.getMessageByUID(uid)?.takeIf { !it.isExpunged && carries(it, h) } ?: return
        f.setFlags(arrayOf(m), Flags(Flags.Flag.DELETED), true)
        if (offers(f, "UIDPLUS")) {
            f.expunge(arrayOf(m))
            return
        }
        val deleted = f.search(FlagTerm(Flags(Flags.Flag.DELETED), true))
        if (deleted.all { f.getUID(it) == uid }) f.expunge()
        else log("$service: a draft's old copy left marked deleted in Drafts, as other mail there is marked deleted too")
    }

    private fun removeUid(name: String, h: CopyHandle) = connection.writable(name) { f -> removeUid(f, h) }

    /** The UID of the message in [f] (open) carrying [messageId], not \Deleted; the newest if several. */
    private fun find(f: IMAPFolder, messageId: String): Long? = carrying(f, messageId).maxOfOrNull { f.getUID(it) }

    /** The messages in [f] (open) carrying [messageId], not \Deleted. */
    private fun carrying(f: IMAPFolder, messageId: String): List<jakarta.mail.Message> {
        if (messageId.isBlank()) return emptyList()
        // Servers match a HEADER search as a substring, so each hit's own Message-ID is checked.
        val hits = f.search(ImapSync.byMessageId(messageId)).filter { !it.isExpunged }
        f.fetch(hits.toTypedArray(), FetchProfile().apply { add(FetchProfile.Item.FLAGS) })
        return hits.filter { !it.isSet(Flags.Flag.DELETED) }
            .filter { m -> m.getHeader("Message-ID")?.any { bareMessageId(it) == bareMessageId(messageId) } == true }
    }

    private fun live(f: IMAPFolder, m: jakarta.mail.Message): Boolean {
        if (m.isExpunged) return false
        f.fetch(arrayOf(m), FetchProfile().apply { add(FetchProfile.Item.FLAGS) })
        return !m.isSet(Flags.Flag.DELETED)
    }

    /**
     * Whether [m], at the UID of copy [h], isn't another message: folders made in the same second can share a
     * UIDVALIDITY, so another one chosen as Drafts may have other mail at that UID. One with no Message-ID (adopted) is taken as it.
     */
    private fun carries(m: jakarta.mail.Message, h: CopyHandle): Boolean {
        val ids = m.getHeader("Message-ID") ?: return true
        return h.messageId.isBlank() || ids.any { bareMessageId(it) == bareMessageId(h.messageId) }
    }

    private fun bareOf(id: String) = Headers.utf8(id).trim().removePrefix("<").removeSuffix(">").trim()

    /** Asked on [f]'s own connection (open): the account's may be dropped or signed out of by now, and asking its store would make another. */
    private fun offers(f: IMAPFolder, extension: String) = extension !in lacking && f.doCommand { it.hasCapability(extension) } == true

    /** Under the changes' lock, counted as a change, so the sync reads what is stored again after. */
    private fun <T> changing(block: () -> T): T = connection.changing.withLock {
        try {
            block()
        } finally {
            connection.changesMade.incrementAndGet()
        }
    }

    private fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: ImapSignInException) {
        if (e.refused) throw DraftSignInRefused("$service turned down the sign-in")
        throw java.net.ConnectException("couldn't connect").apply { initCause(e) }
    }

    internal companion object {
        fun saysTooLarge(said: String) = "quota" !in said.lowercase() && TOO_LARGE.containsMatchIn(said)

        private val TOO_LARGE = Regex("TOOBIG|APPENDLIMIT|too (big|large)|(message|maximum|max) size|size limit", RegexOption.IGNORE_CASE)
    }
}
