package org.liberationdata.mail.invites

import org.liberationdata.mail.gmail.Addresses
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.InviteAnswerNode
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What Accept, Maybe or Decline asks for: the invitation's message, and the answer. */
data class InviteChoice(val message: String, val answer: String)

/** A person on the banner. */
data class PartyJson(val email: String, val name: String?)

/**
 * An invitation as the reader's banner shows it (`GET /api/invites/<message>`): times as ISO instants (dates for an
 * all-day one), with the wall times as written and the zone's name, so the page says them in its own zone and in the
 * event's when that differs. [answer]: this person's, as Mail sent it or else as the invitation has it; [answerable]
 * false with [why] in words when the buttons can't be offered.
 */
data class InviteJson(
    val method: String,
    val cancelled: Boolean,
    val summary: String?,
    val allDay: Boolean,
    val start: String,
    val end: String,
    val startLocal: String?,
    val endLocal: String?,
    val zone: String?,
    val location: String?,
    val link: String?,
    val organizer: PartyJson?,
    val recurring: Boolean,
    val guests: Int,
    val me: PartyJson?,
    val answer: String?,
    val answeredAt: String?,
    val answerable: Boolean,
    val why: String?,
)

/**
 * Invitations on messages (#227): found among a message's files (a text/calendar part, or an .ics), read
 * ([Invitation]), matched to this person, and answered by mail ([reply]). [fileOf] gives an attachment's bytes on
 * disk, fetching them if needed (null when it can't); [addresses] the account's own addresses, its aliases among them.
 */
