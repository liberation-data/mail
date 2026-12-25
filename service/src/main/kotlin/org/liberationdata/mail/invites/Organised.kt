package org.liberationdata.mail.invites

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.gmail.addressed
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.EventTryNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.OrganisedEventNode
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Collections
import java.util.Locale
import java.util.UUID

/*
 * Invitations sent from Mail (#238): GNOME Calendar can't send them, so Mail does. The page gives the meeting as the
 * person set it ([NewEvent]); the service writes the mail and its REQUEST ([InviteRequest]), sends it as any message
 * (the Outbox, Undo, OnceOutbox), keeps the event ([OrganisedEventNode]) once it has gone, counts the guests' replies
 * as they arrive ([countReplies], [GuestReplies]), changes or cancels it ([plan], [cancel], #241), and makes the organiser's own copy for their calendar app ([publish]).
 */

/** A meeting as New invitation gives it. Times are wall times in [zone] (the person's own, an IANA name). */
data class NewEvent(
    val summary: String,
    /** The first day, `2026-12-22`. */
    val date: String,
    /** `08:00`; none for an all-day event. */
    val start: String? = null,
    val end: String? = null,
    /** The last day, if not [date]: an all-day event over several days, or a meeting past midnight. */
    val endDate: String? = null,
    val allDay: Boolean = false,
    val zone: String? = null,
    /** A place, or a meeting link. */
    val location: String? = null,
    val note: String? = null,
    /** How it repeats (#242). Left out when it doesn't: what a try kept by an older Mail said ([EventTryNode.said]) is still the same. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val repeat: Repeat? = null,
)

/** An event organised here as the page had it when it was changed or cancelled (#241): its id, and the SEQUENCE it had. */
data class EventVersion(val event: String, val sequence: Long)

/**
 * A guest of an event organised here, and their answer as their own replies say it (accepted, tentative, declined; null:
 * none yet), [at] the time of the reply that said it, [message] its message. [delegate]: who they passed it on to, as
 * their reply or the delegate's says (#244), which counts for nothing. [dates]: their answers for single dates of a
 * repeating event (#242), by date. Kept as JSON: one an older Mail wrote has no [delegate] or [dates], read as none.
 */
data class Guest(
    val email: String,
    val name: String?,
    val answer: String? = null,
    val at: Long? = null,
    val message: String? = null,
    val delegate: Party? = null,
    val delegatedAt: Long? = null,
    val dates: List<DateAnswer> = emptyList(),
)

/** A guest's answer for one [date] of a repeating event ([dateOfSeries]): what, when their reply said it, and its message. */
data class DateAnswer(val date: String, val answer: String, val at: Long, val message: String)

/** [DateAnswer] as the banner shows it. */
data class DateAnswerJson(val date: String, val answer: String)

/** A guest as the banner shows them: [passedTo], who they passed the invitation on to, if they did; [dates], what they said of single dates (#242). */
data class GuestJson(val email: String, val name: String?, val answer: String?, val passedTo: PartyJson? = null, @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val dates: List<DateAnswerJson> = emptyList())

/**
 * A reply to an event organised here, as its banner shows it: who, and what they answered. A guest passing it on:
 * [passedTo], no answer. A delegate answering for a guest: their own address and answer, [answeredFor] the guest; it
 * isn't counted. [date]: the one date of a repeating event it is about (#242); none, all of it.
 */
data class ReplyJson(val email: String, val name: String?, val answer: String?, val passedTo: PartyJson? = null, val answeredFor: PartyJson? = null, @get:JsonInclude(JsonInclude.Include.NON_NULL) val date: String? = null)

/** A METHOD:REPLY's event: what Mail reads of a guest's answer. [recurrenceId]: the one date it is about, as written, with the zones it may name (#242). */
data class ReplyCalendar(val uid: String, val sequence: Long, val attendees: List<Attendee>, val recurrenceId: Prop? = null, val zones: Map<String, Component> = emptyMap()) {
    companion object {
        fun read(bytes: ByteArray): ReplyCalendar? = runCatching {
            val cal = ICalendar.parse(bytes) ?: return null
            if (cal.first("METHOD")?.value?.trim()?.uppercase(Locale.ROOT) != "REPLY") return null
            val events = cal.children("VEVENT")
            // The answer to the whole of it, where one for a date comes with it.
            val event = events.firstOrNull { it.first("RECURRENCE-ID") == null } ?: events.firstOrNull() ?: return null
            val uid = event.first("UID")?.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            ReplyCalendar(
                uid = uid,
                sequence = event.first("SEQUENCE")?.value?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
                attendees = event.all("ATTENDEE").mapNotNull { a ->
                    val email = Invitation.address(a.value) ?: return@mapNotNull null
                    val name = a.param("CN")?.trim()?.takeIf { it.isNotEmpty() && !it.equals(email, ignoreCase = true) }
                    Attendee(Party(email, name), a.param("PARTSTAT")?.uppercase(Locale.ROOT) ?: "NEEDS-ACTION", a)
                },
                recurrenceId = event.first("RECURRENCE-ID"),
                zones = Invitation.zonesOf(cal),
            )
        }.getOrNull()
    }
}

/**
 * Events organised from Mail: the invitation planned and written, the event kept and its guests' answers followed. [fileOf]
 * gives a calendar part's bytes, fetching them if needed; [here] is this computer's zone, for a page that gives none.
 */
class Organised(
    private val store: MailStore,
    private val fileOf: (AttachmentNode) -> Path?,
    private val here: () -> ZoneId = { ZoneId.systemDefault() },
    private val now: () -> Instant = { Instant.now() },
    /** Only the files already on disk: what a banner reads replies from ([current]). */
    private val onDisk: (AttachmentNode) -> Path? = fileOf,
) {
    /**
     * A send about an event organised here: the message, the event to keep once it has gone ([keep]), with what is still
     * owed to guests taken off it ([OrganisedEventNode.untold]), and the version it is, kept before it goes ([begin]).
     * [fresh]: not handed over before. [edited]: an earlier try of the same press said something else, and went or may have.
     */
    class Plan(val send: SendRequest, val event: OrganisedEventNode, val attempt: EventTryNode, val fresh: Boolean, val edited: Boolean)

    /**
     * The send that invites [asked]'s To to [e], from the account it names ([organizerName] its name, if Mail has one),
     * and the event to keep once it has gone. Refused in words when it can't be sent as asked. The UID is made from the
     * send id, so every try of one press is the same invitation. With [SendRequest.change], the next version of that event
     * instead (#241). Asked again as it was, it is the same version, sent once; changed since a try that went or may have
     * (#301), it is a version above that one, and goes whether or not that did.
     */
    fun plan(asked: SendRequest, e: NewEvent, account: String, organizerName: String?, own: Set<String>): Plan {
        val planned = planned(asked, e, account, organizerName, own)
        val id = OrganisedEventNode.idOf(account, planned.uid)
        val kept = asked.change?.let { changing(asked, it) } ?: store.organisedEvent(id)?.also { stillAsked(it, asked, null) }
        val tries = store.eventTries(id)
        // The guests as read, not as typed: a comma or a space more, or another order, is no change to send anyone.
        val guests = planned.guests.map { listOf(Invites.normal(it.email), it.name) }.sortedBy { it.first() }
        val said = JSON.writeValueAsString(mapOf("to" to guests, "event" to e))
        again(asked, planned, tries, said)?.let { return it }
        // As calendars read it: from a time the clocks skip it starts later than it says, and one that ends by then is no meeting they can show (#314).
        // Not of a version tried already, by a Mail from before this: that one may have gone.
        if (!planned.allDay && !planned.end!!.atZone(planned.zone).toInstant().isAfter(planned.start!!.atZone(planned.zone).toInstant())) {
            val more = if (kept?.sendId == asked.sendId || tries.any { it.press == asked.sendId }) "nothing more" else "nothing"
            // Only a start in the hour skipped comes to this: any other keeps its order.
            val (from, to) = planned.zone.rules.getTransition(planned.start).let { InviteRequest.TIME.format(it.dateTimeBefore) to InviteRequest.TIME.format(it.dateTimeAfter) }
            throw SendRefusedException("The clocks go forward from $from to $to that day, which leaves this meeting no length, so $more was sent. Choose a start at $to or later, and an end after it.")
        }
        val next = update(asked, planned.copy(sequence = above(kept, tries)), kept, unsettled(kept, tries), account)
        return fresh(asked, planned, next, kept, tries, said)
    }

    /**
     * The send that cancels the event [asked] names (#241): to every guest, any still not told they were taken off it,
     * and any only a version that may have gone invited (#301).
     */
    fun cancel(asked: SendRequest, version: EventVersion): Plan {
        val e = changing(asked, version, cancelling = true)
        val tries = store.eventTries(e.id)
        again(asked, null, tries, CANCELLING)?.let { return it }
        val was = Planned.of(e.calendar) ?: throw SendRefusedException(UNREADABLE)
        val guests = (guests(e).map { Party(it.email, it.name) } + untold(e) + unsettled(e, tries).flatMap { it.guests }).distinctBy { Invites.normal(it.email) }
        val planned = was.copy(sequence = above(e, tries), guests = guests)
        // Nobody is asked anything by it: a reply to what they were last asked still says who answered what.
        val next = e.copy(sequence = planned.sequence, calendar = InviteRequest.cancel(planned, now()), sendId = asked.sendId!!, askedAt = e.askedAt ?: e.sequence, untold = null)
        return fresh(asked, planned, next, e, tries, CANCELLING)
    }

    /** Whether a version of [e] later than it was handed over and may have gone (#301): its guests may have that one. */
    fun unsure(e: OrganisedEventNode): Boolean = store.eventTries(e.id).any { it.sequence > e.sequence }

    /** The SEQUENCE above every version of an event: the one kept, and those handed over since. */
    private fun above(kept: OrganisedEventNode?, tries: List<EventTryNode>): Long = maxOf(kept?.sequence ?: -1, tries.maxOfOrNull { it.sequence } ?: -1) + 1

    /** The versions handed over after [kept], which may have gone. */
    private fun unsettled(kept: OrganisedEventNode?, tries: List<EventTryNode>): List<Planned> =
        tries.filter { it.sequence > (kept?.sequence ?: -1) }.mapNotNull { Planned.of(next(it).calendar) }

    private fun next(t: EventTryNode): OrganisedEventNode = JSON.readValue(t.next, OrganisedEventNode::class.java)

    /** [asked] as the version it already is, when the last one handed over was this press saying the same ([planned]; null, a cancellation: as kept); else null. */
    private fun again(asked: SendRequest, planned: Planned?, tries: List<EventTryNode>, said: String): Plan? {
        val last = tries.lastOrNull()?.takeIf { it.press == asked.sendId && it.said == said } ?: return null
        val next = next(last)
        val set = planned ?: Planned.of(next.calendar) ?: throw SendRefusedException(UNREADABLE)
        return Plan(message(asked, set, next, last.sendId, asked.retry), next, last, fresh = false, edited = tries.any { it.press == asked.sendId && it.id != last.id })
    }

    /** [asked] as a version not handed over before, [next]: with the page's send id if it is that press's first, else one of its own. */
    private fun fresh(asked: SendRequest, planned: Planned, next: OrganisedEventNode, kept: OrganisedEventNode?, tries: List<EventTryNode>, said: String): Plan {
        val edited = kept?.sendId == asked.sendId || tries.any { it.press == asked.sendId }
        val sendId = if (edited) derived(asked.sendId!!, "version", next.sequence) else asked.sendId!!
        // One of the service's own making: nothing kept of it means never tried, so it isn't looked for (OnceOutbox).
        return Plan(message(asked, planned, next, sendId, asked.retry && !edited), next, EventTryNode(EventTryNode.idOf(next.id, next.sequence), next.id, next.account, next.sequence, asked.sendId, sendId, said, JSON.writeValueAsString(next)), fresh = true, edited = edited)
    }

    /**
     * Keeps the version [p] is, just before it is handed over: from then on it may have gone. Not kept, it isn't sent:
     * nothing would know of it. Another try of the same press, saying something else, may have taken its place meanwhile.
     */
    fun begin(p: Plan): Unit = synchronized(counting) {
        if (!p.fresh) return
        try {
            val there = store.eventTries(p.event.id).lastOrNull()
            if ((there != null && there.sequence >= p.attempt.sequence && there.said != p.attempt.said) || (store.organisedEvent(p.event.id)?.sequence ?: -1) >= p.attempt.sequence) {
                throw SendUncertainException("another try of it is still being sent")
            }
            store.saveEventTry(p.attempt)
        } catch (e: SendUncertainException) {
            throw e
        } catch (e: Exception) {
            throw NotSentException("Mail couldn't write to its store on this computer, so nothing more was sent. Check that its disk has room, then try again.")
        }
    }

    /**
     * The versions a try of which may have gone, or went and isn't kept, in this run, by id: never forgotten by a try that
     * surely didn't ([notSent]), whichever is told of first, nor for another that took its SEQUENCE meanwhile.
     */
    private val maybeGone = HashMap<String, EventTryNode>()

    /** [p] surely didn't go: forgotten, unless another try of the same went, or may have, meanwhile (#314). */
    fun notSent(p: Plan): Unit = synchronized(counting) {
        if (!p.fresh) return
        runCatching {
            if ((store.organisedEvent(p.event.id)?.sequence ?: -1) >= p.attempt.sequence) return
            maybeGone[p.attempt.id]?.let(store::saveEventTry) ?: store.dropEventTry(p.attempt.id)
        }
    }

    /**
     * [p] may have gone: kept still, though another try of the same, over since, surely didn't and dropped it ([notSent]).
     * The banners of the version before it are told, since a change made there goes by that ([unsure], #314).
     */
    fun mayHaveGone(p: Plan): Unit = synchronized(counting) {
        runCatching {
            val kept = store.organisedEvent(p.event.id)
            if ((kept?.sequence ?: -1) >= p.attempt.sequence) return
            maybeGone.putIfAbsent(p.attempt.id, p.attempt)
            // Never in place of another that has its SEQUENCE by now, which may have gone too.
            if (store.eventTries(p.event.id).none { it.id == p.attempt.id }) store.saveEventTry(p.attempt)
            if (kept != null) store.changes.publish(Changes.Kind.ANSWERS, setOf(kept.id))
        }
    }

    /** The CANCEL [e] still owes the guests its last change took off it; null for none. Always the same send, so it goes once. */
    fun owed(e: OrganisedEventNode, asked: SendRequest): SendRequest? {
        val planned = e.untold?.let(Planned::of) ?: return null
        return message(asked, planned, InviteRequest.Kind.REMOVED, e.untold, derived(e.sendId, "removed", e.sequence), retry = false)
    }

    /** The event a change or a cancellation names, as it is kept: refused when it has gone, was cancelled, or has changed since the page had it. */
    private fun changing(asked: SendRequest, version: EventVersion, cancelling: Boolean = false): OrganisedEventNode {
        val e = store.organisedEvent(version.event) ?: throw SendRefusedException("This invitation is no longer in Mail, so nothing more was sent.")
        if (cancelled(e) && !(cancelling && e.sendId == asked.sendId)) throw SendRefusedException("This event was cancelled, so nothing was sent.")
        stillAsked(e, asked, version)
        return e
    }

    /** Refuses a change of [e] made from another version than the one kept, unless [asked] itself made that one. */
    private fun stillAsked(e: OrganisedEventNode, asked: SendRequest, version: EventVersion?) {
        if (e.sendId != asked.sendId && e.sequence != version?.sequence) {
            throw SendRefusedException("This invitation has been changed since, so nothing more was sent. Open the newest one in Sent and change it there.")
        }
    }

    /**
     * [planned] as the next version of [kept] (null: none has gone that Mail knows of), [tries] being versions that may
     * have gone since. The answers so far stay, unless the time isn't what every one of those had, or one cancelled it:
     * then everyone is asked again, as Google does.
     */
    private fun update(asked: SendRequest, planned: Planned, kept: OrganisedEventNode?, tries: List<Planned>, account: String): OrganisedEventNode {
        val was = kept?.let { Planned.of(it.calendar) ?: throw SendRefusedException(UNREADABLE) }
        val askAgain = (tries + listOfNotNull(was)).any { it.time != planned.time } || (kept != null && store.eventTries(kept.id).any { it.sequence > kept.sequence && it.said == CANCELLING })
        val before = kept?.let(::guests).orEmpty().associateBy { Invites.normal(it.email) }
        val guests = planned.guests.map { p ->
            val g = before[Invites.normal(p.email)]?.takeIf { !askAgain }
            g?.copy(email = p.email, name = p.name ?: g.name) ?: Guest(p.email, p.name)
        }
        val update = planned.copy(answers = answers(guests))
        val invited = planned.guests.map { Invites.normal(it.email) }.toSet()
        val removed = (before.values.map { Party(it.email, it.name) } + kept?.let(::untold).orEmpty() + tries.flatMap { it.guests })
            .distinctBy { Invites.normal(it.email) }.filter { Invites.normal(it.email) !in invited }
        return OrganisedEventNode(
            id = OrganisedEventNode.idOf(account, planned.uid),
            account = account,
            uid = planned.uid,
            sequence = planned.sequence,
            calendar = InviteRequest.request(update, now()),
            guests = JSON.writeValueAsString(guests),
            sendId = asked.sendId!!,
            sentAt = kept?.sentAt ?: now().toEpochMilli(),
            // None kept: the versions that may have gone were an invitation's own, the first of them asked everyone.
            askedAt = if (askAgain) planned.sequence else kept?.let { it.askedAt ?: it.sequence } ?: tries.firstOrNull()?.sequence,
            // The meeting as those guests knew it.
            untold = removed.takeIf { it.isNotEmpty() }?.let { InviteRequest.cancel((was ?: tries.last()).copy(sequence = planned.sequence, guests = it), now()) },
        )
    }

    /** Those [e]'s last change took off it, not told yet. */
    private fun untold(e: OrganisedEventNode): List<Party> = e.untold?.let(Planned::of)?.guests.orEmpty()

    /** Whether [e] was cancelled (#241): what was last sent of it is its CANCEL. */
    fun cancelled(e: OrganisedEventNode): Boolean = Invitation.read(e.calendar.toByteArray())?.cancelled == true

    /** The meeting [e] is, as New invitation sets it, to change it there (#241); null once cancelled. */
    fun event(e: OrganisedEventNode): NewEvent? = if (cancelled(e)) null else Planned.of(e.calendar)?.event()

    /**
     * Keeps the event as [p], which has gone, made it, unless a later version, or that one, is kept already; with the
     * answers counted while it went. Its own version stays, for a retry of it, and those before are forgotten. Gives the one kept.
     */
    fun keep(p: Plan): OrganisedEventNode = synchronized(counting) {
        val e = p.event
        val now = store.organisedEvent(e.id)
        if (now != null && now.sequence >= e.sequence) return now
        val next = if (now == null || e.askedAt == e.sequence) e else {
            val counted = guests(now).associateBy { Invites.normal(it.email) }
            e.copy(guests = JSON.writeValueAsString(guests(e).map { g -> counted[Invites.normal(g.email)]?.copy(email = g.email, name = g.name) ?: g }))
        }
        // Until it is kept: the disk may be full.
        maybeGone[p.attempt.id] = p.attempt
        store.transaction {
            store.saveOrganisedEvent(next)
            // Again: another try of it that didn't go may have dropped it meanwhile.
            store.saveEventTry(p.attempt)
            store.dropEventTriesBefore(e.id, e.sequence)
        }
        maybeGone -= p.attempt.id
        if (now != null) store.changes.publish(Changes.Kind.ANSWERS, setOf(next.id))
        next
    }

    /** The guests [e]'s change took off it have been told. */
    fun told(e: OrganisedEventNode): Unit = synchronized(counting) {
        store.organisedEvent(e.id)?.takeIf { it.sequence == e.sequence }?.let { store.saveOrganisedEvent(it.copy(untold = null)) }
    }

    /** The send id of a message that follows from [sendId]'s: the same each time it is asked for. */
    private fun derived(sendId: String, what: String, sequence: Long): String = UUID.nameUUIDFromBytes("$sendId:$what:$sequence".toByteArray()).toString()

    /** What [guests] have answered, by address: their PARTSTATs. */
    private fun answers(guests: List<Guest>): Map<String, Answer> = guests.mapNotNull { g -> Answer.of(g.answer)?.let { g.email to it } }.toMap()

    /**
     * The version [next], which sets [planned], as its message: the first is an invitation, a later one an update, or the
     * event's cancellation. Its words are from [planned], not [next]'s calendar read back, which hasn't all of it: a zone
     * always at GMT, a quote in a name, a time the clocks skip. Its calendar is [next]'s own, as it is kept (#328).
     */
    private fun message(asked: SendRequest, planned: Planned, next: OrganisedEventNode, sendId: String, retry: Boolean): SendRequest {
        val kind = if (cancelled(next)) InviteRequest.Kind.CANCELLED else if (next.sequence == 0L) InviteRequest.Kind.NEW else InviteRequest.Kind.CHANGED
        return message(asked, planned, kind, next.calendar, sendId, retry)
    }

    /** [p] as the message [kind] says, with [calendar], to its guests, sent as [sendId]. */
    private fun message(asked: SendRequest, p: Planned, kind: InviteRequest.Kind, calendar: String, sendId: String, retry: Boolean): SendRequest {
        val cancel = kind == InviteRequest.Kind.CANCELLED || kind == InviteRequest.Kind.REMOVED
        return asked.copy(
            to = p.guests.joinToString(", ") { a -> a.name?.let { "\"${it.replace("\\", "").replace("\"", "")}\" <${a.email}>" } ?: a.email },
            cc = null,
            bcc = null,
            subject = InviteRequest.subject(p, kind),
            text = InviteRequest.text(p, kind),
            html = InviteRequest.html(p, kind),
            inReplyTo = null,
            account = p.organizer.email,
            draft = null,
            attachments = emptyList(),
            sendId = sendId,
            retry = retry,
            calendar = calendar,
            calendarMethod = if (cancel) "CANCEL" else "REQUEST",
            calendarFile = true,
        )
    }

    /** The meeting [asked] and [e] set, SEQUENCE 0: checked, and refused in words. */
    private fun planned(asked: SendRequest, e: NewEvent, account: String, organizerName: String?, own: Set<String>): Planned {
        val email = Ids.emailOf(account)
        val summary = e.summary.replace(Regex("\\s+"), " ").trim().take(MAX_SUMMARY).ifEmpty { throw SendRefusedException("Add what the meeting is, so nothing was sent.") }
        val zone = e.zone?.trim()?.takeIf { '/' in it || it == "UTC" }?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: here()
        val first = day(e.date) ?: throw SendRefusedException("Choose the meeting’s date, so nothing was sent.")
        val last = e.endDate?.takeIf { it.isNotBlank() }?.let { day(it) ?: throw SendRefusedException("Choose the meeting’s last day, so nothing was sent.") } ?: first
        val (start, end) = if (e.allDay) null to null else {
            val s = time(e.start) ?: throw SendRefusedException("Choose when the meeting starts, so nothing was sent.")
            val t = time(e.end) ?: throw SendRefusedException("Choose when the meeting ends, so nothing was sent.")
            first.atTime(s) to last.atTime(t)
        }
        if (e.allDay && last < first) throw SendRefusedException("The last day is before the first, so nothing was sent.")
        if (!e.allDay && !end!!.isAfter(start)) throw SendRefusedException("The meeting ends before it starts, so nothing was sent.")
        val guests = asked.addressed(toNamed = "Guests").let { it.to + it.cc }.filter { Invites.normal(it.email) !in own }
            .ifEmpty { throw SendRefusedException("Add someone to invite.") }
        if (guests.size > MAX_GUESTS) throw SendRefusedException("Mail sends an invitation to $MAX_GUESTS guests at most, so nothing was sent.")
        return Planned(
            uid = asked.change?.let { store.organisedEvent(it.event)?.uid } ?: "${asked.sendId}@${email.substringAfter('@')}",
            sequence = 0,
            summary = summary,
            allDay = e.allDay,
            startDate = if (e.allDay) first else null,
            endDate = if (e.allDay) last.plusDays(1) else null,
            start = start,
            end = end,
            zone = zone,
            location = e.location?.trim()?.take(MAX_TEXT)?.ifEmpty { null },
            note = e.note?.trim()?.take(MAX_NOTE)?.ifEmpty { null },
            organizer = Party(email, organizerName?.trim()?.ifEmpty { null }),
            guests = guests.map { Party(it.email, it.name?.trim()?.ifEmpty { null }) },
            repeat = e.repeat?.checked(first),
        )
    }

    fun guests(e: OrganisedEventNode): List<Guest> = runCatching { JSON.readValue<List<Guest>>(e.guests) }.getOrDefault(emptyList())

    /** A message's reply: its event's UID, the address it came from, and its time; or null for none. */
    private data class SeenReply(val reply: ReplyCalendar, val from: String?, val at: Long)

    /** [SeenReply] by message: a message's files don't change. Null for one with none; at most [SEEN_KEPT]. */
    private val seen: MutableMap<String, SeenReply?> = Collections.synchronizedMap(object : LinkedHashMap<String, SeenReply?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SeenReply?>?) = size > SEEN_KEPT
    })

    /** [m]'s reply, if it has one, and whether its calendar files could all be read ([open]): one that couldn't is read again next time. */
    private fun replyIn(m: MessageNode, files: List<AttachmentNode>, open: (AttachmentNode) -> Path?): Pair<SeenReply?, Boolean> {
        synchronized(seen) { if (seen.containsKey(m.id)) return seen[m.id] to true }
        var all = true
        for (a in files.filter(Invites::calendarFile).take(4)) {
            // One its provider won't give has nothing to read, ever.
            if (a.failed == true && a.localPath == null) continue
            val bytes = runCatching { open(a)?.let { p -> Files.newInputStream(p).use { it.readNBytes(ICalendar.MOST_BYTES + 1) } } }.getOrNull()
            if (bytes == null) { all = false; continue }
            ReplyCalendar.read(bytes)?.let { r -> return SeenReply(r, m.fromEmail, m.at ?: 0).also { seen[m.id] = it } to true }
        }
        if (all) seen[m.id] = null
        return null to all
    }

    /** What a reply says of a guest: their own answer, which counts; or that it was passed on, which doesn't. */
    internal enum class Said { ANSWER, PASSED_ON, FOR_GUEST }

    /**
     * What a reply says of guest [guest]: their [answer] ([Said.ANSWER], the one that counts), or that they passed the
     * invitation on to [delegate] ([Said.PASSED_ON]), or the delegate's own answer for them ([Said.FOR_GUEST], shown, not
     * counted). [line]: the reply's ATTENDEE line it goes by. [date]: the one date of a repeating event it is about (#242).
     */
    internal data class Heard(val guest: Int, val said: Said, val line: Attendee, val answer: Answer?, val delegate: Party?, val date: String? = null)

    /**
     * What [r] says of [e]'s [guests], by the From rule: only the ATTENDEE line whose address is the one the reply came
     * from is read. A guest's own line gives their answer; a guest's PARTSTAT=DELEGATED, and a delegate's own line
     * naming a guest in DELEGATED-FROM, only who it went to. A reply from anyone else for a guest (a forward, a line for
     * another guest) says nothing. One about a single date of a repeating event (#242) is an answer for that date alone;
     * passed on for one, it says nothing.
     */
    private fun heard(e: OrganisedEventNode, guests: List<Guest>, r: SeenReply): Heard? {
        if (r.reply.uid != e.uid || r.reply.sequence < (e.askedAt ?: e.sequence)) return null
        val from = r.from?.let(Invites::normal) ?: return null
        val line = r.reply.attendees.firstOrNull { Invites.normal(it.party.email) == from } ?: return null
        fun guest(email: String) = guests.indexOfFirst { Invites.normal(it.email) == Invites.normal(email) }.takeIf { it >= 0 }
        /** The first address of a DELEGATED-TO or DELEGATED-FROM, with the name the reply gives it, if any. */
        fun named(param: String?): Party? {
            val email = param?.split(',')?.firstNotNullOfOrNull { Invitation.address(it.trim().trim('"')) } ?: return null
            return r.reply.attendees.firstOrNull { Invites.normal(it.party.email) == Invites.normal(email) }?.party ?: Party(email, null)
        }
        val own = guest(from)
        val id = r.reply.recurrenceId
        val event = id?.let { Invitation.read(e.calendar.toByteArray(), here()) }
        if (id != null && event?.recurring == true) {
            val date = dateOfSeries(id, r.reply.zones, event.start.zone ?: here(), event.allDay) ?: return null
            return Heard(own ?: return null, Said.ANSWER, line, Answer.ofPartstat(line.partstat) ?: return null, null, date)
        }
        if (own != null) {
            if (line.partstat == "DELEGATED") return named(line.prop.param("DELEGATED-TO"))?.let { Heard(own, Said.PASSED_ON, line, null, it) }
            return Answer.ofPartstat(line.partstat)?.let { Heard(own, Said.ANSWER, line, it, null) }
        }
        val forGuest = named(line.prop.param("DELEGATED-FROM"))?.let { guest(it.email) } ?: return null
        return Heard(forGuest, Said.FOR_GUEST, line, Answer.ofPartstat(line.partstat), line.party)
    }

    /** What [count] found: [read] false when a calendar file couldn't be read now; else the event as kept after, and what it heard, if [m] answers one. */
    internal class Count(val read: Boolean, val event: OrganisedEventNode? = null, val heard: Heard? = null)

    /** Event writes, one at a time: each reads the guests as kept and writes them back. */
    private val counting = Any()

    /**
     * Counts [m]'s reply, if it is one to an event [m]'s account organised here (its files opened by [open]): the
     * guest's answer kept, the newest of theirs counting, and who it was passed on to, if it was.
     */
    internal fun count(m: MessageNode, files: List<AttachmentNode>, open: (AttachmentNode) -> Path? = fileOf): Count {
        val (r, read) = replyIn(m, files, open)
        if (r == null) return Count(read)
        val id = OrganisedEventNode.idOf(m.account, r.reply.uid)
        synchronized(counting) {
            val e = store.organisedEvent(id) ?: return Count(true)
            val guests = guests(e).toMutableList()
            val h = heard(e, guests, r) ?: return Count(true, e)
            val g = guests[h.guest]
            val next = when (h.said) {
                Said.ANSWER -> if (h.date != null) dated(g, DateAnswer(h.date, h.answer!!.json, r.at, m.id)) else if ((g.at != null && g.at > r.at) || (g.answer == h.answer!!.json && g.message == m.id)) g else g.copy(answer = h.answer.json, at = r.at, message = m.id, dates = g.dates.filter { it.at > r.at })
                else -> if ((g.delegatedAt != null && g.delegatedAt > r.at) || g.delegate == h.delegate) g else g.copy(delegate = h.delegate, delegatedAt = r.at)
            }
            if (next == g) return Count(true, e, h)
            guests[h.guest] = next
            val kept = e.copy(guests = JSON.writeValueAsString(guests))
            // The window told, so a banner on its Sent copy shows it without being opened again.
            runCatching { store.saveOrganisedEvent(kept) }.onSuccess { store.changes.publish(Changes.Kind.ANSWERS, setOf(kept.id)) }
            return Count(true, kept, h)
        }
    }

    /**
     * [g] with their answer for one date of a repeating event (#242): the newest for it, unless they have answered for all
     * of it since. The [MOST_DATES] latest at most.
     */
    private fun dated(g: Guest, a: DateAnswer): Guest {
        val was = g.dates.firstOrNull { it.date == a.date }
        if ((g.at != null && g.at > a.at) || (was != null && (was.at > a.at || was == a))) return g
        return g.copy(dates = (g.dates.filter { it.date != a.date } + a).sortedByDescending { it.at }.take(MOST_DATES).sortedBy { it.date })
    }

    /**
     * Counts the replies among [account]'s calendar parts not read for one yet (#244): those that came since it was last
     * read, and, once, those an older Mail kept, which have no mark. Only from a little before its first event organised
     * here went; newest first, [BATCH] at a time, each part marked once its message has been read, so a pass that is
     * stopped ([stop]) or runs again goes on where it was. One whose file [open] can't give now is left for a later pass,
     * [failed] told of it; one [wait] says to leave is not tried in this one. Reads [most] messages at most; gives how many.
     */
    fun countReplies(
        account: String,
        open: (AttachmentNode) -> Path? = onDisk,
        most: Int = Int.MAX_VALUE,
        wait: (message: String) -> Boolean = { false },
        failed: (message: String) -> Unit = {},
        stop: () -> Boolean = { false },
    ): Int {
        val since = (store.firstOrganised(account) ?: return 0) - CLOCKS
        // Parts left unread in this pass: still unmarked, so passed over by count rather than by mark.
        val left = HashSet<String>()
        var done = 0
        while (done < most && !stop()) {
            val page = store.repliesUnread(account, since, BATCH + left.size).filter { it.id !in left }.groupBy { it.messageId }
            if (page.isEmpty()) return done
            val messages = store.messages(page.keys).associateBy { it.id }
            val files = store.attachmentsOf(page.keys)
            for ((id, parts) in page) {
                if (done >= most || stop()) return done
                val m = messages[id]
                if (m != null && wait(id)) { left += parts.map { it.id }; continue }
                val c = if (m == null) Count(true) else count(m, files[id].orEmpty(), open)
                done++
                if (c.read) store.markRepliesRead(parts.map { it.id }.toSet() + files[id].orEmpty().filter(Invites::calendarFile).map { it.id })
                else { left += parts.map { it.id }; failed(id) }
            }
        }
        return done
    }

    /** [e] with its guests' answers as kept, the replies among the files on disk not read yet counted first. */
    fun current(e: OrganisedEventNode): OrganisedEventNode {
        // A banner only reads: if counting fails here (a store write), it shows the answers kept so far; the background pass counts again.
        runCatching { countReplies(e.account, onDisk, most = BATCH) }
        return store.organisedEvent(e.id) ?: e
    }

    /** The reply on [m], if it is about an event [m]'s account organised here: who, and what it says, that event kept up to date. */
    fun reply(m: MessageNode, files: List<AttachmentNode>): Pair<OrganisedEventNode, ReplyJson>? {
        val c = count(m, files)
        val e = c.event ?: return null
        val h = c.heard ?: return null
        val g = guests(e)[h.guest]
        val name = h.line.party.name ?: m.fromName?.takeIf { it.isNotBlank() }
        return e to when (h.said) {
            Said.ANSWER -> ReplyJson(g.email, name ?: g.name, h.answer!!.json, date = h.date)
            Said.PASSED_ON -> ReplyJson(g.email, name ?: g.name, null, passedTo = h.delegate!!.let { PartyJson(it.email, it.name) })
            Said.FOR_GUEST -> ReplyJson(h.line.party.email, name, h.answer?.json, answeredFor = PartyJson(g.email, g.name))
        }
    }

    /**
     * The organiser's own copy of [e], for the desktop's calendar app: the REQUEST as sent, as PUBLISH ([Publish]); who
     * was invited is said in its description.
     */
    fun publish(e: OrganisedEventNode): String {
        val cal = ICalendar.parse(e.calendar.toByteArray(StandardCharsets.UTF_8)) ?: throw IllegalStateException("not a calendar")
        val invited = guests(e).joinToString(", ") { it.name ?: it.email }
        return Publish.of(cal, "Invited: $invited".takeIf { invited.isNotEmpty() }, now())
    }

    private fun day(s: String?): LocalDate? = s?.trim()?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.takeIf { it.year in 1900..2999 }
    private fun time(s: String?): LocalTime? = s?.trim()?.let { runCatching { LocalTime.parse(it) }.getOrNull() }?.withSecond(0)?.withNano(0)

    companion object {
        private val JSON = jacksonObjectMapper()
        /** What a version that cancels its event says ([EventTryNode.said]). */
        private const val CANCELLING = "cancel"
        private const val UNREADABLE = "Mail can't read this invitation any more, so nothing was sent."
        const val MAX_SUMMARY = 500
        const val MAX_TEXT = 2000
        const val MAX_NOTE = 20_000
        const val MAX_GUESTS = 100
        /** The single dates of a repeating event one guest's answers are kept for ([dated]). */
        private const val MOST_DATES = 100
        /** The calendar parts read for replies at a time ([countReplies]), and at most when a banner asks ([current]). */
        const val BATCH = 50
        private const val SEEN_KEPT = 4000
        /** Replies are looked for from a little before the send: a server's clock can be behind this computer's. */
        private const val CLOCKS = 10 * 60_000L
    }
}
