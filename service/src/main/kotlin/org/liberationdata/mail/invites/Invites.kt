package org.liberationdata.mail.invites

import org.liberationdata.mail.gmail.Addresses
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.imap.SmtpAddress
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.InviteAnswerNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.OrganisedEventNode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Collections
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
    /** The event, by account, UID and RECURRENCE-ID ([InviteAnswerNode.idOf]): every copy of it has the same one. */
    val event: String,
    /** An event organised from Mail (#238): its id ([OrganisedEventNode.idOf]), for its calendar copy; null for any other. */
    val organised: String? = null,
    /** Its guests and their answers, in the order invited. */
    val guestAnswers: List<GuestJson>? = null,
    /** On a reply (method `reply`) to an event organised here: who answered, and what. */
    val reply: ReplyJson? = null,
    /**
     * This person's answer to it, yes or maybe, went from Mail, and its copy is for the desktop's calendar app
     * ([Invites.publishAnswered], #289): on an invitation, the answer it shows; on a cancellation, the one before it.
     */
    val handedOver: Boolean = false,
    /** Sent from Mail and still on: the SEQUENCE it has, and the meeting as New invitation sets it, to change or cancel it (#241). */
    val sequence: Long? = null,
    val planned: NewEvent? = null,
    /** A later version of it may have gone (#301): its guests may have that one, so even changed back to this it is sent. */
    val unsure: Boolean = false,
    /** How an event sent from Mail repeats, on its copy in Sent and on a reply to it (#242). */
    val repeat: Repeat? = null,
    /** Of a repeating one: its dates, to change or cancel one alone, and those that were; and, on the copy of one date's own change, the day it is about (#567). */
    val dates: List<SeriesDateJson>? = null,
    val day: String? = null,
    /** One sent from Mail that was changed from a date on (#618): that day, on the invitation that goes on from an earlier one, and on the one that ends before it. */
    val goesOnFrom: String? = null,
    val goesOnIn: String? = null,
    /** The day it ends before, when the new invitation from then on hasn't gone ([Organised.goesOnUnsent]). */
    val goesOnUnsent: String? = null,
    /** On the copy of one date's own change: the guests of the whole event, which that date's may not be (#619). */
    val seriesGuests: List<PartyJson>? = null,
)

/** A copy of an invitation's event with a higher SEQUENCE: its message, whether it is in the same conversation, and whether it cancels. */
data class Newer(val message: String, val sameThread: Boolean, val cancelled: Boolean, val sequence: Long)

/**
 * Invitations on messages (#227): found among a message's files (a text/calendar part, or an .ics), read
 * ([Invitation]), matched to this person, and answered by mail ([reply]). [fileOf] gives an attachment's bytes on
 * disk, fetching them if needed (null when it can't); [onDisk] only those already on disk; [addresses] the account's
 * own addresses, its aliases among them.
 */