class Invites(
    private val store: MailStore,
    private val fileOf: (AttachmentNode) -> Path?,
    private val addresses: (account: String) -> Set<String>,
    private val here: () -> ZoneId = { ZoneId.systemDefault() },
) {
    /** The invitation on message [id], with [account]'s part in it; null when it has none Mail can read. */
    fun of(id: String): Pair<Invitation, Attendee?>? {
        val m = store.messages(listOf(id)).firstOrNull() ?: return null
        val files = store.attachmentsOf(listOf(id))[id].orEmpty().filter(::calendarFile)
            .sortedBy { if (it.mimeType?.lowercase(Locale.ROOT) == "text/calendar") 0 else 1 }
        for (a in files.take(4)) {
            val bytes = runCatching { fileOf(a)?.let(Files::readAllBytes) }.getOrNull() ?: continue
            val invite = Invitation.read(bytes, here()) ?: continue
            return invite to me(invite, m.account)
        }
        return null
    }

    /** This account's line on [invite]: by its own address, or one of its aliases; Gmail's dots and +tags don't count. */
    fun me(invite: Invitation, account: String): Attendee? {
        val own = own(account)
        return invite.attendees.firstOrNull { normal(it.party.email) in own }
    }

    /** [account]'s own addresses, its aliases among them, as compared ([normal]). */
    private fun own(account: String): Set<String> = (addresses(account) + Ids.emailOf(account)).map(::normal).toSet()

    /** The organiser is this person: by the guest line that is theirs, or any address of the account's (an alias). */
    private fun organisedBy(organizer: Party, me: Attendee, account: String): Boolean =
        normal(organizer.email) == normal(me.party.email) || normal(organizer.email) in own(account)

    /** The banner's JSON for the invitation on message [id], or null. */
    fun json(id: String): InviteJson? {
        val (invite, me) = of(id) ?: return null
        val account = Ids.accountOf(id) ?: return null
        val kept = store.inviteAnswer(InviteAnswerNode.idOf(account, invite.uid, invite.recurrenceId?.value?.trim()))
            ?.takeIf { it.sequence >= invite.sequence }
        val organizer = invite.organizerParty
        val why = when {
            invite.cancelled -> null
            organizer == null -> "This invitation doesn’t say who organised it, so it can’t be answered from here."
            me == null -> "This invitation doesn’t list ${Ids.emailOf(account)} as a guest, so it can’t be answered from here. It may have come through a group, or been passed on."
            organisedBy(organizer, me, account) -> "You organised this event."
            else -> null
        }
        fun iso(t: EventTime) = t.date?.toString() ?: ISO.format(t.instant!!)
        return InviteJson(
            method = invite.method.lowercase(Locale.ROOT),
            cancelled = invite.cancelled,
            summary = invite.summary,
            allDay = invite.allDay,
            start = iso(invite.start),
            end = iso(invite.end),
            startLocal = invite.start.local?.toString(),
            endLocal = invite.end.local?.toString(),
            zone = invite.start.zone?.id ?: invite.start.tzid,
            location = invite.location,
            link = invite.link,
            organizer = organizer?.let { PartyJson(it.email, it.name) },
            recurring = invite.recurring,
            guests = invite.attendees.size,
            me = me?.let { PartyJson(it.party.email, it.party.name) },
            answer = kept?.answer ?: me?.let { Answer.ofPartstat(it.partstat)?.json },
            answeredAt = kept?.at?.let { ISO.format(Instant.ofEpochMilli(it)) },
            answerable = !invite.cancelled && why == null,
            why = why,
        )
    }

    /**
     * The send that answers [choice]: To the organiser, from the account the invitation came to, in its conversation,
     * with the words and the calendar part ([InviteReply]). Refused in words when it can't be answered.
     */
    fun reply(request: SendRequest, choice: InviteChoice): Pair<SendRequest, InviteAnswerNode> {
        val answer = Answer.of(choice.answer) ?: throw SendRefusedException("Not an answer Mail can send.")
        val account = Ids.accountOf(choice.message) ?: throw SendRefusedException("That invitation isn't in Mail.")
        val (invite, me) = of(choice.message) ?: throw SendRefusedException("Mail can't read this invitation any more, so nothing was sent.")
        val organizer = invite.organizerParty
        when {
            invite.cancelled -> throw SendRefusedException("This event was cancelled, so nothing was sent.")
            organizer == null || !Addresses.valid(organizer.email) -> throw SendRefusedException("This invitation doesn’t say who organised it, so nothing was sent.")
            me == null -> throw SendRefusedException("This invitation doesn’t list ${Ids.emailOf(account)} as a guest, so nothing was sent.")
            organisedBy(organizer, me, account) -> throw SendRefusedException("You organised this event, so there is no one to answer.")
        }
        val words = InviteReply.words(invite, me!!, answer, here())
        val sent = request.copy(
            to = organizer!!.email,
            cc = null,
            subject = InviteReply.subject(invite, answer),
            text = words,
            html = InviteReply.html(words),
            inReplyTo = choice.message,
            account = Ids.emailOf(account),
            draft = null,
            attachments = emptyList(),
            calendar = InviteReply.calendar(invite, me, answer),
        )
        val kept = InviteAnswerNode(
            id = InviteAnswerNode.idOf(account, invite.uid, invite.recurrenceId?.value?.trim()),
            account = account,
            uid = invite.uid,
            recurrenceId = invite.recurrenceId?.value?.trim(),
            sequence = invite.sequence,
            answer = answer.json,
            message = choice.message,
            at = System.currentTimeMillis(),
        )
        return sent to kept
    }

    companion object {
        private val ISO = DateTimeFormatter.ISO_INSTANT

        /** A file that may be an invitation: a calendar part or an .ics, small enough to be one. */
        fun calendarFile(a: AttachmentNode): Boolean {
            val type = a.mimeType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
            val named = a.name.orEmpty().lowercase(Locale.ROOT).endsWith(".ics")
            return (type == "text/calendar" || type == "application/ics" || type == "application/x-ics" || named) && (a.size ?: 0) <= ICalendar.MOST_BYTES
        }

        /** An address to compare: lower case; at Gmail, without dots or a +tag before the @, which Gmail ignores. */
        internal fun normal(email: String): String {
            val e = email.trim().lowercase(Locale.ROOT)
            val local = e.substringBeforeLast('@')
            val domain = e.substringAfterLast('@')
            if (domain != "gmail.com" && domain != "googlemail.com") return e
            return local.substringBefore('+').replace(".", "") + "@gmail.com"
        }
    }
}
