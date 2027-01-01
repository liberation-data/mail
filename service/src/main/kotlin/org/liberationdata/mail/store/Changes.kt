package org.liberationdata.mail.store

import java.util.concurrent.CopyOnWriteArrayList

/**
 * What changed in the store, for the UI's live updates (`GET /api/events`): the threads whose summary was worked out
 * again, once the transaction that changed them has committed. [Kind.MAIL] is mail arriving, going or relabelled
 * (sync); [Kind.CONTENT] is bodies and attachments filled in (the background fetch), which only matters to a window
 * that already has the thread, or has asked for it, and to the guests' replies read as they come (GuestReplies, #244). [Kind.ARRIVED] is new mail just arrived in the Inbox
 * (sync's NewMail, which sees to what counts), beside its [Kind.MAIL]: what the window's sound for new mail goes by. [Kind.ACCOUNTS] isn't the store's: its
 * ids are accounts whose sign-in stopped working, or works again (AccountRun), or that were signed in to or out of (#844), or whose aliases changed (#275), or all of them as their keyring is locked or unlocked, or gives late what starts one, or lets go of an old sign-in (#843: none, with no account left), for the window to say so.
 * [Kind.ANSWERS]'s ids are events organised here ([OrganisedEventNode]) whose guests' answers changed (#244), or a later version of which may have gone (#314), for a banner on the Sent copy shown.
 * [Kind.SUMMARIES]'s ids are model-written summaries' ([SummaryNode]), written, or that couldn't be.
 * [Kind.PHOTOS]'s ids are addresses whose photo in the address books came, went or changed ([org.liberationdata.mail.contacts.ContactSource.photosChanged]), for the mail shown from them (#828).
 * [Kind.PEOPLE] is threads whose mail is the same but counts otherwise for Compose's suggestions, as the rules over Quiet changed (#428): no window is told.
 */
class Changes {
    enum class Kind { MAIL, CONTENT, ARRIVED, ACCOUNTS, ANSWERS, SUMMARIES, PHOTOS, PEOPLE }

    fun interface Listener {
        fun changed(kind: Kind, ids: Set<String>)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun listen(l: Listener): AutoCloseable {
        listeners += l
        return AutoCloseable { listeners -= l }
    }

    fun publish(kind: Kind, ids: Set<String>) {
        // With no account left too, the window shows the keyring's old sign-ins (#843).
        if (ids.isEmpty() && kind != Kind.ACCOUNTS) return
        for (l in listeners) runCatching { l.changed(kind, ids) }
    }
}