class Invites(
    private val store: MailStore,
    private val fileOf: (AttachmentNode) -> Path?,
    private val addresses: (account: String) -> Set<String>,
    private val here: () -> ZoneId = { ZoneId.systemDefault() },
    private val onDisk: (AttachmentNode) -> Path? = fileOf,
    /** Whether [account]'s provider puts the invitations it gets in a calendar of its own ([ProviderCalendar]). */
    private val ownCalendar: (account: String) -> Boolean = { ProviderCalendar.adds(it) },
    /** Events organised from Mail (#238), and their replies. */
    val organised: Organised = Organised(store, fileOf, here, onDisk = onDisk),
) {
    /** The invitation on message [id], with [account]'s part in it; null when it has none Mail can read. */
    fun of(id: String): Pair<Invitation, Attendee?>? = read(id)?.let { (_, invite, me) -> invite to me }

    private fun read(id: String): Triple<MessageNode, Invitation, Attendee?>? {
        val m = store.messages(listOf(id)).firstOrNull() ?: return null
        val invite = invitationIn(store.attachmentsOf(listOf(id))[id].orEmpty(), fileOf).first ?: return null
        return Triple(m, invite, me(invite, m.account))
    }

    /** The invitation in [files] (a calendar part first), opened by [open]; and whether every one could be opened. */
    private fun invitationIn(files: List<AttachmentNode>, open: (AttachmentNode) -> Path?): Pair<Invitation?, Boolean> {
        var all = true
        for (a in files.filter(::calendarFile).sortedBy { if (it.mimeType?.lowercase(Locale.ROOT) == "text/calendar") 0 else 1 }.take(4)) {
            // No more than the reader reads: a file's size may not be known (an IMAP server's), so it isn't trusted.
            val bytes = runCatching { open(a)?.let { p -> Files.newInputStream(p).use { it.readNBytes(ICalendar.MOST_BYTES + 1) } } }.getOrNull()
            if (bytes == null) { all = false; continue }
            Invitation.read(bytes, here())?.let { return it to true }
        }
        return null to all
    }

    /** What a message's invitation is, for [newer]: its event and SEQUENCE. */
    private data class Seen(val event: String, val sequence: Long, val cancelled: Boolean)

    /** [Seen] by message, null for one with none; a message's files don't change. At most [SEEN_KEPT], the least used going first. */
    private val seen: MutableMap<String, Seen?> = Collections.synchronizedMap(object : LinkedHashMap<String, Seen?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Seen?>?) = size > SEEN_KEPT
    })

    private fun seenOf(id: String, account: String, files: List<AttachmentNode>, open: (AttachmentNode) -> Path?): Seen? {
        synchronized(seen) { if (seen.containsKey(id)) return seen[id] }
        val (invite, all) = invitationIn(files, open)
        val s = invite?.let { Seen(eventOf(account, it), it.sequence, it.cancelled) }
        // One with a file not on disk yet is read again next time.
        if (invite != null || all) seen[id] = s
        return s
    }

    /**
     * The newest copy of [invite]'s event (its UID and RECURRENCE-ID) in [m]'s account, if one has a higher SEQUENCE:
     * that is the one to answer. Among the [NEWER_FILES] latest calendar parts that came with [m] or after; those in
     * [m]'s conversation are fetched if need be, the rest read only if on disk (a calendar part is fetched ahead with the
     * last three months' files).
     */
    internal fun newer(m: MessageNode, invite: Invitation): Newer? {
        val event = eventOf(m.account, invite)
        val others = store.calendarFilesSince(m.account, m.at ?: 0, NEWER_FILES).filter { it.messageId != m.id }.groupBy { it.messageId }
        if (others.isEmpty()) return null
        val threads = store.messages(others.keys).associate { it.id to it.threadId }
        var best: Newer? = null
        for ((id, files) in others) {
            val thread = threads[id] ?: continue
            val same = thread == m.threadId
            val s = seenOf(id, m.account, files, if (same) fileOf else onDisk) ?: continue
            if (s.event == event && s.sequence > invite.sequence && (best == null || s.sequence > best.sequence)) best = Newer(id, same, s.cancelled, s.sequence)
        }
        return best
    }

    /** This account's line on [invite]: by its own address, or one of its aliases; Gmail's dots and +tags don't count. */
    fun me(invite: Invitation, account: String): Attendee? {
        val own = own(account)
        return invite.attendees.firstOrNull { normal(it.party.email) in own }
    }

    /** [account]'s own addresses, its aliases among them, as compared ([normal]). */
    internal fun own(account: String): Set<String> = (addresses(account) + Ids.emailOf(account)).map(::normal).toSet()

    /** The organiser is this person: by the guest line that is theirs, or any address of the account's (an alias). */
    private fun organisedBy(organizer: Party, me: Attendee, account: String): Boolean =
        normal(organizer.email) == normal(me.party.email) || normal(organizer.email) in own(account)

    /** The banner's JSON for the invitation on message [id], or for a reply to an event organised here; or null. */
    fun json(id: String): InviteJson? {
        val (m, invite, me) = read(id) ?: return replyJson(id)
        val account = Ids.accountOf(id) ?: return null
        val event = eventOf(account, invite)
        // Sent from Mail: who has answered what, as their replies say (counted as they come, those on disk not yet read first).
        val organisedHere = if (invite.organizerParty?.let { normal(it.email) in own(account) } == true) store.organisedEvent(OrganisedEventNode.idOf(account, invite.uid)) else null
        if (organisedHere != null && invite.recurrenceId != null) sentDate(organisedHere, invite, event)?.let { return it }
        val sentHere = organisedHere.takeIf { invite.recurrenceId == null }
        if (sentHere != null) sentCopy(sentHere, invite, event)?.let { return it }
        val ours = sentHere?.let(organised::current)
        val answered = store.inviteAnswer(event)
        val kept = answered?.takeIf { it.sequence >= invite.sequence }
        val organizer = invite.organizerParty
        val newer = if (invite.cancelled) null else newer(m, invite)
        val why = when {
            invite.cancelled -> null
            ours != null -> null
            newer != null -> supersededWords(newer)
            organizer == null -> "This invitation doesn’t say who organised it, so it can’t be answered from here."
            me == null -> "This invitation doesn’t list ${Ids.emailOf(account)} as a guest, so it can’t be answered from here. It may have come through a group, or been passed on."
            organisedBy(organizer, me, account) -> "You organised this event."
            else -> null
        }
        return base(invite, event).copy(
            repeat = ours?.let { repeatOf(invite) },
            me = me?.let { PartyJson(it.party.email, it.party.name) },
            answer = kept?.answer ?: me?.let { Answer.ofPartstat(it.partstat)?.json },
            answeredAt = kept?.at?.let { ISO.format(Instant.ofEpochMilli(it)) },
            answerable = !invite.cancelled && why == null && ours == null,
            why = why,
            organised = ours?.id,
            sequence = ours?.sequence,
            planned = ours?.let(organised::event),
            unsure = ours?.let(organised::unsure) == true,
            dates = ours?.let(organised::seriesDates)?.takeIf { it.isNotEmpty() },
            guestAnswers = ours?.let { e -> organised.guests(e).map { g -> GuestJson(g.email, g.name, g.answer, g.delegate?.let { PartyJson(it.email, it.name) }, g.dates.map { DateAnswerJson(it.date, it.answer) }) } },
            goesOnFrom = ours?.let { organised.linkedDay(it.goesOnFrom) },
            goesOnIn = ours?.let(organised::goesOnIn),
            goesOnUnsent = ours?.let(organised::goesOnUnsent),
            handedOver = (if (invite.cancelled) answered else kept)?.let(::handsOver) == true,
        )
    }

    /**
     * The banner of a copy in Sent of [e] that isn't its newest invitation (#241): cancelled, whichever copy; the
     * cancellation of only those taken off it; or one changed since. Null for the newest, whose banner has everything.
     */
    private fun sentCopy(e: OrganisedEventNode, invite: Invitation, event: String): InviteJson? {
        val copy = base(invite, event).copy(repeat = repeatOf(invite))
        return when {
            organised.cancelled(e) -> copy.copy(cancelled = true, organised = e.id)
            invite.cancelled -> copy.copy(cancelled = false, why = "You took ${named(takenOff(invite))} off this invitation.")
            invite.sequence < organised.wholeSequence(e) -> copy.copy(why = "You’ve changed this invitation since. The newest one is in Sent.")
            else -> null
        }
    }

    /** Those [invite], the cancellation for only some of its guests, went to. */
    private fun takenOff(invite: Invitation) = invite.attendees.map { it.party }.filter { normal(it.email) != normal(invite.organizerParty!!.email) }
    private fun named(those: List<Party>) = those.joinToString(", ") { it.name ?: it.email }

    /** The banner of a copy in Sent of one date's own change or cancellation (#567), [e]'s; null when it can't be told which date, or it isn't kept. */
    private fun sentDate(kept: OrganisedEventNode, invite: Invitation, event: String): InviteJson? {
        val e = organised.current(kept)
        val (key, own) = organised.dateOf(e, invite) ?: return null
        val copy = base(invite, event)
        // Not where a new invitation went on from a date (#618): that one may have it still, and by later changes of either, which of the two took it off can't be told.
        // A cancellation, which may be one guest's alone, goes by that one as it is now.
        val gone = organised.cancelled(e) || organised.over(e, key)
        val there = if (gone && invite.cancelled) organised.guestsElsewhere(e, invite) else null
        val off = gone && there == null && (invite.cancelled || !organised.elsewhere(e, invite))
        // For [own] null, a change of the whole undid it: that date's guests are the event's.
        val guests = there ?: own?.let { organised.guestsFor(e, key, it) } ?: organised.guests(e)
        val says = DateCopy.says(
            cancel = invite.cancelled,
            date = if (off || (own != null && own.event == null)) DateCopy.Date.OFF else if (own == null) DateCopy.Date.OF_SERIES else DateCopy.Date.OWN,
            version = when {
                invite.sequence > organised.highest(e) -> DateCopy.Version.UNKNOWN
                own == null || invite.sequence > own.sequence -> DateCopy.Version.SINCE
                invite.sequence == own.sequence -> DateCopy.Version.LAST
                else -> DateCopy.Version.BEFORE
            },
            invited = takenOff(invite).any { p -> guests.any { normal(it.email) == normal(p.email) } },
            same = own != null && organised.stillSays(e, invite, own),
        )
        return when (says) {
            DateCopy.CANCELLED -> copy.copy(cancelled = true, organised = e.id)
            DateCopy.AS_SENT -> null
            DateCopy.TAKEN_OFF -> copy.copy(cancelled = false, why = "You took ${named(takenOff(invite))} off this date.")
            DateCopy.DATE_CHANGED -> copy.copy(cancelled = false, why = "You’ve changed this date since. The newest one is in Sent.")
            DateCopy.WHOLE_CHANGED -> copy.copy(cancelled = false, why = "You’ve changed the whole event since. The newest invitation is in Sent.")
            DateCopy.CURRENT -> copy.copy(
                organised = e.id, sequence = e.sequence, planned = organised.event(e), unsure = organised.unsure(e), dates = organised.seriesDates(e), day = own!!.day,
                seriesGuests = organised.guests(e).map { PartyJson(it.email, it.name) },
                guestAnswers = guests.map { g -> GuestJson(g.email, g.name, g.answer, g.delegate?.let { PartyJson(it.email, it.name) }) },
            )
        }
    }

    /**
     * Whether an answer sent from Mail hands its event to the person's calendar app (#289): yes or maybe, never no;
     * and not where the account's provider has put the invitation in its own calendar already (Google's, Outlook's),
     * which the person's calendar app may show too: a second copy there would be the same event twice.
     */
    fun handsOver(kept: InviteAnswerNode): Boolean = Answer.of(kept.answer).let { it != null && it != Answer.DECLINED } && !ownCalendar(kept.account)

    /**
     * The person's own copy of an event they answered yes or maybe from Mail (#289), for the desktop's calendar app:
     * the invitation they answered, as PUBLISH ([Publish]), their answer in its description. Null when there is none to
     * give ([handsOver]), or the invitation can't be read any more.
     */
    fun publishAnswered(event: String): String? {
        val kept = store.inviteAnswer(event)?.takeIf(::handsOver) ?: return null
        val (_, invite, _) = read(kept.message) ?: return null
        if (eventOf(kept.account, invite) != event) return null
        return Publish.of(invite.calendar, Answer.of(kept.answer)!!.yours)
    }

    /** A reply to an event organised here, as its banner shows it: the event, who answered and what. */
    private fun replyJson(id: String): InviteJson? {
        val m = store.messages(listOf(id)).firstOrNull() ?: return null
        val (e, reply) = organised.reply(m, store.attachmentsOf(listOf(id))[id].orEmpty()) ?: return null
        val invite = Invitation.read(e.calendar.toByteArray(), here()) ?: return null
        return base(invite, eventOf(m.account, invite)).copy(method = "reply", organised = e.id, reply = reply, repeat = repeatOf(invite))
    }

    /** How [invite], one Mail wrote, repeats (#242); null when it doesn't. */
    private fun repeatOf(invite: Invitation): Repeat? = Planned.of(invite)?.repeat

    /** What every banner says of [invite]'s event. */
    private fun base(invite: Invitation, event: String): InviteJson {
        fun iso(t: EventTime) = t.date?.toString() ?: ISO.format(t.instant!!)
        val organizer = invite.organizerParty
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
            me = null,
            answer = null,
            answeredAt = null,
            answerable = false,
            why = null,
            event = event,
        )
    }

    /** An older copy's words: where the one to answer is. */
    private fun supersededWords(n: Newer): String {
        val where = if (n.sameThread) "in this conversation" else "in another message"
        return if (n.cancelled) "This event has since been cancelled. The cancellation is $where." else "This invitation has been updated. The newest one is $where."
    }

    /**
     * The send that answers [choice]: To the organiser, from the account the invitation came to, in its conversation,
     * with the words and the calendar part ([InviteReply]). Refused in words when it can't be answered.
     */
    fun reply(request: SendRequest, choice: InviteChoice): Pair<SendRequest, InviteAnswerNode> {
        val answer = Answer.of(choice.answer) ?: throw SendRefusedException("Not an answer Mail can send.")
        val account = Ids.accountOf(choice.message) ?: throw SendRefusedException("That invitation isn't in Mail.")
        val (m, invite, me) = read(choice.message) ?: throw SendRefusedException("Mail can't read this invitation any more, so nothing was sent.")
        val organizer = invite.organizerParty
        when {
            invite.cancelled -> throw SendRefusedException("This event was cancelled, so nothing was sent.")
            newer(m, invite) != null -> throw SendRefusedException("This invitation has been updated, so nothing was sent. Answer the newest one.")
            organizer == null || !Addresses.valid(organizer.email) -> throw SendRefusedException("This invitation doesn’t say who organised it, so nothing was sent.")
            me == null -> throw SendRefusedException("This invitation doesn’t list ${Ids.emailOf(account)} as a guest, so nothing was sent.")
            organisedBy(organizer, me, account) -> throw SendRefusedException("You organised this event, so there is no one to answer.")
        }
        val words = InviteReply.words(invite, me!!, answer, here())
        val sent = request.copy(
            to = organizer!!.email,
            cc = null,
            bcc = null,
            subject = InviteReply.subject(invite, answer),
            text = words,
            html = InviteReply.html(words),
            inReplyTo = choice.message,
            account = Ids.emailOf(account),
            fromAddress = null,
            draft = null,
            attachments = emptyList(),
            calendar = InviteReply.calendar(invite, me, answer),
        )
        val kept = InviteAnswerNode(
            id = eventOf(account, invite),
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
        /** The most calendar parts [newer] looks through, and the most messages' invitations [seen] keeps. */
        const val NEWER_FILES = 50
        private const val SEEN_KEPT = 2000

        /** The event an invitation is about, in [account]: its UID and RECURRENCE-ID. */
        fun eventOf(account: String, invite: Invitation): String = InviteAnswerNode.idOf(account, invite.uid, invite.recurrenceId?.value?.trim())

        /** A file that may be an invitation: a calendar part or an .ics, small enough to be one. */
        fun calendarFile(a: AttachmentNode): Boolean {
            val type = a.mimeType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
            val named = a.name.orEmpty().lowercase(Locale.ROOT).endsWith(".ics")
            return (type == "text/calendar" || type == "application/ics" || type == "application/x-ics" || named) && (a.size ?: 0) <= ICalendar.MOST_BYTES
        }

        /** An address to compare: lower case, its domain as DNS has it ([SmtpAddress.compared]); at Gmail, without dots or a +tag before the @, which Gmail ignores. */
        internal fun normal(email: String): String = SmtpAddress.compared(typed(email))

        /** [normal], its domain left as it is written: what a try says of its guests, compared with those older Mails kept ([Organised.plan]). */
        internal fun typed(email: String): String {
            val e = email.trim().lowercase(Locale.ROOT)
            val local = e.substringBeforeLast('@')
            val domain = e.substringAfterLast('@')
            if (domain != "gmail.com" && domain != "googlemail.com") return e
            return local.substringBefore('+').replace(".", "") + "@gmail.com"
        }
    }
}
